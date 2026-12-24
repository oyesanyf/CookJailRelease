import Foundation
import CoreBluetooth
import CookJailReleaseCore

struct MeshUiSnapshot: Equatable, Sendable {
    var transportState: MeshTransportState = .off
    var localHandle: String = ""
    var localPeerIdHex: String = ""
    var centralLinks: Int = 0
    var peripheralSubscribers: Int = 0
    var peers: [MeshPeer] = []
    var messages: [MeshShiftMessage] = []
    var latestRelayedSummary: MeshQueueSummary?
    var mutedPeerIds: Set<String> = []
    var statusNote: String?
}

/// Opt-in dual-role CoreBluetooth (Central + Peripheral) BLE mesh transport compatible
/// with the public-domain Bitchat v2 BLE service UUID. Uses ephemeral per-shift random
/// 8-byte peer IDs and never transmits private watchlists or user notes.
final class BleMeshManager: NSObject {
    private static let peerStaleMs: Int64 = 90_000
    private static let maxMessagesInRam = 80
    private static let announceIntervalSeconds: Double = 25.0
    private static let relayMinSpacingMs: Int64 = 180_000
    private static let maxConnectedPeripherals = 6

    private let serviceUUID = CBUUID(string: BitchatWireSpec.serviceUuidString)
    private let characteristicUUID = CBUUID(string: BitchatWireSpec.characteristicUuidString)
    private let bleQueue = DispatchQueue(label: "org.chicago.cookjailrelease.ble.mesh", qos: .utility)

    private let localSenderId: Data
    private let localPeerIdHex: String
    private let localHandle: String

    private let deduplicator = MeshPacketDeduplicator(maxEntries: 512)
    private let reassembler = MeshFragmentReassembler(maxConcurrentTransfers: 32)

    private var centralManager: CBCentralManager?
    private var peripheralManager: CBPeripheralManager?
    private var serverCharacteristic: CBMutableCharacteristic?
    private var heartbeatTimer: DispatchSourceTimer?

    private var isRunning = false
    private var lastSnapshotBroadcastMs: Int64 = 0
    private var peerMap: [String: MeshPeer] = [:]
    private var discoveredPeripherals: [UUID: CBPeripheral] = [:]
    private var peerCharacteristics: [UUID: CBCharacteristic] = [:]
    private var subscribedCentrals: [UUID: CBCentral] = [:]
    private var pendingNotifyFrames: [Data] = []
    private var lastConnectFailureMs: [UUID: Int64] = [:]
    private var serviceDiscoveryRetries: [UUID: Int] = [:]
    private var consecutiveWriteFailures: [UUID: Int] = [:]
    private var currentSnapshot: MeshUiSnapshot

    var onStateChange: ((MeshUiSnapshot) -> Void)?

    override init() {
        let sender = BitchatWireSpec.generateEphemeralSenderId()
        let hex = BitchatWireSpec.toHex(sender)
        let handle = BitchatWireSpec.defaultEphemeralHandle(senderId: sender)
        self.localSenderId = sender
        self.localPeerIdHex = hex
        self.localHandle = handle
        self.currentSnapshot = MeshUiSnapshot(
            transportState: .off,
            localHandle: handle,
            localPeerIdHex: hex
        )
        super.init()
    }

    deinit {
        heartbeatTimer?.cancel()
    }

    var initialSnapshot: MeshUiSnapshot {
        currentSnapshot
    }

    func startMesh() {
        bleQueue.async { [weak self] in
            guard let self else { return }
            guard !self.isRunning else { return }

            let auth = CBManager.authorization
            if auth == .denied || auth == .restricted {
                self.mutateSnapshot { snap in
                    snap.transportState = .permissionRequired
                    #if os(macOS)
                    snap.statusNote = "Allow Bluetooth in System Settings -> Privacy & Security -> Bluetooth to use Nearby Shift Chat."
                    #else
                    snap.statusNote = "Allow Bluetooth in iPhone Settings to use Nearby Shift Chat."
                    #endif
                }
                return
            }

            self.isRunning = true
            self.centralManager = CBCentralManager(
                delegate: self,
                queue: self.bleQueue,
                options: [CBCentralManagerOptionShowPowerAlertKey: true]
            )
            self.peripheralManager = CBPeripheralManager(
                delegate: self,
                queue: self.bleQueue,
                options: [CBPeripheralManagerOptionShowPowerAlertKey: false]
            )
            self.startHeartbeatLocked()
            self.mutateSnapshot { snap in
                snap.transportState = .active
                snap.statusNote = "Active as \(self.localHandle) • Ephemeral shift ID"
            }
        }
    }

