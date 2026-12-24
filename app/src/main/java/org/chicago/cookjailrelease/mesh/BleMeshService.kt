package org.chicago.cookjailrelease.mesh

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.chicago.cookjailrelease.model.QueueSnapshot
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class MeshUiSnapshot(
    val transportState: MeshTransportState = MeshTransportState.OFF,
    val localHandle: String = "",
    val localPeerIdHex: String = "",
    val peers: List<MeshPeer> = emptyList(),
    val messages: List<MeshShiftMessage> = emptyList(),
    val latestRelayedSummary: MeshQueueSummary? = null,
    val mutedPeerIds: Set<String> = emptySet(),
    val statusNote: String? = null
)

/**
 * Opt-in dual-role BLE GATT Central + Peripheral transport compatible with the Bitchat v2
 * BLE service UUID. Uses ephemeral per-shift random peer IDs and never transmits watchlists.
 */
class BleMeshService(private val context: Context) {

    companion object {
        private const val PEER_STALE_MS = 90_000L
        private const val MAX_MESSAGES_IN_RAM = 80
        private const val ANNOUNCE_INTERVAL_MS = 25_000L
        private const val RELAY_MIN_SPACING_MS = 180_000L // Rate-limit board snapshots to 1 / 3 min

        fun requiredPermissions(): Array<String> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT
                )
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localSenderId: ByteArray = BitchatWireSpec.generateEphemeralSenderId()
    private val localPeerIdHex: String = BitchatWireSpec.toHex(localSenderId)
    private val localHandle: String = BitchatWireSpec.defaultEphemeralHandle(localSenderId)

    private val deduplicator = MeshPacketDeduplicator(maxEntries = 512)
    private val reassembler = MeshFragmentReassembler(maxConcurrentTransfers = 32)
    private val peerMap = ConcurrentHashMap<String, MeshPeer>()
    private val subscribedCentrals = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectedGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val peerCharacteristics = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val servicesRequested = ConcurrentHashMap.newKeySet<String>()
    private val connectingSinceMs = ConcurrentHashMap<String, Long>()
    private val preparedWriteBuffers = ConcurrentHashMap<String, ByteArrayOutputStream>()
    private val serverPeerMtus = ConcurrentHashMap<String, Int>()
    @Volatile private var advertiseStatusLabel: String = "adv=..."
    @Volatile private var scanAdsSeen: Int = 0
    @Volatile private var lastBleDiag: String = ""

    private var gattServer: BluetoothGattServer? = null
    private var serverCharacteristic: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var heartbeatJob: Job? = null
    private var lastSnapshotBroadcastMs: Long = 0L

    private val _state = MutableStateFlow(
        MeshUiSnapshot(
            transportState = MeshTransportState.OFF,
            localHandle = localHandle,
            localPeerIdHex = localPeerIdHex
        )
    )
    val state: StateFlow<MeshUiSnapshot> = _state.asStateFlow()

    fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun startMesh() {
        if (_state.value.transportState == MeshTransportState.ACTIVE) return

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (btManager == null || adapter == null ||
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        ) {
            _state.update {
                it.copy(
                    transportState = MeshTransportState.UNSUPPORTED,
                    statusNote = "Bluetooth Low Energy is unavailable on this device."
                )
            }
            return
        }

        if (!hasRequiredPermissions()) {
            _state.update {
                it.copy(
                    transportState = MeshTransportState.PERMISSION_REQUIRED,
                    statusNote = "Grant Bluetooth permission to enable optional Local Shift Mesh."
                )
            }
            return
        }

        if (!adapter.isEnabled) {
            _state.update {
                it.copy(
                    transportState = MeshTransportState.BLUETOOTH_DISABLED,
                    statusNote = "Turn on Bluetooth to connect with nearby volunteers."
                )
            }
            return
        }

        try {
            advertiseStatusLabel = "adv=starting"
            scanAdsSeen = 0
            lastBleDiag = ""
            setupGattServer(btManager)
            startAdvertising(adapter)
            startScanning(adapter)
            startHeartbeatLoop()
            _state.update {
                it.copy(
                    transportState = MeshTransportState.ACTIVE
                )
            }
            refreshStatusNote()
            sendAnnounce()
        } catch (se: SecurityException) {
            _state.update {
                it.copy(
                    transportState = MeshTransportState.PERMISSION_REQUIRED,
                    statusNote = "Bluetooth permission required (${se.localizedMessage ?: "denied"})."
                )
            }
        } catch (e: Exception) {
            stopMesh()
            _state.update {
                it.copy(
                    transportState = MeshTransportState.OFF,
                    statusNote = "Could not start BLE mesh: ${e.localizedMessage ?: e.javaClass.simpleName}"
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stopMesh() {
        heartbeatJob?.cancel()
        heartbeatJob = null

        if (hasRequiredPermissions()) {
            runCatching { scanner?.stopScan(scanCallback) }
            runCatching { advertiser?.stopAdvertising(advertiseCallback) }
            connectedGatts.values.forEach { gatt ->
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            runCatching { gattServer?.close() }
        }
        scanner = null
        advertiser = null
        gattServer = null
        serverCharacteristic = null
        connectedGatts.clear()
        peerCharacteristics.clear()
        servicesRequested.clear()
        connectingSinceMs.clear()
        preparedWriteBuffers.clear()
        serverPeerMtus.clear()
        subscribedCentrals.clear()
        peerMap.clear()
        reassembler.clear()
        advertiseStatusLabel = "adv=off"
        scanAdsSeen = 0
        lastBleDiag = ""

        _state.update {
            it.copy(
                transportState = MeshTransportState.OFF,
                peers = emptyList(),
                statusNote = null
            )
        }
    }

    fun sendShiftMessage(rawText: String): Boolean {
        if (_state.value.transportState != MeshTransportState.ACTIVE) return false
        val clean = BitchatWireSpec.sanitizeUserMessage(rawText)
        if (clean.isEmpty()) return false

        val nowMs = System.currentTimeMillis()
        val packet = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = BitchatWireSpec.DEFAULT_TTL,
            timestampMs = nowMs,
            senderId = localSenderId,
            payload = clean.toByteArray(StandardCharsets.UTF_8)
        )
        deduplicator.markIfNew(packet.dedupKey(), nowMs)
        appendLocalMessage(
            MeshShiftMessage(
                id = packet.dedupKey(),
                senderIdHex = localPeerIdHex,
                senderHandle = localHandle,
                text = clean,
                timestampMs = nowMs,
                hopCount = 0,
                isFromSelf = true
            )
        )
        scope.launch { broadcastPacket(packet) }
        return true
    }

    fun broadcastPublicBoardSnapshot(snapshot: QueueSnapshot, force: Boolean = false) {
        if (_state.value.transportState != MeshTransportState.ACTIVE) return
        if (snapshot.isFromOfflineCache) return
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastSnapshotBroadcastMs < RELAY_MIN_SPACING_MS) return
        lastSnapshotBroadcastMs = nowMs

        val summary = MeshQueueSummary.fromPublicSnapshot(snapshot)
        val wire = summary.toWireMessage()
        val packet = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = BitchatWireSpec.DEFAULT_TTL,
            timestampMs = nowMs,
            senderId = localSenderId,
            payload = wire.toByteArray(StandardCharsets.UTF_8)
        )
        deduplicator.markIfNew(packet.dedupKey(), nowMs)
        scope.launch { broadcastPacket(packet) }
    }

    fun toggleMutePeer(peerIdHex: String) {
        _state.update { cur ->
            val updatedMuted = if (peerIdHex in cur.mutedPeerIds) {
                cur.mutedPeerIds - peerIdHex
            } else {
                cur.mutedPeerIds + peerIdHex
            }
            cur.copy(
                mutedPeerIds = updatedMuted,
                messages = cur.messages.filterNot { it.senderIdHex in updatedMuted }
            )
        }
    }

    fun clearLocalHistory() {
        deduplicator.clear()
        _state.update { it.copy(messages = emptyList()) }
    }

    private fun sendAnnounce() {
        val packet = BitchatPacket(
            type = BitchatWireSpec.TYPE_ANNOUNCE,
            ttl = 2,
            timestampMs = System.currentTimeMillis(),
            senderId = localSenderId,
            payload = localHandle.toByteArray(StandardCharsets.UTF_8)
        )
        deduplicator.markIfNew(packet.dedupKey())
        scope.launch { broadcastPacket(packet) }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (true) {
                delay(ANNOUNCE_INTERVAL_MS)
                val now = System.currentTimeMillis()
                peerMap.entries.removeIf { now - it.value.lastSeenMs > PEER_STALE_MS }
                publishPeerList()
                sendAnnounce()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupGattServer(btManager: BluetoothManager) {
        val server = btManager.openGattServer(context, gattServerCallback) ?: return
        val characteristic = BluetoothGattCharacteristic(
            BitchatWireSpec.CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or
                BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or
                BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val cccd = BluetoothGattDescriptor(
            BitchatWireSpec.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        characteristic.addDescriptor(cccd)

        val service = BluetoothGattService(
            BitchatWireSpec.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        service.addCharacteristic(characteristic)
        server.addService(service)
        gattServer = server
        serverCharacteristic = characteristic
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(adapter: BluetoothAdapter) {
        val adv = adapter.bluetoothLeAdvertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BitchatWireSpec.SERVICE_UUID))
            .build()
        adv.startAdvertising(settings, data, advertiseCallback)
        advertiser = adv
    }

    @SuppressLint("MissingPermission")
    private fun startScanning(adapter: BluetoothAdapter) {
        val sc = adapter.bluetoothLeScanner ?: return
        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settingsBuilder
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }
        // Match Bitchat 128-bit UUID in software inside onScanResult so Windows GattServiceProvider
        // advertisements (which often place 128-bit UUIDs in Scan Response) are never missed by
        // hardware ScanFilter quirks.
        sc.startScan(emptyList<ScanFilter>(), settingsBuilder.build(), scanCallback)
        scanner = sc
    }

    private fun refreshStatusNote() {
        val outLinks = peerCharacteristics.size
        val subLinks = subscribedCentrals.size
        val diagSuffix = if (lastBleDiag.isNotBlank()) " • $lastBleDiag" else ""
        val note = "Active as $localHandle • 2-Way BLE ($outLinks out / $subLinks sub • $advertiseStatusLabel • $scanAdsSeen ads$diagSuffix)"
        _state.update { cur ->
            if (cur.transportState == MeshTransportState.ACTIVE) cur.copy(statusNote = note) else cur
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerDiscoverServicesOnce(addr: String, gatt: BluetoothGatt) {
        if (!servicesRequested.add(addr)) return
        val started = runCatching { gatt.discoverServices() }.getOrDefault(false)
        if (!started) {
            servicesRequested.remove(addr)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun broadcastPacket(packet: BitchatPacket) {
        if (!hasRequiredPermissions()) return
        val frames = BitchatPacketCodec.splitIntoFrames(packet)
        val server = gattServer
        val serverChar = serverCharacteristic

        for (frame in frames) {
            if (server != null && serverChar != null) {
                for (device in subscribedCentrals.values) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            server.notifyCharacteristicChanged(device, serverChar, false, frame)
                        } else {
                            @Suppress("DEPRECATION")
                            serverChar.value = frame
                            @Suppress("DEPRECATION")
                            server.notifyCharacteristicChanged(device, serverChar, false)
                        }
                    }
                }
            }
            for ((addr, gatt) in connectedGatts) {
                val remoteChar = peerCharacteristics[addr] ?: continue
                val primaryWriteType = if (frames.size == 1) {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                }
                val fallbackWriteType = if (primaryWriteType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val rc = gatt.writeCharacteristic(remoteChar, frame, primaryWriteType)
                        if (rc != BluetoothStatusCodes.SUCCESS) {
                            gatt.writeCharacteristic(remoteChar, frame, fallbackWriteType)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        remoteChar.writeType = primaryWriteType
                        @Suppress("DEPRECATION")
                        remoteChar.value = frame
                        @Suppress("DEPRECATION")
                        if (!gatt.writeCharacteristic(remoteChar)) {
                            @Suppress("DEPRECATION")
                            remoteChar.writeType = fallbackWriteType
                            @Suppress("DEPRECATION")
                            gatt.writeCharacteristic(remoteChar)
                        }
                    }
                }
            }
            if (frames.size > 1) delay(45L)
        }
    }

    private fun handleIncomingFrame(bytes: ByteArray, rssi: Int = -65) {
        val rawPacket = BitchatPacketCodec.decode(bytes) ?: return
        val packet = reassembler.ingest(rawPacket) ?: return
        if (packet.senderIdHex == localPeerIdHex) return

        val nowMs = System.currentTimeMillis()
        if (!deduplicator.markIfNew(packet.dedupKey(), nowMs)) return
        if (packet.senderIdHex in _state.value.mutedPeerIds) return

        when (packet.type) {
            BitchatWireSpec.TYPE_ANNOUNCE -> {
                val handle = BitchatWireSpec.sanitizeUserMessage(
                    String(packet.payload, StandardCharsets.UTF_8)
                ).ifBlank { BitchatWireSpec.defaultEphemeralHandle(packet.senderId) }.take(24)
                peerMap[packet.senderIdHex] = MeshPeer(
                    peerIdHex = packet.senderIdHex,
                    handle = handle,
                    rssi = rssi,
                    lastSeenMs = nowMs
                )
                publishPeerList()
            }
            BitchatWireSpec.TYPE_LEAVE -> {
                peerMap.remove(packet.senderIdHex)
                publishPeerList()
            }
            BitchatWireSpec.TYPE_MESSAGE -> {
                val text = String(packet.payload, StandardCharsets.UTF_8).trim()
                if (text.isEmpty()) return
                val senderHandle = peerMap[packet.senderIdHex]?.handle
                    ?: BitchatWireSpec.defaultEphemeralHandle(packet.senderId)
                val hops = (BitchatWireSpec.DEFAULT_TTL - packet.ttl).coerceAtLeast(1)

                val relayedSummary = MeshQueueSummary.decodeWireMessage(
                    wireText = text,
                    senderHandle = senderHandle,
                    hopCount = hops
                )
                if (relayedSummary != null) {
                    _state.update { cur ->
                        val newer = cur.latestRelayedSummary == null ||
                            relayedSummary.fetchedAtMs >= cur.latestRelayedSummary.fetchedAtMs
                        if (newer) cur.copy(latestRelayedSummary = relayedSummary) else cur
                    }
                } else {
                    val sanitized = BitchatWireSpec.sanitizeUserMessage(text)
                    if (sanitized.isNotEmpty()) {
                        appendLocalMessage(
                            MeshShiftMessage(
                                id = packet.dedupKey(),
                                senderIdHex = packet.senderIdHex,
                                senderHandle = senderHandle,
                                text = sanitized,
                                timestampMs = packet.timestampMs,
                                hopCount = hops,
                                isFromSelf = false
                            )
                        )
                    }
                }
            }
        }

        // Controlled multi-hop flood relay
        packet.withDecrementedTtl()?.let { relayed ->
            scope.launch { broadcastPacket(relayed) }
        }
    }

    private fun appendLocalMessage(msg: MeshShiftMessage) {
        _state.update { cur ->
            val updated = (cur.messages + msg).takeLast(MAX_MESSAGES_IN_RAM)
            cur.copy(messages = updated)
        }
    }

    private fun publishPeerList() {
        val sorted = peerMap.values.sortedByDescending { it.lastSeenMs }
        _state.update { it.copy(peers = sorted) }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertiseStatusLabel = "adv=OK"
            refreshStatusNote()
        }

        override fun onStartFailure(errorCode: Int) {
            advertiseStatusLabel = "adv=ERR($errorCode)"
            refreshStatusNote()
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!hasRequiredPermissions()) return
            val record = result.scanRecord ?: return
            val matchedPrimary = record.serviceUuids?.any { it.uuid == BitchatWireSpec.SERVICE_UUID } == true
            val matchedSolicited = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                record.serviceSolicitationUuids.any { it.uuid == BitchatWireSpec.SERVICE_UUID }
            } else {
                false
            }
            if (!matchedPrimary && !matchedSolicited) return
            val device = result.device ?: return
            val addr = device.address ?: return
            scanAdsSeen += 1
            val now = System.currentTimeMillis()
            val existingSince = connectingSinceMs[addr]
            if (connectedGatts.containsKey(addr)) {
                // Evict stale half-open GATT connections that never finished service discovery
                if (!peerCharacteristics.containsKey(addr) && existingSince != null && now - existingSince > 8_000L) {
                    val stale = connectedGatts.remove(addr)
                    servicesRequested.remove(addr)
                    connectingSinceMs.remove(addr)
                    runCatching { stale?.disconnect() }
                    runCatching { stale?.close() }
                } else {
                    if (scanAdsSeen <= 3 || scanAdsSeen % 10 == 0) refreshStatusNote()
                    return
                }
            }
            if (connectedGatts.size >= 6) return
            connectingSinceMs[addr] = now
            refreshStatusNote()
            runCatching {
                val gatt = device.connectGatt(context, false, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt != null) {
                    connectedGatts[addr] = gatt
                } else {
                    connectingSinceMs.remove(addr)
                }
            }.onFailure {
                connectingSinceMs.remove(addr)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            lastBleDiag = "scanErr=$errorCode"
            refreshStatusNote()
        }
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val addr = gatt.device?.address ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                lastBleDiag = "connected"
                refreshStatusNote()
                // Serialize GATT ops: request MTU first, then discover services exactly once
                val mtuStarted = runCatching { gatt.requestMtu(247) }.getOrDefault(false)
                if (!mtuStarted) {
                    triggerDiscoverServicesOnce(addr, gatt)
                } else {
                    scope.launch {
                        delay(1200L)
                        if (connectedGatts.containsKey(addr) && !peerCharacteristics.containsKey(addr)) {
                            triggerDiscoverServicesOnce(addr, gatt)
                        }
                    }
                }
            } else {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    lastBleDiag = "gattStatus=$status"
                }
                connectedGatts.remove(addr)
                peerCharacteristics.remove(addr)
                servicesRequested.remove(addr)
                connectingSinceMs.remove(addr)
                runCatching { gatt.close() }
                refreshStatusNote()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val addr = gatt.device?.address ?: return
            lastBleDiag = "mtu=$mtu"
            refreshStatusNote()
            triggerDiscoverServicesOnce(addr, gatt)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val addr = gatt.device?.address ?: return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastBleDiag = "discErr=$status"
                refreshStatusNote()
                return
            }
            val service = gatt.getService(BitchatWireSpec.SERVICE_UUID)
            val char = service?.getCharacteristic(BitchatWireSpec.CHARACTERISTIC_UUID)
            if (char == null) {
                lastBleDiag = "svcMissing"
                refreshStatusNote()
                return
            }
            peerCharacteristics[addr] = char
            lastBleDiag = "ready"
            refreshStatusNote()
            runCatching { gatt.setCharacteristicNotification(char, true) }
            val cccd = char.getDescriptor(BitchatWireSpec.CCCD_UUID)
            if (cccd != null) {
                val wrote = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                            BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                }.getOrDefault(false)
                if (!wrote) {
                    sendAnnounce()
                } else {
                    // Fallback announce in case remote GATT server doesn't emit onDescriptorWrite promptly
                    scope.launch {
                        delay(900L)
                        if (peerCharacteristics.containsKey(addr)) sendAnnounce()
                    }
                }
            } else {
                sendAnnounce()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == BitchatWireSpec.CCCD_UUID) {
                lastBleDiag = if (status == BluetoothGatt.GATT_SUCCESS) "notifyOK" else "cccdErr=$status"
                refreshStatusNote()
                sendAnnounce()
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID) {
                handleIncomingFrame(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID) {
                @Suppress("DEPRECATION")
                characteristic.value?.let { handleIncomingFrame(it) }
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address ?: return
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                subscribedCentrals.remove(addr)
                preparedWriteBuffers.remove(addr)
                serverPeerMtus.remove(addr)
                refreshStatusNote()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val addr = device.address ?: return
            serverPeerMtus[addr] = mtu
            lastBleDiag = "srvMtu=$mtu"
            refreshStatusNote()
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            runCatching {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val addr = device.address
            var subscribedNow = false
            if (addr != null && descriptor.uuid == BitchatWireSpec.CCCD_UUID) {
                val enable = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true ||
                    value?.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == true
                if (enable) {
                    subscribedCentrals[addr] = device
                    subscribedNow = true
                } else {
                    subscribedCentrals.remove(addr)
                }
            }
            if (responseNeeded) {
                runCatching {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
            refreshStatusNote()
            if (subscribedNow) {
                scope.launch {
                    delay(150L)
                    sendAnnounce()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val addr = device.address
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID && value != null) {
                if (preparedWrite && addr != null) {
                    val buf = preparedWriteBuffers.computeIfAbsent(addr) { ByteArrayOutputStream() }
                    synchronized(buf) {
                        if (offset == 0) buf.reset()
                        if (buf.size() + value.size <= 8192) {
                            buf.write(value)
                        }
                    }
                    if (responseNeeded) {
                        runCatching {
                            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                        }
                    }
                    return
                } else {
                    handleIncomingFrame(value)
                }
            }
            if (responseNeeded) {
                runCatching {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val addr = device.address
            val buf = if (addr != null) preparedWriteBuffers.remove(addr) else null
            if (execute && buf != null) {
                val assembled = synchronized(buf) { buf.toByteArray() }
                if (assembled.isNotEmpty()) {
                    handleIncomingFrame(assembled)
                }
            }
            runCatching {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
        }
    }
}
