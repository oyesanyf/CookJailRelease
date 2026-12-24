use crate::mesh::{MeshController, MeshTransportState};
use std::sync::Arc;

#[cfg(windows)]
pub fn spawn_ble_transport(
    controller: Arc<MeshController>,
    mut outbound_rx: tokio::sync::mpsc::Receiver<Vec<Vec<u8>>>,
    stop_rx: tokio::sync::watch::Receiver<bool>,
) {
    use crate::mesh::{BITCHAT_CHARACTERISTIC_UUID_U128, BITCHAT_SERVICE_UUID_U128};
    use std::collections::HashMap;
    use std::sync::Mutex;
    use std::time::{Duration, Instant};
    use windows::core::GUID;
    use windows::Devices::Bluetooth::Advertisement::{
        BluetoothLEAdvertisement, BluetoothLEAdvertisementFilter,
        BluetoothLEAdvertisementReceivedEventArgs, BluetoothLEAdvertisementWatcher,
        BluetoothLEScanningMode,
    };
    use windows::Devices::Bluetooth::GenericAttributeProfile::{
        GattCharacteristic, GattCharacteristicProperties,
        GattClientCharacteristicConfigurationDescriptorValue, GattCommunicationStatus,
        GattLocalCharacteristic, GattLocalCharacteristicParameters, GattProtectionLevel,
        GattServiceProvider, GattServiceProviderAdvertisingParameters, GattValueChangedEventArgs,
        GattWriteOption, GattWriteRequestedEventArgs,
    };
    use windows::Devices::Bluetooth::{BluetoothAdapter, BluetoothError, BluetoothLEDevice};
    use windows::Devices::Radios::RadioState;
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

    std::thread::Builder::new()
        .name("ccrm-winrt-ble".to_string())
        .spawn(move || {
            let com_inited = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) }.is_ok();

            let service_guid = GUID::from_u128(BITCHAT_SERVICE_UUID_U128);
            let char_guid = GUID::from_u128(BITCHAT_CHARACTERISTIC_UUID_U128);

            // 1. Probe default Bluetooth adapter & LE support
            let adapter = match BluetoothAdapter::GetDefaultAsync().and_then(|op| op.get()) {
                Ok(a) => a,
                Err(_) => {
                    controller.set_transport_status(
                        MeshTransportState::Unsupported,
                        false,
                        Some("No Bluetooth Low Energy adapter found on this PC.".to_string()),
                    );
                    if com_inited {
                        unsafe { CoUninitialize() };
                    }
                    return;
                }
            };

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

            // 2. Start BLE Peripheral GATT Service Provider (if hardware supports Peripheral role)
            let mut gatt_provider: Option<GattServiceProvider> = None;
            let mut local_char: Option<GattLocalCharacteristic> = None;
            let mut peripheral_active = false;

            if adapter.IsPeripheralRoleSupported().unwrap_or(false) {
                if let Ok(create_res) =
                    GattServiceProvider::CreateAsync(service_guid).and_then(|op| op.get())
                {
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
                                                            let _ = req.Respond();
                                                        }
                                                        let _ = deferral.Complete();
                                                    }
                                                }
                                                Ok(())
                                            });
                                            let _ = ch.WriteRequested(&write_handler);

                                            if let Ok(adv_params) =
                                                GattServiceProviderAdvertisingParameters::new()
                                            {
                                                let _ = adv_params.SetIsDiscoverable(true);
                                                let _ = adv_params.SetIsConnectable(true);
                                                if provider
                                                    .StartAdvertisingWithParameters(&adv_params)
                                                    .is_ok()
                                                {
                                                    peripheral_active = true;
                                                    local_char = Some(ch);
                                                    gatt_provider = Some(provider);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Start BLE Central Advertisement Watcher filtered to Bitchat v2 Service UUID
            let (disc_tx, mut disc_rx) = tokio::sync::mpsc::channel::<(u64, i32)>(32);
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
            if let (Ok(filter), Ok(adv)) = (
                BluetoothLEAdvertisementFilter::new(),
                BluetoothLEAdvertisement::new(),
            ) {
                if let Ok(uuids) = adv.ServiceUuids() {
                    let _ = uuids.Append(service_guid);
                }
                let _ = filter.SetAdvertisement(&adv);
                let _ = watcher.SetAdvertisementFilter(&filter);
            }

            let recv_handler = TypedEventHandler::<
                BluetoothLEAdvertisementWatcher,
                BluetoothLEAdvertisementReceivedEventArgs,
            >::new(move |_sender, args| {
                if let Some(args) = args {
                    if let (Ok(addr), Ok(rssi)) =
                        (args.BluetoothAddress(), args.RawSignalStrengthInDBm())
                    {
                        let _ = disc_tx.try_send((addr, rssi as i32));
                    }
                }
                Ok(())
            });
            let _ = watcher.Received(&recv_handler);
            if let Err(e) = watcher.Start() {
                if let Some(p) = gatt_provider.take() {
                    let _ = p.StopAdvertising();
                }
                controller.set_transport_status(
                    MeshTransportState::Off,
                    false,
                    Some(format!("Windows BLE scan start failed: {e}")),
                );
                if com_inited {
                    unsafe { CoUninitialize() };
                }
                return;
            }

            let role_note = if peripheral_active {
                format!(
                    "Active as {} • Central + Peripheral BLE (Android & iPhone compatible)",
                    controller.local_handle()
                )
            } else {
                format!(
                    "Active as {} • Central BLE scan active (connects to nearby phones)",
                    controller.local_handle()
                )
            };
            controller.set_transport_status(
                MeshTransportState::Active,
                peripheral_active,
                Some(role_note),
            );

            // Track connected remote Bitchat GATT devices (bounded to 6 peers)
            struct RemotePeerConn {
                _device: BluetoothLEDevice,
                characteristic: GattCharacteristic,
            }
            let connected: Arc<Mutex<HashMap<u64, RemotePeerConn>>> =
                Arc::new(Mutex::new(HashMap::new()));
            let mut last_heartbeat = Instant::now();

            // 4. Dedicated BLE event loop: handles newly discovered peers, outbound frames, and 25s heartbeats
            loop {
                if *stop_rx.borrow() {
                    break;
                }

                // Connect newly discovered BLE advertisements carrying the Bitchat v2 Service UUID
                while let Ok((addr, rssi)) = disc_rx.try_recv() {
                    let already_or_full = {
                        let map = connected.lock().unwrap();
                        map.contains_key(&addr) || map.len() >= 6
                    };
                    if already_or_full {
                        continue;
                    }
                    if let Ok(device) =
                        BluetoothLEDevice::FromBluetoothAddressAsync(addr).and_then(|op| op.get())
                    {
                        if let Ok(svcs) = device
                            .GetGattServicesForUuidAsync(service_guid)
                            .and_then(|op| op.get())
                        {
                            if svcs.Status().ok() == Some(GattCommunicationStatus::Success) {
                                if let Ok(svc_list) = svcs.Services() {
                                    if svc_list.Size().unwrap_or(0) > 0 {
                                        if let Ok(svc) = svc_list.GetAt(0) {
                                            if let Ok(chars) = svc
                                                .GetCharacteristicsForUuidAsync(char_guid)
                                                .and_then(|op| op.get())
                                            {
                                                if chars.Status().ok()
                                                    == Some(GattCommunicationStatus::Success)
                                                {
                                                    if let Ok(ch_list) = chars.Characteristics() {
                                                        if ch_list.Size().unwrap_or(0) > 0 {
                                                            if let Ok(ch) = ch_list.GetAt(0) {
                                                                let ctrl_n =
                                                                    Arc::clone(&controller);
                                                                let val_handler = TypedEventHandler::<
                                                                    GattCharacteristic,
                                                                    GattValueChangedEventArgs,
                                                                >::new(
                                                                    move |_s, args| {
                                                                        if let Some(args) = args {
                                                                            if let Ok(buf) = args
                                                                                .CharacteristicValue(
                                                                                )
                                                                            {
                                                                                if let Ok(bytes) =
                                                                                    ibuffer_to_vec(
                                                                                        &buf,
                                                                                    )
                                                                                {
                                                                                    ctrl_n.handle_incoming_frame(&bytes, rssi);
                                                                                }
                                                                            }
                                                                        }
                                                                        Ok(())
                                                                    },
                                                                );
                                                                let _ =
                                                                    ch.ValueChanged(&val_handler);
                                                                let _ = ch
                                                                    .WriteClientCharacteristicConfigurationDescriptorAsync(
                                                                        GattClientCharacteristicConfigurationDescriptorValue::Notify,
                                                                    )
                                                                    .and_then(|op| op.get());

                                                                // Send immediate ANNOUNCE to newly connected peer
                                                                for frame in
                                                                    controller.build_announce_frames()
                                                                {
                                                                    if let Ok(buf) =
                                                                        vec_to_ibuffer(&frame)
                                                                    {
                                                                        let _ = ch
                                                                            .WriteValueWithOptionAsync(
                                                                                &buf,
                                                                                GattWriteOption::WriteWithoutResponse,
                                                                            )
                                                                            .and_then(|op| op.get());
                                                                    }
                                                                }

                                                                connected.lock().unwrap().insert(
                                                                    addr,
                                                                    RemotePeerConn {
                                                                        _device: device,
                                                                        characteristic: ch,
                                                                    },
                                                                );
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Drain outbound Bitchat frames to both Peripheral subscribers and connected Central peers
                while let Ok(frames) = outbound_rx.try_recv() {
                    let frame_count = frames.len();
                    for frame in frames {
                        if let Ok(buf) = vec_to_ibuffer(&frame) {
                            if let Some(ref lch) = local_char {
                                let _ = lch.NotifyValueAsync(&buf).and_then(|op| op.get());
                            }
                            let mut dead_addrs = Vec::new();
                            {
                                let map = connected.lock().unwrap();
                                for (&addr, peer) in map.iter() {
                                    let res = peer
                                        .characteristic
                                        .WriteValueWithOptionAsync(
                                            &buf,
                                            GattWriteOption::WriteWithoutResponse,
                                        )
                                        .and_then(|op| op.get());
                                    if res.is_err() {
                                        dead_addrs.push(addr);
                                    }
                                }
                            }
                            if !dead_addrs.is_empty() {
                                let mut map = connected.lock().unwrap();
                                for addr in dead_addrs {
                                    map.remove(&addr);
                                }
                            }
                        }
                        if frame_count > 1 {
                            std::thread::sleep(Duration::from_millis(35));
                        }
                    }
                }

                // Periodic 25-second heartbeat & stale peer cleanup
                if last_heartbeat.elapsed() >= Duration::from_secs(25) {
                    last_heartbeat = Instant::now();
                    controller.prune_stale_peers();
                    for frame in controller.build_announce_frames() {
                        if let Ok(buf) = vec_to_ibuffer(&frame) {
                            if let Some(ref lch) = local_char {
                                let _ = lch.NotifyValueAsync(&buf).and_then(|op| op.get());
                            }
                            let map = connected.lock().unwrap();
                            for peer in map.values() {
                                let _ = peer
                                    .characteristic
                                    .WriteValueWithOptionAsync(
                                        &buf,
                                        GattWriteOption::WriteWithoutResponse,
                                    )
                                    .and_then(|op| op.get());
                            }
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
    _outbound_rx: tokio::sync::mpsc::Receiver<Vec<Vec<u8>>>,
    _stop_rx: tokio::sync::watch::Receiver<bool>,
) {
    controller.set_transport_status(
        MeshTransportState::Unsupported,
        false,
        Some("Native WinRT BLE transport is only available on Windows.".to_string()),
    );
}