    func stopMesh() {
        bleQueue.async { [weak self] in
            guard let self else { return }
            self.isRunning = false
            self.heartbeatTimer?.cancel()
            self.heartbeatTimer = nil

            if let central = self.centralManager {
                if central.state == .poweredOn {
                    central.stopScan()
                }
                for peripheral in self.discoveredPeripherals.values {
                    central.cancelPeripheralConnection(peripheral)
                }
            }
            if let peripheralMgr = self.peripheralManager {
                if peripheralMgr.isAdvertising {
                    peripheralMgr.stopAdvertising()
                }
                if peripheralMgr.state == .poweredOn {
                    peripheralMgr.removeAllServices()
                }
            }

            self.centralManager = nil
            self.peripheralManager = nil
            self.serverCharacteristic = nil
            self.discoveredPeripherals.removeAll()
            self.peerCharacteristics.removeAll()
            self.subscribedCentrals.removeAll()
            self.pendingNotifyFrames.removeAll()
            self.lastConnectFailureMs.removeAll()
            self.serviceDiscoveryRetries.removeAll()
            self.consecutiveWriteFailures.removeAll()
            self.peerMap.removeAll()
            self.reassembler.clear()

            self.mutateSnapshot { snap in
                snap.transportState = .off
                snap.centralLinks = 0
                snap.peripheralSubscribers = 0
                snap.peers = []
                snap.statusNote = nil
            }
        }
    }

    func sendShiftMessage(_ rawText: String, onPosted: (() -> Void)? = nil) {
        bleQueue.async { [weak self] in
            guard let self, self.isRunning else { return }
            let clean = BitchatWireSpec.sanitizeUserMessage(rawText)
            guard !clean.isEmpty else { return }

            let nowMs = Self.nowEpochMs()
            let packet = BitchatPacket(
                type: BitchatWireSpec.typeMessage,
                ttl: BitchatWireSpec.defaultTtl,
                timestampMs: nowMs,
                senderId: self.localSenderId,
                payload: Data(clean.utf8)
            )
            let key = packet.dedupKey()
            _ = self.deduplicator.markIfNew(key)

            let msg = MeshShiftMessage(
                id: key,
                senderIdHex: self.localPeerIdHex,
                senderHandle: self.localHandle,
                text: clean,
                timestampMs: nowMs,
                hopCount: 0,
                isFromSelf: true
            )
            self.appendMessageLocked(msg)
            self.broadcastPacketLocked(packet)
            if let onPosted {
                DispatchQueue.main.async {
                    onPosted()
                }
            }
        }
    }

    func broadcastPublicBoardSnapshot(_ snapshot: QueueSnapshot, force: Bool = false) {
        bleQueue.async { [weak self] in
            guard let self, self.isRunning else { return }
            guard !snapshot.isFromOfflineCache else { return }
            let nowMs = Self.nowEpochMs()
            if !force && nowMs - self.lastSnapshotBroadcastMs < Self.relayMinSpacingMs {
                return
            }
            self.lastSnapshotBroadcastMs = nowMs

            let summary = MeshQueueSummary.fromPublicSnapshot(snapshot)
            let wire = summary.toWireMessage()
            let packet = BitchatPacket(
                type: BitchatWireSpec.typeMessage,
                ttl: BitchatWireSpec.defaultTtl,
                timestampMs: nowMs,
                senderId: self.localSenderId,
                payload: Data(wire.utf8)
            )
            _ = self.deduplicator.markIfNew(packet.dedupKey())
            self.broadcastPacketLocked(packet)
        }
    }

    func toggleMutePeer(_ peerIdHex: String) {
        bleQueue.async { [weak self] in
            guard let self else { return }
            self.mutateSnapshot { snap in
                if snap.mutedPeerIds.contains(peerIdHex) {
                    snap.mutedPeerIds.remove(peerIdHex)
                } else {
                    snap.mutedPeerIds.insert(peerIdHex)
                }
                snap.messages.removeAll { snap.mutedPeerIds.contains($0.senderIdHex) }
            }
        }
    }

