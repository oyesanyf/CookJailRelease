use crate::mesh::{BitchatPacket, MeshController, MeshTransportState};
use std::sync::{Arc, Condvar, Mutex};

struct DoneGuard(Arc<(Mutex<bool>, Condvar)>);

impl Drop for DoneGuard {
    fn drop(&mut self) {
        let (lock, cvar) = &*self.0;
        if let Ok(mut done) = lock.lock() {
            *done = true;
            cvar.notify_all();
        }
    }
}

#[cfg(windows)]
pub fn spawn_ble_transport(
    controller: Arc<MeshController>,
    mut outbound_rx: tokio::sync::mpsc::Receiver<BitchatPacket>,
    stop_rx: tokio::sync::watch::Receiver<bool>,
    done_signal: Arc<(Mutex<bool>, Condvar)>,
) {
    use crate::mesh::{
        extract_service_data_peer_id, split_into_frames, BleConnectBackoff,
        BITCHAT_CHARACTERISTIC_UUID_U128, BITCHAT_SERVICE_UUID_U128, DEFAULT_MAX_FRAME_BYTES,
    };
    use std::collections::HashMap;
    use std::time::{Duration, Instant};
    use windows::core::{IInspectable, GUID};
    use windows::Devices::Bluetooth::Advertisement::{
        BluetoothLEAdvertisement, BluetoothLEAdvertisementDataTypes, BluetoothLEAdvertisementFilter,
        BluetoothLEAdvertisementReceivedEventArgs, BluetoothLEAdvertisementType,
        BluetoothLEAdvertisementWatcher, BluetoothLEScanningMode,
    };
    use windows::Devices::Bluetooth::GenericAttributeProfile::{
        GattCharacteristic, GattCharacteristicProperties,
        GattClientCharacteristicConfigurationDescriptorValue, GattCommunicationStatus,
        GattDeviceService, GattLocalCharacteristic, GattLocalCharacteristicParameters,
        GattProtectionLevel, GattReadRequestedEventArgs, GattServiceProvider,
        GattServiceProviderAdvertisementStatus, GattServiceProviderAdvertisementStatusChangedEventArgs,
        GattServiceProviderAdvertisingParameters, GattSession, GattValueChangedEventArgs,
        GattWriteOption, GattWriteRequestedEventArgs,
    };
    use windows::Devices::Bluetooth::{
        BluetoothAdapter, BluetoothAddressType, BluetoothCacheMode, BluetoothConnectionStatus,
        BluetoothError, BluetoothLEDevice,
    };
    use windows::Devices::Radios::{Radio, RadioKind, RadioState};
    use windows::Foundation::TypedEventHandler;
    use windows::Storage::Streams::{DataReader, DataWriter, IBuffer};
    use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};

    fn format_bt_error(err: BluetoothError) -> &'static str {
        match err {
            BluetoothError::Success => "OK",
            BluetoothError::RadioNotAvailable => "RadioNotAvailable",
            BluetoothError::ResourceInUse => "ResourceInUse",
            BluetoothError::DeviceNotConnected => "DeviceNotConnected",
            BluetoothError::OtherError => "OtherError",
            BluetoothError::DisabledByPolicy => "DisabledByPolicy",
            BluetoothError::NotSupported => "NotSupported",
            BluetoothError::DisabledByUser => "DisabledByUser",
            BluetoothError::ConsentRequired => "ConsentRequired",
            BluetoothError::TransportNotSupported => "TransportNotSupported",
            _ => "Unknown",
        }
    }

    fn format_comm_status(status: GattCommunicationStatus) -> &'static str {
        match status {
            GattCommunicationStatus::Success => "Success",
            GattCommunicationStatus::Unreachable => "Unreachable",
            GattCommunicationStatus::ProtocolError => "ProtocolError",
            GattCommunicationStatus::AccessDenied => "AccessDenied",
            _ => "Unknown",
        }
    }

    fn format_adv_status(status: GattServiceProviderAdvertisementStatus) -> &'static str {
        match status {
            GattServiceProviderAdvertisementStatus::Created => "Created",
            GattServiceProviderAdvertisementStatus::Stopped => "Stopped",
            GattServiceProviderAdvertisementStatus::Started => "Started",
            GattServiceProviderAdvertisementStatus::Aborted => "Aborted",
            GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData => {
                "StartedPartial"
            }
            _ => "Unknown",
        }
    }

    fn is_adv_running(status: GattServiceProviderAdvertisementStatus) -> bool {
        status == GattServiceProviderAdvertisementStatus::Started
            || status == GattServiceProviderAdvertisementStatus::StartedWithoutAllAdvertisementData
    }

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

    /// Writes a Bitchat frame to a connected remote GATT characteristic.
    /// Prefers WriteWithResponse (confirmed delivery + automatic ATT Long Write if MTU is small),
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
        let r_txt = match resp_res {
            Ok(s) => format_comm_status(s).to_string(),
            Err(e) => format!("{e:?}"),
        };
        let nr_txt = match noresp_res {
            Ok(s) => format_comm_status(s).to_string(),
            Err(e) => format!("{e:?}"),
        };
        Err(format!("wR={r_txt}/wNR={nr_txt}"))
    }

    /// Sends a Bitchat packet to all subscribed Peripheral centrals sized to each client's
    /// negotiated MaxNotificationSize (avoiding silent truncation on small-MTU peers).
    fn notify_peripheral_subscribers(
        lch: &GattLocalCharacteristic,
        packet: &BitchatPacket,
    ) -> usize {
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
                if let Ok(max_notif) = client.MaxNotificationSize() {
                    let usable = max_notif as usize;
                    if usable >= 48 {
                        min_payload = min_payload.min(usable);
                    }
                } else if let Ok(session) = client.Session() {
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

    /// Explicit IClosable teardown on drop so WinRT never leaks Bluetooth handles
    /// (leaked BluetoothLEDevice / GattDeviceService handles cause persistent Unreachable errors).
    struct RemotePeerConn {
        device: BluetoothLEDevice,
        service: GattDeviceService,
        session: Option<GattSession>,
        characteristic: GattCharacteristic,
        peer_id_hint: Option<String>,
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

    impl Drop for RemotePeerConn {
        fn drop(&mut self) {
            if let Some(ref sess) = self.session {
                let _ = sess.SetMaintainConnection(false);
                let _ = sess.Close();
            }
            let _ = self.service.Close();
            let _ = self.device.Close();
        }
    }

    std::thread::Builder::new()
        .name("ccrm-winrt-ble".to_string())
        .spawn(move || {
            let _done_guard = DoneGuard(done_signal);
            let com_inited = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.is_ok();

            let service_guid = GUID::from_u128(BITCHAT_SERVICE_UUID_U128);
            let char_guid = GUID::from_u128(BITCHAT_CHARACTERISTIC_UUID_U128);
            let local_peer_id_hex = controller.local_peer_id_hex().to_string();

            // 1. Probe default Bluetooth adapter & LE support
            let mut can_try_peripheral = true;
            let mut adapter_diag: Option<String> = None;

            match BluetoothAdapter::GetDefaultAsync().and_then(|op| op.get()) {
                Ok(adapter) => {
                    if !adapter.IsLowEnergySupported().unwrap_or(false) {
                        controller.set_transport_status(
                            MeshTransportState::Unsupported,
                            false,
                            Some(
                                "This PC's Bluetooth hardware does not support Bluetooth Low Energy."
                                    .to_string(),
                            ),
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
                                    Some(
                                        "Bluetooth is turned OFF in Windows Settings. Enable Bluetooth and toggle Nearby Chat back ON."
                                            .to_string(),
                                    ),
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
                            Some(
                                "Bluetooth is turned OFF in Windows Settings. Turn Bluetooth ON and toggle Nearby Chat back ON."
                                    .to_string(),
                            ),
                        );
                        if com_inited {
                            unsafe { CoUninitialize() };
                        }
                        return;
                    }
                    adapter_diag = Some(err.to_string());
                }
            }

            // 2. Start BLE Peripheral GATT Service Provider (truthfully checking AdvertisementStatus)
            let mut gatt_provider: Option<GattServiceProvider> = None;
            let mut local_char: Option<GattLocalCharacteristic> = None;
            let mut peripheral_active = false;
            let adv_diag_shared: Arc<Mutex<String>> = Arc::new(Mutex::new(
                if can_try_peripheral {
                    "adv=init".to_string()
                } else {
                    "adv=centralOnly".to_string()
                },
            ));

            if can_try_peripheral {
                match GattServiceProvider::CreateAsync(service_guid).and_then(|op| op.get()) {
                    Ok(create_res) => {
                        let create_err = create_res.Error().unwrap_or(BluetoothError::OtherError);
                        if create_err == BluetoothError::Success {
                            if let Ok(provider) = create_res.ServiceProvider() {
                                if let Ok(params) = GattLocalCharacteristicParameters::new() {
                                    let _ = params.SetCharacteristicProperties(
                                        GattCharacteristicProperties::Read
                                            | GattCharacteristicProperties::Write
                                            | GattCharacteristicProperties::WriteWithoutResponse
                                            | GattCharacteristicProperties::Notify,
                                    );
                                    let _ =
                                        params.SetReadProtectionLevel(GattProtectionLevel::Plain);
                                    let _ =
                                        params.SetWriteProtectionLevel(GattProtectionLevel::Plain);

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
                                                                    let _ = req
                                                                        .RespondWithValue(&empty);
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
                                                                let raw_bytes = req
                                                                    .Value()
                                                                    .ok()
                                                                    .and_then(|val| {
                                                                        ibuffer_to_vec(&val).ok()
                                                                    });
                                                                // Respond immediately BEFORE packet processing so Android/iOS WriteWithResponse never times out
                                                                if req.Option().ok()
                                                                    == Some(
                                                                        GattWriteOption::WriteWithResponse,
                                                                    )
                                                                {
                                                                    let _ = req.Respond();
                                                                }
                                                                if let Some(bytes) = raw_bytes {
                                                                    ctrl_write
                                                                        .handle_incoming_frame(
                                                                            &bytes, -60,
                                                                        );
                                                                }
                                                            }
                                                            let _ = deferral.Complete();
                                                        }
                                                    }
                                                    Ok(())
                                                });
                                                let _ = ch.WriteRequested(&write_handler);

                                                let ctrl_sub = Arc::clone(&controller);
                                                let sub_handler = TypedEventHandler::<
                                                    GattLocalCharacteristic,
                                                    IInspectable,
                                                >::new(move |_sender, _args| {
                                                    ctrl_sub.enqueue_announce();
                                                    Ok(())
                                                });
                                                let _ = ch.SubscribedClientsChanged(&sub_handler);

                                                // Monitor live AdvertisementStatusChanged so Aborted errors are accurately reported
                                                let ctrl_adv = Arc::clone(&controller);
                                                let diag_ref = Arc::clone(&adv_diag_shared);
                                                let status_handler = TypedEventHandler::<
                                                    GattServiceProvider,
                                                    GattServiceProviderAdvertisementStatusChangedEventArgs,
                                                >::new(move |_sender, args| {
                                                    if let Some(args) = args {
                                                        if let Ok(st) = args.Status() {
                                                            let err_s = args
                                                                .Error()
                                                                .map(format_bt_error)
                                                                .unwrap_or("Unknown");
                                                            let txt = if is_adv_running(st) {
                                                                format!("adv={}", format_adv_status(st))
                                                            } else {
                                                                format!(
                                                                    "adv={}({err_s})",
                                                                    format_adv_status(st)
                                                                )
                                                            };
                                                            if let Ok(mut d) = diag_ref.lock() {
                                                                *d = txt.clone();
                                                            }
                                                            ctrl_adv.set_peripheral_active(
                                                                is_adv_running(st),
                                                                Some(txt),
                                                            );
                                                        }
                                                    }
                                                    Ok(())
                                                });
                                                let _ = provider
                                                    .AdvertisementStatusChanged(&status_handler);

                                                // Settle GATT DB before starting advertisement (bitchat-android pattern)
                                                std::thread::sleep(Duration::from_millis(150));

                                                let mut started_ok = false;
                                                if let Ok(adv_params) =
                                                    GattServiceProviderAdvertisingParameters::new()
                                                {
                                                    let _ = adv_params.SetIsDiscoverable(true);
                                                    let _ = adv_params.SetIsConnectable(true);
                                                    if provider
                                                        .StartAdvertisingWithParameters(&adv_params)
                                                        .is_ok()
                                                    {
                                                        std::thread::sleep(Duration::from_millis(
                                                            250,
                                                        ));
                                                        if let Ok(st) =
                                                            provider.AdvertisementStatus()
                                                        {
                                                            started_ok = is_adv_running(st);
                                                            if started_ok {
                                                                if let Ok(mut d) =
                                                                    adv_diag_shared.lock()
                                                                {
                                                                    *d = format!(
                                                                        "adv={}",
                                                                        format_adv_status(st)
                                                                    );
                                                                }
                                                            }
                                                        }
                                                    }
                                                }

                                                // Fallback retry with default WinRT StartAdvertising() if explicit params aborted
                                                if !started_ok {
                                                    let _ = provider.StopAdvertising();
                                                    std::thread::sleep(Duration::from_millis(400));
                                                    if provider.StartAdvertising().is_ok() {
                                                        std::thread::sleep(Duration::from_millis(
                                                            250,
                                                        ));
                                                        if let Ok(st) =
                                                            provider.AdvertisementStatus()
                                                        {
                                                            started_ok = is_adv_running(st);
                                                            if started_ok {
                                                                if let Ok(mut d) =
                                                                    adv_diag_shared.lock()
                                                                {
                                                                    *d = format!(
                                                                        "adv={}",
                                                                        format_adv_status(st)
                                                                    );
                                                                }
                                                            }
                                                        }
                                                    }
                                                }

                                                if started_ok {
                                                    peripheral_active = true;
                                                    local_char = Some(ch);
                                                    gatt_provider = Some(provider);
                                                } else {
                                                    // Cleanly release aborted provider so Central role has zero radio contention
                                                    let st_txt = provider
                                                        .AdvertisementStatus()
                                                        .map(format_adv_status)
                                                        .unwrap_or("Aborted");
                                                    let _ = provider.StopAdvertising();
                                                    if let Ok(mut d) = adv_diag_shared.lock() {
                                                        if !d.contains("Aborted(") {
                                                            *d = format!("adv={st_txt}");
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if let Ok(mut d) = adv_diag_shared.lock() {
                            *d = format!("advCreate={}", format_bt_error(create_err));
                        }
                    }
                    Err(e) => {
                        if let Ok(mut d) = adv_diag_shared.lock() {
                            *d = format!("advCreateErr={e:?}");
                        }
                    }
                }
            }

            // 3. Start Filtered Active BLE Central Advertisement Watcher.
            // Hardware UUID filter (like v1.3.2 & bitchat-android) eliminates callback storms from
            // unrelated beacons, while pausing the watcher during connectGatt eliminates Unreachable(1).
            let (disc_tx, mut disc_rx) =
                tokio::sync::mpsc::channel::<(u64, BluetoothAddressType, i32, Option<String>)>(32);
            let (disconnect_tx, mut disconnect_rx) = tokio::sync::mpsc::channel::<u64>(16);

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
            if let (Ok(filter), Ok(adv_pat)) = (
                BluetoothLEAdvertisementFilter::new(),
                BluetoothLEAdvertisement::new(),
            ) {
                if let Ok(uuids) = adv_pat.ServiceUuids() {
                    let _ = uuids.Append(service_guid);
                }
                let _ = filter.SetAdvertisement(&adv_pat);
                let _ = watcher.SetAdvertisementFilter(&filter);
            }

            let ctrl_scan = Arc::clone(&controller);
            let recent_ads: Arc<Mutex<HashMap<u64, Instant>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let svc_data_128_type =
                BluetoothLEAdvertisementDataTypes::ServiceData128BitUuids().unwrap_or(0x21);
            let local_id_for_scan = local_peer_id_hex.clone();

            let recv_handler = TypedEventHandler::<
                BluetoothLEAdvertisementWatcher,
                BluetoothLEAdvertisementReceivedEventArgs,
            >::new(move |_sender, args| {
                if let Some(args) = args {
                    // Skip non-connectable advertisements (e.g. beacons) so we never waste 7s on Unreachable
                    if let Ok(adv_type) = args.AdvertisementType() {
                        if adv_type == BluetoothLEAdvertisementType::NonConnectableUndirected
                            || adv_type == BluetoothLEAdvertisementType::ScannableUndirected
                        {
                            return Ok(());
                        }
                    }

                    // Extract optional 8-byte peerID from 128-bit ServiceData if present
                    let mut peer_id_hint: Option<String> = None;
                    if let Ok(adv) = args.Advertisement() {
                        if let Ok(sections) = adv.GetSectionsByType(svc_data_128_type) {
                            let n = sections.Size().unwrap_or(0);
                            for i in 0..n {
                                if let Ok(sec) = sections.GetAt(i) {
                                    if let Ok(buf) = sec.Data() {
                                        if let Ok(bytes) = ibuffer_to_vec(&buf) {
                                            if let Some(pid) = extract_service_data_peer_id(&bytes)
                                            {
                                                peer_id_hint = Some(pid);
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if peer_id_hint.as_deref() == Some(local_id_for_scan.as_str()) {
                        return Ok(());
                    }

                    if let (Ok(addr), Ok(rssi)) =
                        (args.BluetoothAddress(), args.RawSignalStrengthInDBm())
                    {
                        let addr_type = args
                            .BluetoothAddressType()
                            .unwrap_or(BluetoothAddressType::Unspecified);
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
                            let _ = disc_tx.try_send((addr, addr_type, rssi as i32, peer_id_hint));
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

            let initial_adv_diag = adv_diag_shared.lock().unwrap().clone();
            let role_note = if peripheral_active {
                format!(
                    "Active as {} • 2-Way BLE (0 out / 0 sub • 0 ads • {initial_adv_diag})",
                    controller.local_handle()
                )
            } else {
                format!(
                    "Active as {} • Central BLE (0 out / 0 sub • 0 ads • {initial_adv_diag})",
                    controller.local_handle()
                )
            };
            controller.set_transport_status(
                MeshTransportState::Active,
                peripheral_active,
                Some(role_note),
            );
            controller.record_ble_diagnostic(false, Some(initial_adv_diag));

            let connected: Arc<Mutex<HashMap<u64, RemotePeerConn>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let mut backoff = BleConnectBackoff::default();
            let mut last_heartbeat = Instant::now();
            let mut watcher_running = true;
            let mut scan_phase_started = Instant::now();

            // 4. Dedicated BLE event loop: duty-cycled scan, pause-during-connect, explicit IClosable teardown
            loop {
                if *stop_rx.borrow() {
                    break;
                }

                // Process immediate disconnect events from BluetoothLEDevice::ConnectionStatusChanged
                while let Ok(disc_addr) = disconnect_rx.try_recv() {
                    let removed = connected.lock().unwrap().remove(&disc_addr).is_some();
                    if removed {
                        backoff.clear_addr(disc_addr);
                        let adv_now = adv_diag_shared.lock().unwrap().clone();
                        controller.record_ble_diagnostic(
                            false,
                            Some(format!("{adv_now} • peerDisconnected")),
                        );
                    }
                }

                // Connect at most ONE discovered peer per loop tick, pausing watcher during GATT setup
                if let Ok((addr, addr_type, rssi, peer_id_hint)) = disc_rx.try_recv() {
                    let already_or_full = {
                        let map = connected.lock().unwrap();
                        let dup_peer = peer_id_hint.as_deref().is_some_and(|pid| {
                            map.values()
                                .any(|p| p.peer_id_hint.as_deref() == Some(pid))
                        });
                        map.contains_key(&addr) || dup_peer || map.len() >= 6
                    };
                    if !already_or_full && backoff.is_allowed(addr, Instant::now()) {
                        // CRITICAL WINRT FIX: Stop active scan BEFORE connecting so Intel/Realtek HCI
                        // never drops CONNECT_IND / GATT discovery with Unreachable(1).
                        if watcher_running {
                            let _ = watcher.Stop();
                            watcher_running = false;
                            std::thread::sleep(Duration::from_millis(150));
                        }

                        let adv_now = adv_diag_shared.lock().unwrap().clone();
                        let dev_res = if addr_type != BluetoothAddressType::Unspecified {
                            BluetoothLEDevice::FromBluetoothAddressWithBluetoothAddressTypeAsync(
                                addr, addr_type,
                            )
                            .and_then(|op| op.get())
                            .or_else(|_| {
                                BluetoothLEDevice::FromBluetoothAddressAsync(addr)
                                    .and_then(|op| op.get())
                            })
                        } else {
                            BluetoothLEDevice::FromBluetoothAddressAsync(addr)
                                .and_then(|op| op.get())
                        };

                        match dev_res {
                            Err(e) => {
                                backoff.record_failure(addr, Instant::now());
                                controller.record_ble_diagnostic(
                                    false,
                                    Some(format!("{adv_now} • fromAddr={e:?}")),
                                );
                            }
                            Ok(device) => {
                                // Discover Bitchat GATT service BEFORE creating GattSession (prevents handle race).
                                // Retry Uncached -> Default/Cached (v1.3.2 path) -> Full Uncached enumeration.
                                let mut found_svc: Option<GattDeviceService> = None;
                                let mut svc_err = "noSvc".to_string();
                                for attempt in 0..3 {
                                    if *stop_rx.borrow() {
                                        break;
                                    }
                                    if attempt > 0 {
                                        std::thread::sleep(Duration::from_millis(450));
                                    }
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
                                            .GetGattServicesWithCacheModeAsync(
                                                BluetoothCacheMode::Uncached,
                                            )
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
                                                            } else {
                                                                let _ = s.Close();
                                                            }
                                                        }
                                                    }
                                                    if found_svc.is_some() {
                                                        break;
                                                    }
                                                    svc_err = format!("svcNotFound(n={len})");
                                                }
                                            } else {
                                                svc_err = format!(
                                                    "svcStatus={}",
                                                    status
                                                        .map(format_comm_status)
                                                        .unwrap_or("Err")
                                                );
                                            }
                                        }
                                        Err(e) => {
                                            svc_err = format!("svcErr={e:?}");
                                        }
                                    }
                                }

                                let Some(svc) = found_svc else {
                                    let _ = device.Close();
                                    backoff.record_failure(addr, Instant::now());
                                    controller.record_ble_diagnostic(
                                        false,
                                        Some(format!("{adv_now} • {svc_err}")),
                                    );
                                    // Resume scan cleanly below
                                    while disc_rx.try_recv().is_ok() {}
                                    if !*stop_rx.borrow() && watcher.Start().is_ok() {
                                        watcher_running = true;
                                        scan_phase_started = Instant::now();
                                    }
                                    continue;
                                };

                                // Discover Bitchat characteristic
                                let mut found_ch: Option<GattCharacteristic> = None;
                                let mut ch_err = "noChar".to_string();
                                for attempt in 0..2 {
                                    if attempt > 0 {
                                        std::thread::sleep(Duration::from_millis(200));
                                    }
                                    let res = match attempt {
                                        0 => svc
                                            .GetCharacteristicsForUuidWithCacheModeAsync(
                                                char_guid,
                                                BluetoothCacheMode::Uncached,
                                            )
                                            .and_then(|op| op.get()),
                                        _ => svc
                                            .GetCharacteristicsForUuidAsync(char_guid)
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
                                                ch_err = format!(
                                                    "charStatus={}",
                                                    status
                                                        .map(format_comm_status)
                                                        .unwrap_or("Err")
                                                );
                                            }
                                        }
                                        Err(e) => {
                                            ch_err = format!("charErr={e:?}");
                                        }
                                    }
                                }

                                let Some(ch) = found_ch else {
                                    let _ = svc.Close();
                                    let _ = device.Close();
                                    backoff.record_failure(addr, Instant::now());
                                    controller.record_ble_diagnostic(
                                        false,
                                        Some(format!("{adv_now} • {ch_err}")),
                                    );
                                    while disc_rx.try_recv().is_ok() {}
                                    if !*stop_rx.borrow() && watcher.Start().is_ok() {
                                        watcher_running = true;
                                        scan_phase_started = Instant::now();
                                    }
                                    continue;
                                };

                                // Subscribe to notifications (with 1 retry if GATT busy)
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

                                let mut cccd_status = ch
                                    .WriteClientCharacteristicConfigurationDescriptorAsync(
                                        GattClientCharacteristicConfigurationDescriptorValue::Notify,
                                    )
                                    .and_then(|op| op.get())
                                    .ok();
                                if cccd_status != Some(GattCommunicationStatus::Success) {
                                    std::thread::sleep(Duration::from_millis(250));
                                    cccd_status = ch
                                        .WriteClientCharacteristicConfigurationDescriptorAsync(
                                            GattClientCharacteristicConfigurationDescriptorValue::Notify,
                                        )
                                        .and_then(|op| op.get())
                                        .ok();
                                }

                                // Obtain the service's GattSession AFTER discovery and enable MaintainConnection
                                let session_opt = svc.Session().ok().or_else(|| {
                                    device
                                        .BluetoothDeviceId()
                                        .ok()
                                        .and_then(|id| GattSession::FromDeviceIdAsync(&id).ok())
                                        .and_then(|op| op.get().ok())
                                });
                                if let Some(ref sess) = session_opt {
                                    let _ = sess.SetMaintainConnection(true);
                                }

                                // Monitor ConnectionStatusChanged so disconnects clean up immediately
                                let disc_tx_ev = disconnect_tx.clone();
                                let conn_handler = TypedEventHandler::<
                                    BluetoothLEDevice,
                                    IInspectable,
                                >::new(move |sender, _args| {
                                    if let Some(dev) = sender {
                                        if dev.ConnectionStatus().ok()
                                            == Some(BluetoothConnectionStatus::Disconnected)
                                        {
                                            let _ = disc_tx_ev.try_send(addr);
                                        }
                                    }
                                    Ok(())
                                });
                                let _ = device.ConnectionStatusChanged(&conn_handler);

                                // Brief settle so Windows ATT MTU exchange & Android onDescriptorWriteRequest finish
                                std::thread::sleep(Duration::from_millis(200));

                                let peer_conn = RemotePeerConn {
                                    device,
                                    service: svc,
                                    session: session_opt,
                                    characteristic: ch,
                                    peer_id_hint,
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
                                    if let Err(err) =
                                        write_frame_verified(&peer_conn.characteristic, &frame)
                                    {
                                        ann_status = err;
                                    }
                                }

                                backoff.clear_addr(addr);
                                connected.lock().unwrap().insert(addr, peer_conn);
                                let cccd_txt = cccd_status
                                    .map(format_comm_status)
                                    .unwrap_or("Err");
                                controller.record_ble_diagnostic(
                                    false,
                                    Some(format!(
                                        "{adv_now} • linked(pdu={pdu_dbg}, cccd={cccd_txt}, ann={ann_status})"
                                    )),
                                );
                            }
                        }

                        // Drain queued duplicate ads from during the connect attempt, then resume scanning
                        while disc_rx.try_recv().is_ok() {}
                        if !*stop_rx.borrow() && watcher.Start().is_ok() {
                            watcher_running = true;
                            scan_phase_started = Instant::now();
                        }
                    }
                }

                // Drain outbound Bitchat packets to BOTH Peripheral subscribers AND connected Central peers
                while let Ok(packet) = outbound_rx.try_recv() {
                    if let Some(ref lch) = local_char {
                        let _ = notify_peripheral_subscribers(lch, &packet);
                    }

                    let mut dead_addrs = Vec::new();
                    let mut last_write_err: Option<String> = None;
                    {
                        let mut map = connected.lock().unwrap();
                        for (&addr, peer) in map.iter_mut() {
                            let frames = split_into_frames(&packet, peer.effective_frame_budget());
                            let multi = frames.len() > 1;
                            let mut peer_ok = true;
                            for frame in frames {
                                if let Err(err) = write_frame_verified(&peer.characteristic, &frame)
                                {
                                    peer_ok = false;
                                    last_write_err = Some(err);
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
                    if let Some(err) = last_write_err {
                        let adv_now = adv_diag_shared.lock().unwrap().clone();
                        controller.record_ble_diagnostic(
                            false,
                            Some(format!("{adv_now} • txErr={err}")),
                        );
                    }
                    if !dead_addrs.is_empty() {
                        let mut map = connected.lock().unwrap();
                        for addr in dead_addrs {
                            map.remove(&addr);
                            backoff.record_failure(addr, Instant::now());
                        }
                    }
                }

                // Update live BLE link counts
                let central_count = connected.lock().unwrap().len();
                let sub_count = local_char
                    .as_ref()
                    .and_then(|c| c.SubscribedClients().ok())
                    .and_then(|v| v.Size().ok())
                    .unwrap_or(0) as usize;
                controller.update_link_counts(central_count, sub_count);

                // Duty-cycle scanning (8s ON / 2s OFF when searching; 4s ON / 6s OFF when linked)
                // Mirrors bitchat-android PowerManager so the BLE radio gets quiet airtime for connections.
                let has_links = central_count > 0 || sub_count > 0;
                let on_dur = if has_links {
                    Duration::from_secs(4)
                } else {
                    Duration::from_secs(8)
                };
                let off_dur = if has_links {
                    Duration::from_secs(6)
                } else {
                    Duration::from_secs(2)
                };
                if watcher_running && scan_phase_started.elapsed() >= on_dur {
                    let _ = watcher.Stop();
                    watcher_running = false;
                    scan_phase_started = Instant::now();
                } else if !watcher_running && scan_phase_started.elapsed() >= off_dur {
                    if watcher.Start().is_ok() {
                        watcher_running = true;
                        scan_phase_started = Instant::now();
                    }
                }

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
                            backoff.record_failure(addr, Instant::now());
                        }
                    }
                }

                std::thread::sleep(Duration::from_millis(120));
            }

            // Clean deterministic BLE teardown (explicit IClosable::Close via Drop + provider settle)
            let _ = watcher.Stop();
            connected.lock().unwrap().clear();
            if let Some(provider) = gatt_provider.take() {
                let _ = provider.StopAdvertising();
                std::thread::sleep(Duration::from_millis(250));
            }
            drop(local_char);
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
    done_signal: Arc<(Mutex<bool>, Condvar)>,
) {
    let _done_guard = DoneGuard(done_signal);
    controller.set_transport_status(
        MeshTransportState::Unsupported,
        false,
        Some("Native WinRT BLE transport is only available on Windows.".to_string()),
    );
}
