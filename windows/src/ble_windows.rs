use crate::mesh::{BitchatPacket, MeshController, MeshTransportState};
use std::sync::Arc;

#[cfg(windows)]
pub fn spawn_ble_transport(
    controller: Arc<MeshController>,
    mut outbound_rx: tokio::sync::mpsc::Receiver<BitchatPacket>,
    stop_rx: tokio::sync::watch::Receiver<bool>,
) {
    use crate::mesh::{
        split_into_frames, BITCHAT_CHARACTERISTIC_UUID_U128, BITCHAT_SERVICE_UUID_U128,
        DEFAULT_MAX_FRAME_BYTES,
    };
    use std::collections::HashMap;
    use std::sync::Mutex;
    use std::time::{Duration, Instant};
    use windows::core::GUID;
    use windows::Devices::Bluetooth::Advertisement::{
        BluetoothLEAdvertisementReceivedEventArgs, BluetoothLEAdvertisementWatcher,
        BluetoothLEScanningMode,
    };
    use windows::Devices::Bluetooth::GenericAttributeProfile::{
        GattCharacteristic, GattCharacteristicProperties,
        GattClientCharacteristicConfigurationDescriptorValue, GattCommunicationStatus,
        GattDeviceService, GattLocalCharacteristic, GattLocalCharacteristicParameters,
        GattProtectionLevel, GattReadRequestedEventArgs, GattServiceProvider,
        GattServiceProviderAdvertisingParameters, GattSession, GattValueChangedEventArgs,
        GattWriteOption, GattWriteRequestedEventArgs,
    };
    use windows::Devices::Bluetooth::{
        BluetoothAdapter, BluetoothAddressType, BluetoothCacheMode, BluetoothError,
        BluetoothLEDevice,
    };
    use windows::Devices::Radios::{Radio, RadioKind, RadioState};
    use windows::Foundation::TypedEventHandler;
    use windows::Storage::Streams::{DataReader, DataWriter, IBuffer};
    use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};

    fn ibuffer_to_vec(buf: &IBuffer) -> windows::core::Result<Vec<u8>> {
        let len = buf.Length()? as usize;
        if len == 0 {
            return Ok(Vec::new());
        }
        let reader = DataReader::FromBuffer(buf)?;
        let mut out = vec![0u8; len];
        reader.ReadBytes(&mut out)?;
        Ok(out)
    }

    fn vec_to_ibuffer(bytes: &[u8]) -> windows::core::Result<IBuffer> {
        let writer = DataWriter::new()?;
        writer.WriteBytes(bytes)?;
        writer.DetachBuffer()
    }

    /// Writes a Bitchat frame to a connected remote phone GATT characteristic.
    /// Prefers WriteWithResponse (triggers ATT MTU negotiation & ATT Long Write on Android/iOS),
    /// falling back to WriteWithoutResponse if the peer rejects response-mode writes.
    fn write_frame_verified(ch: &GattCharacteristic, frame: &[u8]) -> Result<(), String> {
        let buf = vec_to_ibuffer(frame).map_err(|e| format!("buf:{e:?}"))?;
        let resp_res = ch
            .WriteValueWithOptionAsync(&buf, GattWriteOption::WriteWithResponse)
            .and_then(|op| op.get());
        if matches!(resp_res, Ok(GattCommunicationStatus::Success)) {
            return Ok(());
        }
        let noresp_res = ch
            .WriteValueWithOptionAsync(&buf, GattWriteOption::WriteWithoutResponse)
            .and_then(|op| op.get());
        if matches!(noresp_res, Ok(GattCommunicationStatus::Success)) {
            return Ok(());
        }
        Err(format!("wR={resp_res:?}/wNR={noresp_res:?}"))
    }

    /// Sends a Bitchat packet to all subscribed Peripheral centrals using each client's
    /// negotiated ATT MaxPduSize (avoiding silent drops when a peer has a smaller MTU).
    fn notify_peripheral_subscribers(lch: &GattLocalCharacteristic, packet: &BitchatPacket) -> usize {
        let Ok(clients) = lch.SubscribedClients() else {
            return 0;
        };
        let count = clients.Size().unwrap_or(0) as usize;
        if count == 0 {
            return 0;
        }
        let mut min_payload = DEFAULT_MAX_FRAME_BYTES;
        for i in 0..count {
            if let Ok(client) = clients.GetAt(i as u32) {
                if let Ok(session) = client.Session() {
                    if let Ok(pdu) = session.MaxPduSize() {
                        let usable = (pdu as usize).saturating_sub(3);
                        if usable >= 48 {
                            min_payload = min_payload.min(usable);
                        }
                    }
                }
            }
        }
        let frames = split_into_frames(packet, min_payload);
        let multi = frames.len() > 1;
        for frame in frames {
            if let Ok(buf) = vec_to_ibuffer(&frame) {
                let _ = lch.NotifyValueAsync(&buf).and_then(|op| op.get());
            }
            if multi {
                std::thread::sleep(Duration::from_millis(35));
            }
        }
        count
    }

    std::thread::Builder::new()
        .name("ccrm-winrt-ble".to_string())
        .spawn(move || {
            let com_inited = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.is_ok();

            let service_guid = GUID::from_u128(BITCHAT_SERVICE_UUID_U128);
            let char_guid = GUID::from_u128(BITCHAT_CHARACTERISTIC_UUID_U128);

            // 1. Probe default Bluetooth adapter & LE support (non-fatal fallback for Windows 11 quirks)
            let mut can_try_peripheral = true;
            let mut adapter_diag: Option<String> = None;

            match BluetoothAdapter::GetDefaultAsync().and_then(|op| op.get()) {
                Ok(adapter) => {
                    if !adapter.IsLowEnergySupported().unwrap_or(false) {
                        controller.set_transport_status(
                            MeshTransportState::Unsupported,
                            false,
                            Some("This PC's Bluetooth hardware does not support Bluetooth Low Energy.".to_string()),
                        );
                        if com_inited {
                            unsafe { CoUninitialize() };
                        }
                        return;
                    }
                    if let Ok(radio) = adapter.GetRadioAsync().and_then(|op| op.get()) {
                        if let Ok(state) = radio.State() {
                            if state != RadioState::On {
                                controller.set_transport_status(
                                    MeshTransportState::BluetoothDisabled,
                                    false,
                                    Some("Bluetooth is turned OFF in Windows Settings. Enable Bluetooth and toggle Nearby Chat back ON.".to_string()),
                                );
                                if com_inited {
                                    unsafe { CoUninitialize() };
                                }
                                return;
                            }
                        }
                    }
                    can_try_peripheral = adapter.IsPeripheralRoleSupported().unwrap_or(false);
                }
                Err(err) => {
                    // On Windows 11, GetDefaultAsync() can return null/Err when Bluetooth is turned OFF
                    // in Quick Settings; check Radio::GetRadiosAsync() first before falling through.
                    let mut bt_radio_off = false;
                    if let Ok(radios) = Radio::GetRadiosAsync().and_then(|op| op.get()) {
                        let count = radios.Size().unwrap_or(0);
                        for i in 0..count {
                            if let Ok(r) = radios.GetAt(i) {
                                if r.Kind().ok() == Some(RadioKind::Bluetooth)
                                    && r.State().ok() != Some(RadioState::On)
                                {
                                    bt_radio_off = true;
                                }
                            }
                        }
                    }
                    if bt_radio_off {
                        controller.set_transport_status(
                            MeshTransportState::BluetoothDisabled,
                            false,
                            Some("Bluetooth is turned OFF in Windows Settings. Turn Bluetooth ON and toggle Nearby Chat back ON.".to_string()),
                        );
                        if com_inited {
                            unsafe { CoUninitialize() };
                        }
                        return;
                    }
                    adapter_diag = Some(err.to_string());
                }
            }

            // 2. Start BLE Peripheral GATT Service Provider (if hardware supports Peripheral role)
            let mut gatt_provider: Option<GattServiceProvider> = None;
            let mut local_char: Option<GattLocalCharacteristic> = None;
            let mut peripheral_active = false;
            let mut adv_diag = "adv=off".to_string();

            if can_try_peripheral {
                match GattServiceProvider::CreateAsync(service_guid).and_then(|op| op.get()) {
                    Ok(create_res) => {
                        if create_res.Error().ok() == Some(BluetoothError::Success) {
                            if let Ok(provider) = create_res.ServiceProvider() {
                                if let Ok(params) = GattLocalCharacteristicParameters::new() {
                                    let _ = params.SetCharacteristicProperties(
                                        GattCharacteristicProperties::Read
                                            | GattCharacteristicProperties::Write
                                            | GattCharacteristicProperties::WriteWithoutResponse
                                            | GattCharacteristicProperties::Notify,
                                    );
                                    let _ = params.SetReadProtectionLevel(GattProtectionLevel::Plain);
                                    let _ = params.SetWriteProtectionLevel(GattProtectionLevel::Plain);

                                    if let Ok(svc) = provider.Service() {
                                        if let Ok(ch_res) = svc
                                            .CreateCharacteristicAsync(char_guid, &params)
                                            .and_then(|op| op.get())
                                        {
                                            if let Ok(ch) = ch_res.Characteristic() {
                                                let read_handler = TypedEventHandler::<
                                                    GattLocalCharacteristic,
                                                    GattReadRequestedEventArgs,
                                                >::new(move |_sender, args| {
                                                    if let Some(args) = args {
                                                        if let Ok(deferral) = args.GetDeferral() {
                                                            if let Ok(req) = args
                                                                .GetRequestAsync()
                                                                .and_then(|op| op.get())
                                                            {
                                                                if let Ok(empty) =
                                                                    vec_to_ibuffer(&[])
                                                                {
                                                                    let _ =
                                                                        req.RespondWithValue(&empty);
                                                                }
                                                            }
                                                            let _ = deferral.Complete();
                                                        }
                                                    }
                                                    Ok(())
                                                });
                                                let _ = ch.ReadRequested(&read_handler);

                                                let ctrl_write = Arc::clone(&controller);
                                                let write_handler = TypedEventHandler::<
                                                    GattLocalCharacteristic,
                                                    GattWriteRequestedEventArgs,
                                                >::new(move |_sender, args| {
                                                    if let Some(args) = args {
                                                        if let Ok(deferral) = args.GetDeferral() {
                                                            if let Ok(req) = args
                                                                .GetRequestAsync()
                                                                .and_then(|op| op.get())
                                                            {
                                                                if let Ok(val) = req.Value() {
                                                                    if let Ok(bytes) =
                                                                        ibuffer_to_vec(&val)
                                                                    {
                                                                        ctrl_write
                                                                            .handle_incoming_frame(
                                                                                &bytes, -60,
                                                                            );
                                                                    }
                                                                }
                                                                if req.Option().ok()
                                                                    == Some(
                                                                        GattWriteOption::WriteWithResponse,
                                                                    )
                                                                {
                                                                    let _ = req.Respond();
                                                                }
                                                            }
                                                            let _ = deferral.Complete();
                                                        }
                                                    }
                                                    Ok(())
                                                });
                                                let _ = ch.WriteRequested(&write_handler);

                                                // Immediately announce to newly subscribed phone centrals
                                                let ctrl_sub = Arc::clone(&controller);
                                                let sub_handler = TypedEventHandler::<
                                                    GattLocalCharacteristic,
                                                    windows::core::IInspectable,
                                                >::new(move |_sender, _args| {
                                                    ctrl_sub.enqueue_announce();
                                                    Ok(())
                                                });
                                                let _ = ch.SubscribedClientsChanged(&sub_handler);

                                                if let Ok(adv_params) =
                                                    GattServiceProviderAdvertisingParameters::new()
                                                {
                                                    let _ = adv_params.SetIsDiscoverable(true);
                                                    let _ = adv_params.SetIsConnectable(true);
                                                    match provider
                                                        .StartAdvertisingWithParameters(&adv_params)
                                                    {
                                                        Ok(()) => {
                                                            peripheral_active = true;
                                                            let st = provider
                                                                .AdvertisementStatus()
                                                                .map(|s| format!("{s:?}"))
                                                                .unwrap_or_else(|_| "Started".to_string());
                                                            adv_diag = format!("adv={st}");
                                                            local_char = Some(ch);
                                                            gatt_provider = Some(provider);
                                                        }
                                                        Err(e) => {
                                                            adv_diag = format!("advErr={e:?}");
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            adv_diag = format!("advCreate={:?}", create_res.Error().ok());
                        }
                    }
                    Err(e) => {
                        adv_diag = format!("advCreateErr={e:?}");
                    }
                }
            }

            // 3. Start Active BLE Central Advertisement Watcher.
            // Inspect ServiceUuids inside the callback rather than using an OS advertisement filter
            // so 128-bit Bitchat UUIDs in both primary ADV_IND and ScanResponse frames are captured.
            let (disc_tx, mut disc_rx) =
                tokio::sync::mpsc::channel::<(u64, BluetoothAddressType, i32)>(32);
            let watcher = match BluetoothLEAdvertisementWatcher::new() {
                Ok(w) => w,
                Err(e) => {
                    if let Some(p) = gatt_provider.take() {
                        let _ = p.StopAdvertising();
                    }
                    controller.set_transport_status(
                        MeshTransportState::Off,
                        false,
                        Some(format!("Could not start Windows BLE scanner: {e}")),
                    );
                    if com_inited {
                        unsafe { CoUninitialize() };
                    }
                    return;
                }
            };

            let _ = watcher.SetScanningMode(BluetoothLEScanningMode::Active);
            let ctrl_scan = Arc::clone(&controller);
            let recent_ads: Arc<Mutex<HashMap<u64, Instant>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let recv_handler = TypedEventHandler::<
                BluetoothLEAdvertisementWatcher,
                BluetoothLEAdvertisementReceivedEventArgs,
            >::new(move |_sender, args| {
                if let Some(args) = args {
                    if let Ok(adv) = args.Advertisement() {
                        if let Ok(uuids) = adv.ServiceUuids() {
                            let count = uuids.Size().unwrap_or(0);
                            let mut matched = false;
                            for i in 0..count {
                                if uuids.GetAt(i).ok() == Some(service_guid) {
                                    matched = true;
                                    break;
                                }
                            }
                            if matched {
                                if let (Ok(addr), Ok(addr_type), Ok(rssi)) = (
                                    args.BluetoothAddress(),
                                    args.BluetoothAddressType(),
                                    args.RawSignalStrengthInDBm(),
                                ) {
                                    let should_enqueue = {
                                        let mut map = recent_ads.lock().unwrap();
                                        let due = map
                                            .get(&addr)
                                            .map_or(true, |t| t.elapsed() >= Duration::from_secs(3));
                                        if due {
                                            map.insert(addr, Instant::now());
                                        }
                                        due
                                    };
                                    if should_enqueue {
                                        ctrl_scan.record_ble_diagnostic(true, None);
                                        let _ = disc_tx.try_send((addr, addr_type, rssi as i32));
                                    }
                                }
                            }
                        }
                    }
                }
                Ok(())
            });
            let _ = watcher.Received(&recv_handler);
            if let Err(e) = watcher.Start() {
                if let Some(p) = gatt_provider.take() {
                    let _ = p.StopAdvertising();
                }
                let detail = match adapter_diag {
                    Some(d) => format!(
                        "Bluetooth Low Energy unavailable ({d}; scanner: {e}). Confirm Bluetooth is ON in Windows Settings."
                    ),
                    None => format!("Windows BLE scan start failed: {e}"),
                };
                controller.set_transport_status(
                    MeshTransportState::Unsupported,
                    false,
                    Some(detail),
                );
                if com_inited {
                    unsafe { CoUninitialize() };
                }
                return;
            }

            let role_note = if peripheral_active {
                format!(
                    "Active as {} • 2-Way BLE (0 out / 0 sub • 0 ads • {adv_diag})",
                    controller.local_handle()
                )
            } else {
                format!(
                    "Active as {} • Central BLE (0 out / 0 sub • 0 ads • {adv_diag})",
                    controller.local_handle()
                )
            };
            controller.set_transport_status(
                MeshTransportState::Active,
                peripheral_active,
                Some(role_note),
            );
            controller.record_ble_diagnostic(false, Some(adv_diag.clone()));

            // Keep device, GATT service, GATT session, and characteristic handles ALL alive
            // so Windows never tears down the GATT link prematurely.
            struct RemotePeerConn {
                _device: BluetoothLEDevice,
                _service: GattDeviceService,
                session: Option<GattSession>,
                characteristic: GattCharacteristic,
                consecutive_failures: u8,
            }
            impl RemotePeerConn {
                fn effective_frame_budget(&self) -> usize {
                    self.session
                        .as_ref()
                        .and_then(|s| s.MaxPduSize().ok())
                        .map(|pdu| {
                            let usable = (pdu as usize).saturating_sub(3);
                            if usable >= 48 {
                                usable.min(DEFAULT_MAX_FRAME_BYTES)
                            } else {
                                DEFAULT_MAX_FRAME_BYTES
                            }
                        })
                        .unwrap_or(DEFAULT_MAX_FRAME_BYTES)
                }
            }
            let connected: Arc<Mutex<HashMap<u64, RemotePeerConn>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let mut last_attempt: HashMap<u64, Instant> = HashMap::new();
            let mut last_heartbeat = Instant::now();

            // 4. Dedicated BLE event loop: connects peers, delivers outbound packets, runs 25s heartbeat
            loop {
                if *stop_rx.borrow() {
                    break;
                }

                // Connect newly discovered BLE advertisements carrying the Bitchat v2 Service UUID
                while let Ok((addr, addr_type, rssi)) = disc_rx.try_recv() {
                    let already_or_full = {
                        let map = connected.lock().unwrap();
                        map.contains_key(&addr) || map.len() >= 6
                    };
                    if already_or_full {
                        continue;
                    }
                    // Back off failed connection attempts to the same RPA for 5 seconds
                    if let Some(prev) = last_attempt.get(&addr) {
                        if prev.elapsed() < Duration::from_secs(5) {
                            continue;
                        }
                    }
                    last_attempt.insert(addr, Instant::now());

                    // Pass BluetoothAddressType (Random for Android/iOS RPAs) so Windows connects reliably
                    let dev_res = BluetoothLEDevice::FromBluetoothAddressWithBluetoothAddressTypeAsync(
                        addr, addr_type,
                    )
                    .and_then(|op| op.get())
                    .or_else(|_| {
                        BluetoothLEDevice::FromBluetoothAddressAsync(addr).and_then(|op| op.get())
                    });

                    let device = match dev_res {
                        Ok(d) => d,
                        Err(e) => {
                            controller.record_ble_diagnostic(
                                false,
                                Some(format!("{adv_diag} • fromAddr={e:?}")),
                            );
                            continue;
                        }
                    };

                    let session_opt = device
                        .BluetoothDeviceId()
                        .ok()
                        .and_then(|id| GattSession::FromDeviceIdAsync(&id).ok())
                        .and_then(|op| op.get().ok());
                    if let Some(ref sess) = session_opt {
                        let _ = sess.SetMaintainConnection(true);
                    }

                    // Discover Bitchat GATT service: try Uncached UUID lookup, then Cached UUID lookup,
                    // then full Uncached service enumeration (handles Intel/Realtek driver filter quirks).
                    let mut found_svc: Option<GattDeviceService> = None;
                    let mut svc_err = "noSvc".to_string();
                    for attempt in 0..3 {
                        let res = match attempt {
                            0 => device
                                .GetGattServicesForUuidWithCacheModeAsync(
                                    service_guid,
                                    BluetoothCacheMode::Uncached,
                                )
                                .and_then(|op| op.get()),
                            1 => device
                                .GetGattServicesForUuidAsync(service_guid)
                                .and_then(|op| op.get()),
                            _ => device
                                .GetGattServicesWithCacheModeAsync(BluetoothCacheMode::Uncached)
                                .and_then(|op| op.get()),
                        };
                        match res {
                            Ok(svcs) => {
                                let status = svcs.Status().ok();
                                if status == Some(GattCommunicationStatus::Success) {
                                    if let Ok(list) = svcs.Services() {
                                        let len = list.Size().unwrap_or(0);
                                        for i in 0..len {
                                            if let Ok(s) = list.GetAt(i) {
                                                if s.Uuid().ok() == Some(service_guid) {
                                                    found_svc = Some(s);
                                                    break;
                                                }
                                            }
                                        }
                                        if found_svc.is_some() {
                                            break;
                                        }
                                        svc_err = format!("svcNotFound(n={len})");
                                    }
                                } else {
                                    svc_err = format!("svcStatus={status:?}");
                                }
                            }
                            Err(e) => {
                                svc_err = format!("svcErr={e:?}");
                            }
                        }
                    }

                    let Some(svc) = found_svc else {
                        controller.record_ble_diagnostic(
                            false,
                            Some(format!("{adv_diag} • {svc_err}")),
                        );
                        continue;
                    };

                    // Discover Bitchat characteristic with fallback to full characteristic enumeration
                    let mut found_ch: Option<GattCharacteristic> = None;
                    let mut ch_err = "noChar".to_string();
                    for attempt in 0..3 {
                        let res = match attempt {
                            0 => svc
                                .GetCharacteristicsForUuidWithCacheModeAsync(
                                    char_guid,
                                    BluetoothCacheMode::Uncached,
                                )
                                .and_then(|op| op.get()),
                            1 => svc
                                .GetCharacteristicsForUuidAsync(char_guid)
                                .and_then(|op| op.get()),
                            _ => svc
                                .GetCharacteristicsWithCacheModeAsync(BluetoothCacheMode::Uncached)
                                .and_then(|op| op.get()),
                        };
                        match res {
                            Ok(chars) => {
                                let status = chars.Status().ok();
                                if status == Some(GattCommunicationStatus::Success) {
                                    if let Ok(list) = chars.Characteristics() {
                                        let len = list.Size().unwrap_or(0);
                                        for i in 0..len {
                                            if let Ok(c) = list.GetAt(i) {
                                                if c.Uuid().ok() == Some(char_guid) {
                                                    found_ch = Some(c);
                                                    break;
                                                }
                                            }
                                        }
                                        if found_ch.is_some() {
                                            break;
                                        }
                                        ch_err = format!("charNotFound(n={len})");
                                    }
                                } else {
                                    ch_err = format!("charStatus={status:?}");
                                }
                            }
                            Err(e) => {
                                ch_err = format!("charErr={e:?}");
                            }
                        }
                    }

                    let Some(ch) = found_ch else {
                        controller.record_ble_diagnostic(
                            false,
                            Some(format!("{adv_diag} • {ch_err}")),
                        );
                        continue;
                    };

                    let ctrl_n = Arc::clone(&controller);
                    let val_handler = TypedEventHandler::<
                        GattCharacteristic,
                        GattValueChangedEventArgs,
                    >::new(move |_s, args| {
                        if let Some(args) = args {
                            if let Ok(buf) = args.CharacteristicValue() {
                                if let Ok(bytes) = ibuffer_to_vec(&buf) {
                                    ctrl_n.handle_incoming_frame(&bytes, rssi);
                                }
                            }
                        }
                        Ok(())
                    });
                    let _ = ch.ValueChanged(&val_handler);
                    let cccd_status = ch
                        .WriteClientCharacteristicConfigurationDescriptorAsync(
                            GattClientCharacteristicConfigurationDescriptorValue::Notify,
                        )
                        .and_then(|op| op.get())
                        .ok();

                    // Brief pause so Android's BluetoothGattServer finishes onDescriptorWriteRequest
                    std::thread::sleep(Duration::from_millis(120));

                    let peer_conn = RemotePeerConn {
                        _device: device,
                        _service: svc,
                        session: session_opt,
                        characteristic: ch,
                        consecutive_failures: 0,
                    };
                    let frame_budget = peer_conn.effective_frame_budget();
                    let pdu_dbg = peer_conn
                        .session
                        .as_ref()
                        .and_then(|s| s.MaxPduSize().ok())
                        .unwrap_or(0);
                    let announce_pkt = controller.build_announce_packet();
                    let mut ann_status = "OK".to_string();
                    for frame in split_into_frames(&announce_pkt, frame_budget) {
                        if let Err(err) = write_frame_verified(&peer_conn.characteristic, &frame) {
                            ann_status = err;
                        }
                    }

                    // Always keep the connected peer handle alive even if the first announce needs a retry
                    connected.lock().unwrap().insert(addr, peer_conn);
                    controller.record_ble_diagnostic(
                        false,
                        Some(format!(
                            "{adv_diag} • linked(pdu={pdu_dbg}, cccd={cccd_status:?}, ann={ann_status})"
                        )),
                    );
                }

                // Drain outbound Bitchat packets to BOTH Peripheral subscribers AND connected Central peers
                while let Ok(packet) = outbound_rx.try_recv() {
                    if let Some(ref lch) = local_char {
                        let _ = notify_peripheral_subscribers(lch, &packet);
                    }

                    let mut dead_addrs = Vec::new();
                    {
                        let mut map = connected.lock().unwrap();
                        for (&addr, peer) in map.iter_mut() {
                            let frames = split_into_frames(&packet, peer.effective_frame_budget());
                            let multi = frames.len() > 1;
                            let mut peer_ok = true;
                            for frame in frames {
                                if write_frame_verified(&peer.characteristic, &frame).is_err() {
                                    peer_ok = false;
                                    break;
                                }
                                if multi {
                                    std::thread::sleep(Duration::from_millis(35));
                                }
                            }
                            if peer_ok {
                                peer.consecutive_failures = 0;
                            } else {
                                peer.consecutive_failures =
                                    peer.consecutive_failures.saturating_add(1);
                                if peer.consecutive_failures >= 3 {
                                    dead_addrs.push(addr);
                                }
                            }
                        }
                    }
                    if !dead_addrs.is_empty() {
                        let mut map = connected.lock().unwrap();
                        for addr in dead_addrs {
                            map.remove(&addr);
                            last_attempt.remove(&addr);
                        }
                    }
                }

                // Update live BLE link summary counts for the Nearby tab
                let central_count = connected.lock().unwrap().len();
                let sub_count = local_char
                    .as_ref()
                    .and_then(|c| c.SubscribedClients().ok())
                    .and_then(|v| v.Size().ok())
                    .unwrap_or(0) as usize;
                controller.update_link_counts(central_count, sub_count);

                // Periodic 25-second heartbeat & stale peer cleanup
                if last_heartbeat.elapsed() >= Duration::from_secs(25) {
                    last_heartbeat = Instant::now();
                    controller.prune_stale_peers();
                    let announce_pkt = controller.build_announce_packet();
                    if let Some(ref lch) = local_char {
                        let _ = notify_peripheral_subscribers(lch, &announce_pkt);
                    }
                    let mut dead_addrs = Vec::new();
                    {
                        let mut map = connected.lock().unwrap();
                        for (&addr, peer) in map.iter_mut() {
                            let mut hb_ok = true;
                            for frame in
                                split_into_frames(&announce_pkt, peer.effective_frame_budget())
                            {
                                if write_frame_verified(&peer.characteristic, &frame).is_err() {
                                    hb_ok = false;
                                    break;
                                }
                            }
                            if hb_ok {
                                peer.consecutive_failures = 0;
                            } else {
                                peer.consecutive_failures =
                                    peer.consecutive_failures.saturating_add(1);
                                if peer.consecutive_failures >= 3 {
                                    dead_addrs.push(addr);
                                }
                            }
                        }
                    }
                    if !dead_addrs.is_empty() {
                        let mut map = connected.lock().unwrap();
                        for addr in dead_addrs {
                            map.remove(&addr);
                            last_attempt.remove(&addr);
                        }
                    }
                }

                std::thread::sleep(Duration::from_millis(120));
            }

            // Clean deterministic BLE teardown
            let _ = watcher.Stop();
            if let Some(provider) = gatt_provider.take() {
                let _ = provider.StopAdvertising();
            }
            connected.lock().unwrap().clear();
            if com_inited {
                unsafe { CoUninitialize() };
            }
        })
        .expect("spawn WinRT BLE mesh worker");
}

#[cfg(not(windows))]
pub fn spawn_ble_transport(
    controller: Arc<MeshController>,
    _outbound_rx: tokio::sync::mpsc::Receiver<BitchatPacket>,
    _stop_rx: tokio::sync::watch::Receiver<bool>,
) {
    controller.set_transport_status(
        MeshTransportState::Unsupported,
        false,
        Some("Native WinRT BLE transport is only available on Windows.".to_string()),
    );
}