    func clearLocalHistory() {
        bleQueue.async { [weak self] in
            guard let self else { return }
            self.deduplicator.clear()
            self.mutateSnapshot { snap in
                snap.messages = []
            }
        }
    }

    // MARK: - Internal BLE Helpers (bleQueue only)

    private func startHeartbeatLocked() {
        heartbeatTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(
            deadline: .now() + Self.announceIntervalSeconds,
            repeating: Self.announceIntervalSeconds
        )
        timer.setEventHandler { [weak self] in
            guard let self, self.isRunning else { return }
            let nowMs = Self.nowEpochMs()
            self.peerMap = self.peerMap.filter { nowMs - $0.value.lastSeenMs <= Self.peerStaleMs }
            self.publishPeersLocked()
            self.sendAnnounceLocked()
        }
        timer.resume()
        heartbeatTimer = timer
    }

    private func sendAnnounceLocked() {
        guard isRunning else { return }
        let packet = BitchatPacket(
            type: BitchatWireSpec.typeAnnounce,
            ttl: 2,
            timestampMs: Self.nowEpochMs(),
            senderId: localSenderId,
            payload: Data(localHandle.utf8)
        )
        _ = deduplicator.markIfNew(packet.dedupKey())
        broadcastPacketLocked(packet)
    }

    private func broadcastPacketLocked(_ packet: BitchatPacket) {
        // 1. Peripheral -> Subscribed Centrals (sized to minimum negotiated MTU across subscribers)
        if let serverChar = serverCharacteristic,
           let peripheralMgr = peripheralManager,
           peripheralMgr.state == .poweredOn,
           !subscribedCentrals.isEmpty {
            let minUpdateLen = subscribedCentrals.values
                .map { $0.maximumUpdateValueLength }
                .filter { $0 >= 38 }
                .min() ?? BitchatWireSpec.defaultMaxFrameBytes
            let notifyBudget = max(38, min(BitchatWireSpec.defaultMaxFrameBytes, minUpdateLen))
            let notifyFrames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes: notifyBudget)
            for frame in notifyFrames {
                let sent = peripheralMgr.updateValue(frame, for: serverChar, onSubscribedCentrals: nil)
                if !sent && pendingNotifyFrames.count < 48 {
                    pendingNotifyFrames.append(frame)
                }
            }
        }

        // 2. Central -> Connected Peripherals (prefer .withResponse for guaranteed Android/Windows ATT delivery)
        for (id, peripheral) in discoveredPeripherals where peripheral.state == .connected {
            guard let remoteChar = peerCharacteristics[id] else { continue }
            let writeType: CBCharacteristicWriteType = remoteChar.properties.contains(.write)
                ? .withResponse
                : .withoutResponse
            let peerLimit = peripheral.maximumWriteValueLength(for: writeType)
            let writeBudget = max(38, min(BitchatWireSpec.defaultMaxFrameBytes, peerLimit >= 38 ? peerLimit : BitchatWireSpec.defaultMaxFrameBytes))
            let writeFrames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes: writeBudget)
            for frame in writeFrames {
                peripheral.writeValue(frame, for: remoteChar, type: writeType)
            }
        }
    }

    private func publishLinkCountsLocked() {
        let outLinks = peerCharacteristics.count
        let subCount = subscribedCentrals.count
        mutateSnapshot { snap in
            snap.centralLinks = outLinks
            snap.peripheralSubscribers = subCount
            if snap.transportState == .active {
                snap.statusNote = "Active as \(self.localHandle) • 2-Way BLE (\(outLinks) out / \(subCount) sub)"
            }
        }
    }

    private func handleIncomingFrameLocked(_ data: Data, rssi: Int = -65) {
        guard let rawPacket = BitchatPacketCodec.decode(data) else { return }
        guard let packet = reassembler.ingest(rawPacket, nowMs: Self.nowEpochMs()) else { return }
        guard packet.senderIdHex != localPeerIdHex else { return }
        guard deduplicator.markIfNew(packet.dedupKey()) else { return }
        guard !currentSnapshot.mutedPeerIds.contains(packet.senderIdHex) else { return }

        let nowMs = Self.nowEpochMs()
        switch packet.type {
        case BitchatWireSpec.typeAnnounce:
            let rawHandle = String(data: packet.payload, encoding: .utf8) ?? ""
            let cleaned = BitchatWireSpec.sanitizeUserMessage(rawHandle)
            let handle = cleaned.isEmpty
                ? BitchatWireSpec.defaultEphemeralHandle(senderId: packet.senderId)
                : String(cleaned.prefix(24))
            peerMap[packet.senderIdHex] = MeshPeer(
                peerIdHex: packet.senderIdHex,
                handle: handle,
                rssi: rssi,
                lastSeenMs: nowMs
            )
            publishPeersLocked()

        case BitchatWireSpec.typeLeave:
            peerMap.removeValue(forKey: packet.senderIdHex)
            publishPeersLocked()

        case BitchatWireSpec.typeMessage:
            let text = (String(data: packet.payload, encoding: .utf8) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return }

            let senderHandle = peerMap[packet.senderIdHex]?.handle
                ?? BitchatWireSpec.defaultEphemeralHandle(senderId: packet.senderId)
            peerMap[packet.senderIdHex] = MeshPeer(
                peerIdHex: packet.senderIdHex,
                handle: senderHandle,
                rssi: rssi,
                lastSeenMs: nowMs
            )
            publishPeersLocked()
            let hops = max(1, BitchatWireSpec.defaultTtl - packet.ttl)

            if let relayedSummary = MeshQueueSummary.decodeWireMessage(
                text,
                senderHandle: senderHandle,
                hopCount: hops
            ) {
                mutateSnapshot { snap in
                    if snap.latestRelayedSummary == nil ||
                        relayedSummary.fetchedAtMs >= (snap.latestRelayedSummary?.fetchedAtMs ?? 0) {
                        snap.latestRelayedSummary = relayedSummary
                    }
                }
            } else {
                let sanitized = BitchatWireSpec.sanitizeUserMessage(text)
                if !sanitized.isEmpty {
                    appendMessageLocked(
                        MeshShiftMessage(
                            id: packet.dedupKey(),
                            senderIdHex: packet.senderIdHex,
                            senderHandle: senderHandle,
                            text: sanitized,
                            timestampMs: packet.timestampMs,
                            hopCount: hops,
                            isFromSelf: false
                        )
                    )
                }
            }

        default:
            break
        }

        if let relayed = packet.withDecrementedTtl() {
            broadcastPacketLocked(relayed)
        }
    }

    private func appendMessageLocked(_ msg: MeshShiftMessage) {
        mutateSnapshot { snap in
            snap.messages.append(msg)
            if snap.messages.count > Self.maxMessagesInRam {
                snap.messages.removeFirst(snap.messages.count - Self.maxMessagesInRam)
            }
        }
    }

    private func publishPeersLocked() {
        let sorted = peerMap.values.sorted { $0.lastSeenMs > $1.lastSeenMs }
        mutateSnapshot { snap in
            snap.peers = sorted
        }
    }

    private func mutateSnapshot(_ transform: (inout MeshUiSnapshot) -> Void) {
        transform(&currentSnapshot)
        let copy = currentSnapshot
        DispatchQueue.main.async { [weak self] in
            self?.onStateChange?(copy)
        }
    }

    private static func nowEpochMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }
}

// MARK: - CBCentralManagerDelegate

extension BleMeshManager: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard isRunning else { return }
        switch central.state {
        case .poweredOn:
            // Adopt peripherals already connected at the OS level (upstream bitchat pattern)
            let existing = central.retrieveConnectedPeripherals(withServices: [serviceUUID])
            for peripheral in existing where discoveredPeripherals[peripheral.identifier] == nil &&
                discoveredPeripherals.count < Self.maxConnectedPeripherals {
                discoveredPeripherals[peripheral.identifier] = peripheral
                peripheral.delegate = self
                central.connect(peripheral, options: nil)
            }
            central.scanForPeripherals(
                withServices: [serviceUUID],
                options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
            )
            mutateSnapshot { snap in
                snap.transportState = .active
                snap.statusNote = "Active as \(self.localHandle) • Ephemeral shift ID"
            }
        case .poweredOff:
            mutateSnapshot { snap in
                snap.transportState = .bluetoothDisabled
                snap.statusNote = "Turn on Bluetooth to connect with nearby volunteers."
            }
        case .unauthorized:
            mutateSnapshot { snap in
                snap.transportState = .permissionRequired
                #if os(macOS)
                snap.statusNote = "Allow Bluetooth in System Settings -> Privacy & Security -> Bluetooth to use Nearby Shift Chat."
                #else
                snap.statusNote = "Allow Bluetooth in iPhone Settings to use Nearby Shift Chat."
                #endif
            }
        case .unsupported:
            mutateSnapshot { snap in
                snap.transportState = .unsupported
                snap.statusNote = "Bluetooth Low Energy is unavailable on this device."
            }
        default:
            break
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard isRunning else { return }
        if discoveredPeripherals[peripheral.identifier] != nil { return }
        if discoveredPeripherals.count >= Self.maxConnectedPeripherals { return }
        let nowMs = Self.nowEpochMs()
        if let lastFail = lastConnectFailureMs[peripheral.identifier], nowMs - lastFail < 5_000 {
            return
        }
        discoveredPeripherals[peripheral.identifier] = peripheral
        peripheral.delegate = self
        central.connect(peripheral, options: nil)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard isRunning else { return }
        lastConnectFailureMs.removeValue(forKey: peripheral.identifier)
        serviceDiscoveryRetries.removeValue(forKey: peripheral.identifier)
        consecutiveWriteFailures.removeValue(forKey: peripheral.identifier)
        peripheral.delegate = self
        peripheral.discoverServices([serviceUUID])
    }

    func centralManager(
        _ central: CBCentralManager,
        didFailToConnect peripheral: CBPeripheral,
        error: Error?
    ) {
        lastConnectFailureMs[peripheral.identifier] = Self.nowEpochMs()
        discoveredPeripherals.removeValue(forKey: peripheral.identifier)
        peerCharacteristics.removeValue(forKey: peripheral.identifier)
        serviceDiscoveryRetries.removeValue(forKey: peripheral.identifier)
        consecutiveWriteFailures.removeValue(forKey: peripheral.identifier)
        publishLinkCountsLocked()
    }

    func centralManager(
        _ central: CBCentralManager,
        didDisconnectPeripheral peripheral: CBPeripheral,
        error: Error?
    ) {
        if error != nil {
            lastConnectFailureMs[peripheral.identifier] = Self.nowEpochMs()
        }
        discoveredPeripherals.removeValue(forKey: peripheral.identifier)
        peerCharacteristics.removeValue(forKey: peripheral.identifier)
        serviceDiscoveryRetries.removeValue(forKey: peripheral.identifier)
        consecutiveWriteFailures.removeValue(forKey: peripheral.identifier)
        publishLinkCountsLocked()
    }
}

// MARK: - CBPeripheralDelegate

extension BleMeshManager: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard isRunning else { return }
        if error != nil {
            let attempt = serviceDiscoveryRetries[peripheral.identifier, default: 0] + 1
            if attempt <= 2 {
                serviceDiscoveryRetries[peripheral.identifier] = attempt
                let retryDelay = 0.5 * Double(attempt)
                bleQueue.asyncAfter(deadline: .now() + retryDelay) { [weak self] in
                    guard let self, self.isRunning, peripheral.state == .connected else { return }
                    peripheral.discoverServices([self.serviceUUID])
                }
            } else {
                serviceDiscoveryRetries.removeValue(forKey: peripheral.identifier)
                centralManager?.cancelPeripheralConnection(peripheral)
            }
            return
        }
        serviceDiscoveryRetries.removeValue(forKey: peripheral.identifier)
        guard let services = peripheral.services else { return }
        for service in services where service.uuid == serviceUUID {
            peripheral.discoverCharacteristics([characteristicUUID], for: service)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard isRunning else { return }
        if invalidatedServices.contains(where: { $0.uuid == serviceUUID }) {
            peerCharacteristics.removeValue(forKey: peripheral.identifier)
            peripheral.discoverServices([serviceUUID])
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didDiscoverCharacteristicsFor service: CBService,
        error: Error?
    ) {
        guard error == nil, let chars = service.characteristics else { return }
        for char in chars where char.uuid == characteristicUUID {
            peerCharacteristics[peripheral.identifier] = char
            peripheral.setNotifyValue(true, for: char)
            publishLinkCountsLocked()
            sendAnnounceLocked()
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateNotificationStateFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard error == nil, characteristic.uuid == characteristicUUID, characteristic.isNotifying else {
            return
        }
        sendAnnounceLocked()
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didWriteValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard characteristic.uuid == characteristicUUID else { return }
        if error != nil {
            let fails = consecutiveWriteFailures[peripheral.identifier, default: 0] + 1
            consecutiveWriteFailures[peripheral.identifier] = fails
            if fails >= 3 {
                // Sustained peer link failure; disconnect so scanner cleanly reconnects
                centralManager?.cancelPeripheralConnection(peripheral)
            }
        } else {
            consecutiveWriteFailures[peripheral.identifier] = 0
        }
    }

    func peripheral(
        _ peripheral: CBPeripheral,
        didUpdateValueFor characteristic: CBCharacteristic,
        error: Error?
    ) {
        guard error == nil, characteristic.uuid == characteristicUUID, let data = characteristic.value else {
            return
        }
        handleIncomingFrameLocked(data)
    }
}

// MARK: - CBPeripheralManagerDelegate

extension BleMeshManager: CBPeripheralManagerDelegate {
    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard isRunning, peripheral.state == .poweredOn else { return }
        let char = CBMutableCharacteristic(
            type: characteristicUUID,
            properties: [.read, .write, .writeWithoutResponse, .notify],
            value: nil,
            permissions: [.readable, .writeable]
        )
        let service = CBMutableService(type: serviceUUID, primary: true)
        service.characteristics = [char]
        serverCharacteristic = char
        peripheral.removeAllServices()
        peripheral.add(service)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard isRunning, error == nil else { return }
        // Advertise service UUID only (never device name) for volunteer privacy
        peripheral.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [serviceUUID]
        ])
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didSubscribeTo characteristic: CBCharacteristic
    ) {
        subscribedCentrals[central.identifier] = central
        publishLinkCountsLocked()
        sendAnnounceLocked()
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        central: CBCentral,
        didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        subscribedCentrals.removeValue(forKey: central.identifier)
        publishLinkCountsLocked()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        // Respond immediately before frame decoding (upstream bitchat BLELinkLayer+PeripheralRole pattern)
        if let first = requests.first {
            peripheral.respond(to: first, withResult: .success)
        }
        guard isRunning, !requests.isEmpty else { return }

        // Group by central and reassemble multi-request ATT Long Write chunks sorted by byte offset
        let matching = requests.filter { $0.characteristic.uuid == characteristicUUID }
        let grouped = Dictionary(grouping: matching, by: { $0.central.identifier })
        for (_, group) in grouped {
            let sorted = group.sorted { $0.offset < $1.offset }
            if sorted.count == 1, let data = sorted[0].value, !data.isEmpty {
                handleIncomingFrameLocked(data)
            } else {
                var assembled = Data()
                for req in sorted {
                    guard let chunk = req.value, !chunk.isEmpty else { continue }
                    let end = req.offset + chunk.count
                    guard req.offset >= 0, end <= 8192 else { continue }
                    if req.offset == assembled.count {
                        assembled.append(chunk)
                    } else if req.offset < assembled.count {
                        if end > assembled.count {
                            assembled.append(contentsOf: [UInt8](repeating: 0, count: end - assembled.count))
                        }
                        assembled.replaceSubrange(req.offset..<end, with: chunk)
                    }
                }
                if !assembled.isEmpty {
                    handleIncomingFrameLocked(assembled)
                }
            }
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        guard let char = serverCharacteristic else { return }
        while !pendingNotifyFrames.isEmpty {
            let next = pendingNotifyFrames[0]
            let ok = peripheral.updateValue(next, for: char, onSubscribedCentrals: nil)
            if ok {
                pendingNotifyFrames.removeFirst()
            } else {
                break
            }
        }
    }
}
