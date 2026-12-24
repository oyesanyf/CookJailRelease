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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.chicago.cookjailrelease.model.QueueSnapshot
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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
 * Opt-in dual-role BLE GATT Central + Peripheral transport compatible with the public-domain
 * Bitchat v2 BLE service UUID. Architecture mirrors permissionlesstech/bitchat-android:
 * - Duty-cycled filtered BLE scanning (8s ON / 2s OFF, >=6.5s start spacing to never trip Android's 5/30s scan ban)
 * - Serialized 1-at-a-time outgoing connectGatt with exponential backoff (prevents gattStatus=133)
 * - Strict BluetoothGatt identity guards + 500ms delayed async close() (prevents handle leaks & stale clobbers)
 * - 200ms settle delay before requestMtu(517) + single-shot service discovery + CCCD retry + setup watchdog
 * - Per-link serialized GATT write/notify queue with status-aware retries sized to negotiated ATT MTU
 * - Ephemeral per-shift random peer IDs; never transmits private watchlists or user notes.
 */
class BleMeshService(private val context: Context) {

    companion object {
        private const val PEER_STALE_MS = 90_000L
        private const val MAX_MESSAGES_IN_RAM = 80
        private const val ANNOUNCE_INTERVAL_MS = 25_000L
        private const val RELAY_MIN_SPACING_MS = 180_000L // Rate-limit board snapshots to 1 / 3 min

        // Upstream bitchat-android timing constants (PowerManager / BluetoothGattClientManager / ServerManager)
        private const val SCAN_ON_MS = 8_000L
        private const val SCAN_OFF_MS = 2_000L
        // >= 6.5s between startScan() calls guarantees <= 4 starts/30s (never triggers Android's 5-in-30s scan ban)
        private const val SCAN_RATE_LIMIT_MS = 6_500L
        private const val SCAN_RETRY_BASE_MS = 3_000L
        private const val SCAN_RETRY_MAX_MS = 30_000L
        private const val MTU_SETTLE_DELAY_MS = 200L
        private const val GATT_CLOSE_DELAY_MS = 500L
        private const val ADVERTISE_SETTLE_MS = 300L
        private const val SERVICE_ADD_TIMEOUT_MS = 1_500L
        private const val LINK_SETUP_TIMEOUT_MS = 15_000L
        private const val SUBSCRIBE_ATTEMPTS = 10
        private const val SUBSCRIBE_RETRY_MS = 50L
        private const val SEND_WATCHDOG_TIMEOUT_MS = 2_500L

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

    private data class PendingBleFrame(
        val address: String,
        val isServerNotify: Boolean,
        val frame: ByteArray,
        val seqId: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localSenderId: ByteArray = BitchatWireSpec.generateEphemeralSenderId()
    private val localPeerIdHex: String = BitchatWireSpec.toHex(localSenderId)
    private val localHandle: String = BitchatWireSpec.defaultEphemeralHandle(localSenderId)

    private val deduplicator = MeshPacketDeduplicator(maxEntries = 512)
    private val reassembler = MeshFragmentReassembler(maxConcurrentTransfers = 32)
    private val linkCoordinator = MeshLinkCoordinator()
    private val preparedWrites = PreparedWriteAssembler(maxBytes = 8192)
    private val sendQueue = SerializedGattSendQueue<PendingBleFrame>(maxPendingPerLink = 64)
    private val sendSeq = AtomicLong(0L)

    private val peerMap = ConcurrentHashMap<String, MeshPeer>()
    private val connectedServerDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val subscribedCentrals = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectedGatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val peerCharacteristics = ConcurrentHashMap<String, BluetoothGattCharacteristic>()
    private val servicesRequested = ConcurrentHashMap.newKeySet<String>()
    private val mtuConfigured = ConcurrentHashMap.newKeySet<String>()
    private val inFlightSendSeq = ConcurrentHashMap<String, Long>()

    private val scanLock = Any()
    @Volatile private var isRunning = false
    @Volatile private var isCurrentlyScanning = false
    @Volatile private var lastScanStartMs = 0L
    @Volatile private var scanFailBackoffUntilMs = 0L
    @Volatile private var scanRetryCount = 0
    @Volatile private var advertiseStatusLabel: String = "adv=..."
    @Volatile private var scanAdsSeen: Int = 0
    @Volatile private var rxFramesCount: Int = 0
    @Volatile private var lastBleDiag: String = ""

    private var gattServer: BluetoothGattServer? = null
    private var serverCharacteristic: BluetoothGattCharacteristic? = null
    private var serviceAddedDeferred: CompletableDeferred<Boolean>? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeAdvertiseCallback: AdvertiseCallback? = null
    private var scanner: BluetoothLeScanner? = null
    private var runJobs: MutableList<Job> = mutableListOf()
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
            isRunning = true
            advertiseStatusLabel = "adv=starting"
            scanAdsSeen = 0
            rxFramesCount = 0
            lastBleDiag = ""
            scanFailBackoffUntilMs = 0L
            scanRetryCount = 0
            linkCoordinator.clear()
            preparedWrites.clear()
            sendQueue.clear()
            inFlightSendSeq.clear()

            val addedSignal = CompletableDeferred<Boolean>()
            serviceAddedDeferred = addedSignal
            setupGattServer(btManager)

            _state.update { it.copy(transportState = MeshTransportState.ACTIVE) }
            refreshStatusNote()

            // Wait for onServiceAdded + settle delay BEFORE advertising (bitchat-android ServerManager pattern)
            val advJob = scope.launch {
                withTimeoutOrNull(SERVICE_ADD_TIMEOUT_MS) { addedSignal.await() }
                delay(ADVERTISE_SETTLE_MS)
                if (isRunning && isActive) {
                    startAdvertisingWithRetry(adapter, includeScanResponse = true, attempt = 0)
                }
            }
            val scanJob = scope.launch {
                delay(200L)
                runDutyCycledScanner(adapter)
            }
            val hbJob = scope.launch {
                runHeartbeatLoop()
            }
            synchronized(runJobs) {
                runJobs.forEach { it.cancel() }
                runJobs.clear()
                runJobs.add(advJob)
                runJobs.add(scanJob)
                runJobs.add(hbJob)
            }
        } catch (se: SecurityException) {
            isRunning = false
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
        isRunning = false
        synchronized(runJobs) {
            runJobs.forEach { it.cancel() }
            runJobs.clear()
        }

        if (hasRequiredPermissions()) {
            stopScanningLocked(force = true)
            activeAdvertiseCallback?.let { cb ->
                runCatching { advertiser?.stopAdvertising(cb) }
            }
            val server = gattServer
            if (server != null) {
                connectedServerDevices.values.forEach { dev ->
                    runCatching { server.cancelConnection(dev) }
                }
                runCatching { server.close() }
            }
            val gattsToClose = connectedGatts.values.toList()
            gattsToClose.forEach { gatt ->
                runCatching { gatt.disconnect() }
            }
            scope.launch {
                delay(GATT_CLOSE_DELAY_MS)
                gattsToClose.forEach { gatt -> runCatching { gatt.close() } }
            }
        }

        activeAdvertiseCallback = null
        scanner = null
        advertiser = null
        gattServer = null
        serverCharacteristic = null
        serviceAddedDeferred = null
        connectedGatts.clear()
        peerCharacteristics.clear()
        servicesRequested.clear()
        mtuConfigured.clear()
        connectedServerDevices.clear()
        subscribedCentrals.clear()
        inFlightSendSeq.clear()
        peerMap.clear()
        reassembler.clear()
        preparedWrites.clear()
        sendQueue.clear()
        linkCoordinator.clear()
        advertiseStatusLabel = "adv=off"
        scanAdsSeen = 0
        rxFramesCount = 0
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
        if (!isRunning) return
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

    private suspend fun runHeartbeatLoop() {
        while (isRunning) {
            delay(ANNOUNCE_INTERVAL_MS)
            if (!isRunning) break
            val now = System.currentTimeMillis()
            peerMap.entries.removeIf { now - it.value.lastSeenMs > PEER_STALE_MS }
            publishPeerList()
            if (linkCoordinator.readyClientCount() > 0 || linkCoordinator.subscribedServerCount() > 0) {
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
        gattServer = server
        serverCharacteristic = characteristic
        server.addService(service)
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertisingWithRetry(
        adapter: BluetoothAdapter,
        includeScanResponse: Boolean,
        attempt: Int
    ) {
        if (!isRunning || !hasRequiredPermissions()) return
        val adv = adapter.bluetoothLeAdvertiser
        if (adv == null || !adapter.isMultipleAdvertisementSupported) {
            advertiseStatusLabel = "adv=unsupported"
            refreshStatusNote()
            return
        }
        activeAdvertiseCallback?.let { prev ->
            runCatching { adv.stopAdvertising(prev) }
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BitchatWireSpec.SERVICE_UUID))
            .build()

        val scanResponse = if (includeScanResponse) {
            AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceData(ParcelUuid(BitchatWireSpec.SERVICE_UUID), localSenderId)
                .build()
        } else {
            null
        }

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                advertiseStatusLabel = "adv=OK"
                refreshStatusNote()
            }

            override fun onStartFailure(errorCode: Int) {
                advertiseStatusLabel = "adv=ERR($errorCode)"
                refreshStatusNote()
                if (!isRunning) return
                // Fallback without scanResponse if device BLE stack rejects 128-bit ServiceData size
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includeScanResponse) {
                    scope.launch {
                        delay(300L)
                        startAdvertisingWithRetry(adapter, includeScanResponse = false, attempt = attempt)
                    }
                    return
                }
                if (errorCode != ADVERTISE_FAILED_FEATURE_UNSUPPORTED && attempt < 5) {
                    val backoffMs = ((attempt + 1) * 3_000L).coerceAtMost(30_000L)
                    scope.launch {
                        delay(backoffMs)
                        startAdvertisingWithRetry(adapter, includeScanResponse, attempt + 1)
                    }
                }
            }
        }
        activeAdvertiseCallback = cb
        advertiser = adv
        runCatching {
            if (scanResponse != null) {
                adv.startAdvertising(settings, data, scanResponse, cb)
            } else {
                adv.startAdvertising(settings, data, cb)
            }
        }.onFailure {
            advertiseStatusLabel = "adv=EXC"
            refreshStatusNote()
        }
    }

    /**
     * Duty-cycled BLE scanner matching permissionlesstech/bitchat-android PowerManager BALANCED mode:
     * 8s ON / 2s OFF with hardware ScanFilter on SERVICE_UUID. Respects >=6.5s start spacing so
     * Android's 5-starts-per-30s scan throttle is never triggered, and waits only the exact
     * remaining backoff window rather than sleeping through an entire silent cycle.
     */
    @SuppressLint("MissingPermission")
    private suspend fun runDutyCycledScanner(adapter: BluetoothAdapter) {
        while (isRunning) {
            val now = System.currentTimeMillis()
            val failWait = scanFailBackoffUntilMs - now
            if (failWait > 0L) {
                delay(failWait.coerceAtMost(1_000L))
                continue
            }

            val rateLimitWait = startScanningLocked(adapter)
            if (rateLimitWait > 0L) {
                delay(rateLimitWait.coerceAtMost(1_000L))
                continue
            }
            if (!isCurrentlyScanning) {
                delay(1_000L)
                continue
            }

            var elapsed = 0L
            while (isRunning && isCurrentlyScanning && elapsed < SCAN_ON_MS) {
                delay(400L)
                elapsed += 400L
            }

            stopScanningLocked(force = false)
            if (!isRunning) break
            // Quiet 2-second radio window lets inbound Peripheral connections & GATT traffic complete cleanly
            delay(SCAN_OFF_MS)
        }
    }

    /**
     * Starts filtered BLE scan if rate-limit allows.
     * Returns 0 if scan started (or already scanning), or remaining ms to wait before next start.
     */
    @SuppressLint("MissingPermission")
    private fun startScanningLocked(adapter: BluetoothAdapter): Long {
        synchronized(scanLock) {
            if (!isRunning || !hasRequiredPermissions()) return 0L
            if (isCurrentlyScanning) return 0L
            val now = System.currentTimeMillis()
            val elapsed = now - lastScanStartMs
            if (lastScanStartMs > 0L && elapsed < SCAN_RATE_LIMIT_MS) {
                return SCAN_RATE_LIMIT_MS - elapsed
            }
            val sc = adapter.bluetoothLeScanner ?: return 1_000L

            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BitchatWireSpec.SERVICE_UUID))
                .build()
            val settingsBuilder = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                settingsBuilder
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                    .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            }

            runCatching {
                lastScanStartMs = now
                isCurrentlyScanning = true
                scanner = sc
                sc.startScan(listOf(filter), settingsBuilder.build(), scanCallback)
            }.onFailure {
                isCurrentlyScanning = false
            }
            return 0L
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanningLocked(force: Boolean) {
        synchronized(scanLock) {
            if (!isCurrentlyScanning && !force) return
            isCurrentlyScanning = false
            runCatching { scanner?.stopScan(scanCallback) }
        }
    }

    private fun refreshStatusNote() {
        val outLinks = linkCoordinator.readyClientCount()
        val subLinks = linkCoordinator.subscribedServerCount()
        val rxPart = if (rxFramesCount > 0) " • rx=$rxFramesCount" else ""
        val diagPart = if (lastBleDiag.isNotBlank()) " • $lastBleDiag" else ""
        val note = "Active as $localHandle • 2-Way BLE ($outLinks out / $subLinks sub • $advertiseStatusLabel • $scanAdsSeen ads$rxPart$diagPart)"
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

    private fun serverLinkKey(addr: String) = "S:$addr"
    private fun clientLinkKey(addr: String) = "C:$addr"

    /**
     * Broadcasts a Bitchat packet across all subscribed server links and ready client links
     * via the per-link serialized GATT send queue (matching bitchat-android BluetoothPacketBroadcaster).
     * Non-ANNOUNCE packets are deduplicated per physical address when both roles coexist.
     */
    @SuppressLint("MissingPermission")
    private fun broadcastPacket(packet: BitchatPacket, excludeAddress: String? = null) {
        if (!isRunning || !hasRequiredPermissions()) return
        val isAnnounce = packet.type == BitchatWireSpec.TYPE_ANNOUNCE
        val sentAddresses = HashSet<String>()

        // 1. Subscribed server centrals (sized to each central's negotiated MTU)
        for ((addr, _) in subscribedCentrals) {
            if (addr == excludeAddress) continue
            val budget = linkCoordinator.effectiveServerFrameBudget(addr)
            val frames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes = budget)
            for (frame in frames) {
                enqueueSerializedFrame(addr, isServerNotify = true, frame = frame)
            }
            sentAddresses.add(addr)
        }

        // 2. Ready outbound client links (deduplicating non-ANNOUNCE over shared dual-role ACL)
        // Guard on isClientReady(addr) so writes never collide with an in-flight CCCD writeDescriptor!
        for ((addr, _) in peerCharacteristics) {
            if (addr == excludeAddress) continue
            if (!isAnnounce && addr in sentAddresses) continue
            if (!connectedGatts.containsKey(addr) || !linkCoordinator.isClientReady(addr)) continue
            val budget = linkCoordinator.effectiveClientFrameBudget(addr)
            val frames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes = budget)
            for (frame in frames) {
                enqueueSerializedFrame(addr, isServerNotify = false, frame = frame)
            }
        }
    }

    private fun enqueueSerializedFrame(addr: String, isServerNotify: Boolean, frame: ByteArray) {
        val linkKey = if (isServerNotify) serverLinkKey(addr) else clientLinkKey(addr)
        val item = PendingBleFrame(
            address = addr,
            isServerNotify = isServerNotify,
            frame = frame,
            seqId = sendSeq.incrementAndGet()
        )
        val toStart = sendQueue.enqueue(linkKey, item)
        if (toStart != null) {
            dispatchPendingFrame(linkKey, toStart)
        }
    }

    @SuppressLint("MissingPermission")
    private fun dispatchPendingFrame(linkKey: String, item: PendingBleFrame) {
        if (!isRunning || !hasRequiredPermissions()) {
            sendQueue.dropLink(linkKey)
            inFlightSendSeq.remove(linkKey)
            return
        }

        val accepted = if (item.isServerNotify) {
            val server = gattServer
            val serverChar = serverCharacteristic
            val device = subscribedCentrals[item.address]
            if (server == null || serverChar == null || device == null) {
                sendQueue.dropLink(linkKey)
                inFlightSendSeq.remove(linkKey)
                return
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, serverChar, false, item.frame) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    serverChar.value = item.frame
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, serverChar, false)
                }
            }.getOrDefault(false)
        } else {
            val gatt = connectedGatts[item.address]
            val remoteChar = peerCharacteristics[item.address]
            if (gatt == null || remoteChar == null) {
                sendQueue.dropLink(linkKey)
                inFlightSendSeq.remove(linkKey)
                return
            }
            val mtu = linkCoordinator.getClientMtu(item.address)
            val fitsNoResponse = (mtu - 3) >= item.frame.size
            val primaryType = if (fitsNoResponse) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }
            val fallbackType = if (primaryType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val rc = gatt.writeCharacteristic(remoteChar, item.frame, primaryType)
                    if (rc == BluetoothStatusCodes.SUCCESS) {
                        true
                    } else {
                        gatt.writeCharacteristic(remoteChar, item.frame, fallbackType) ==
                            BluetoothStatusCodes.SUCCESS
                    }
                } else {
                    @Suppress("DEPRECATION")
                    remoteChar.writeType = primaryType
                    @Suppress("DEPRECATION")
                    remoteChar.value = item.frame
                    @Suppress("DEPRECATION")
                    if (gatt.writeCharacteristic(remoteChar)) {
                        true
                    } else {
                        @Suppress("DEPRECATION")
                        remoteChar.writeType = fallbackType
                        @Suppress("DEPRECATION")
                        gatt.writeCharacteristic(remoteChar)
                    }
                }
            }.getOrDefault(false)
        }

        if (accepted) {
            inFlightSendSeq[linkKey] = item.seqId
            // Safety watchdog in case a device OEM stack drops onCharacteristicWrite / onNotificationSent
            scope.launch {
                delay(SEND_WATCHDOG_TIMEOUT_MS)
                if (inFlightSendSeq[linkKey] == item.seqId) {
                    onSerializedFrameResult(linkKey, success = true)
                }
            }
        } else {
            val retryDelayMs = sendQueue.scheduleRetryOrDrop(linkKey)
            if (retryDelayMs != null) {
                scope.launch {
                    delay(retryDelayMs)
                    val retryItem = sendQueue.takeHeadForRetry(linkKey)
                    if (retryItem != null) {
                        dispatchPendingFrame(linkKey, retryItem)
                    }
                }
            } else {
                inFlightSendSeq.remove(linkKey)
                val next = sendQueue.takeHeadForRetry(linkKey)
                if (next != null) dispatchPendingFrame(linkKey, next)
            }
        }
    }

    private fun onSerializedFrameResult(linkKey: String, success: Boolean) {
        inFlightSendSeq.remove(linkKey)
        when (val outcome = sendQueue.completeHeadWithStatus(linkKey, success)) {
            is SerializedGattSendQueue.CallbackOutcome.Idle -> Unit
            is SerializedGattSendQueue.CallbackOutcome.StartNext -> {
                dispatchPendingFrame(linkKey, outcome.item)
            }
            is SerializedGattSendQueue.CallbackOutcome.RetryHeadAfterDelay -> {
                scope.launch {
                    delay(outcome.delayMs)
                    val retryItem = sendQueue.takeHeadForRetry(linkKey)
                    if (retryItem != null) {
                        dispatchPendingFrame(linkKey, retryItem)
                    }
                }
            }
        }
    }

    private fun handleIncomingFrame(
        bytes: ByteArray,
        rssi: Int = -65,
        sourceAddress: String? = null,
        viaServer: Boolean = false
    ) {
        val rawPacket = BitchatPacketCodec.decode(bytes) ?: return
        val packet = reassembler.ingest(rawPacket) ?: return
        if (packet.senderIdHex == localPeerIdHex) return

        rxFramesCount += 1
        if (sourceAddress != null) {
            linkCoordinator.observePeerOnAddress(sourceAddress, packet.senderIdHex, viaServer)
        }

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
                // Also ensure peer appears in Nearby Volunteers if a message arrived before ANNOUNCE
                if (!peerMap.containsKey(packet.senderIdHex)) {
                    peerMap[packet.senderIdHex] = MeshPeer(
                        peerIdHex = packet.senderIdHex,
                        handle = senderHandle,
                        rssi = rssi,
                        lastSeenMs = nowMs
                    )
                    publishPeerList()
                } else {
                    peerMap[packet.senderIdHex] = peerMap[packet.senderIdHex]!!.copy(lastSeenMs = nowMs)
                }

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
        refreshStatusNote()

        // Controlled multi-hop flood relay (never bounce back onto the ingress address)
        packet.withDecrementedTtl()?.let { relayed ->
            scope.launch { broadcastPacket(relayed, excludeAddress = sourceAddress) }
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

    @SuppressLint("MissingPermission")
    private fun forceEvictClientGatt(addr: String, gatt: BluetoothGatt, isFailure: Boolean, diag: String? = null) {
        if (!connectedGatts.remove(addr, gatt)) {
            // Stale GATT instance — never clobber a newer active link for addr; only close this stale handle
            scope.launch {
                delay(GATT_CLOSE_DELAY_MS)
                runCatching { gatt.close() }
            }
            return
        }
        if (diag != null) lastBleDiag = diag
        peerCharacteristics.remove(addr)
        servicesRequested.remove(addr)
        mtuConfigured.remove(addr)
        sendQueue.dropLink(clientLinkKey(addr))
        inFlightSendSeq.remove(clientLinkKey(addr))
        linkCoordinator.onClientDisconnected(addr, isFailure = isFailure, nowMs = System.currentTimeMillis())
        refreshStatusNote()

        // Upstream bitchat-android pattern: delay 500ms before gatt.close() so Bluedroid unwinds cleanly
        scope.launch {
            delay(GATT_CLOSE_DELAY_MS)
            runCatching { gatt.close() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun processScanResult(result: ScanResult) {
        if (!isRunning || !hasRequiredPermissions()) return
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
        scanRetryCount = 0

        // Extract stable 8-byte peerID from ScanResponse ServiceData when present (bitchat-android pattern)
        val serviceData = record.getServiceData(ParcelUuid(BitchatWireSpec.SERVICE_UUID))
        val advertisedPeerId = if (serviceData != null && serviceData.size >= BitchatWireSpec.SENDER_ID_LEN) {
            BitchatWireSpec.toHex(serviceData.copyOf(BitchatWireSpec.SENDER_ID_LEN))
        } else {
            null
        }
        if (advertisedPeerId == localPeerIdHex) return

        val now = System.currentTimeMillis()
        // Evict any hung half-open client GATT whose setup exceeded LINK_SETUP_TIMEOUT_MS
        val existingGatt = connectedGatts[addr]
        if (existingGatt != null && linkCoordinator.isClientSetupTimedOut(addr, now, LINK_SETUP_TIMEOUT_MS)) {
            runCatching { existingGatt.disconnect() }
            forceEvictClientGatt(addr, existingGatt, isFailure = true, diag = "setupTimeout")
        }

        if (!linkCoordinator.tryBeginClientConnect(addr, advertisedPeerId, now)) {
            if (scanAdsSeen <= 3 || scanAdsSeen % 15 == 0) refreshStatusNote()
            return
        }

        lastBleDiag = "connecting"
        refreshStatusNote()

        scope.launch {
            if (!isRunning) {
                linkCoordinator.onClientDisconnected(addr, isFailure = false, nowMs = System.currentTimeMillis())
                return@launch
            }
            val gatt = runCatching {
                device.connectGatt(context, false, gattClientCallback, BluetoothDevice.TRANSPORT_LE)
            }.getOrNull()
            if (gatt != null) {
                connectedGatts[addr] = gatt
                // Link-setup watchdog (bitchat-android LINK_SETUP_TIMEOUT_MS pattern + forced eviction
                // if Android never fires STATE_DISCONNECTED on a dead/gone peripheral)
                launch {
                    delay(LINK_SETUP_TIMEOUT_MS)
                    if (connectedGatts[addr] === gatt && !linkCoordinator.isClientReady(addr)) {
                        runCatching { gatt.disconnect() }
                        delay(1_000L)
                        if (connectedGatts[addr] === gatt && !linkCoordinator.isClientReady(addr)) {
                            forceEvictClientGatt(addr, gatt, isFailure = true, diag = "setupTimeout")
                        }
                    }
                }
            } else {
                linkCoordinator.onClientDisconnected(addr, isFailure = true, nowMs = System.currentTimeMillis())
                refreshStatusNote()
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            processScanResult(result)
        }

        @SuppressLint("MissingPermission")
        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) {
                processScanResult(r)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            synchronized(scanLock) { isCurrentlyScanning = false }
            stopScanningLocked(force = true)
            lastBleDiag = "scanErr=$errorCode"
            refreshStatusNote()
            if (errorCode != SCAN_FAILED_FEATURE_UNSUPPORTED) {
                scanRetryCount++
                val baseMs = when (errorCode) {
                    SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> SCAN_RETRY_BASE_MS * 3
                    SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> 10_000L
                    else -> SCAN_RETRY_BASE_MS
                }
                val delayMs = (baseMs * scanRetryCount).coerceAtMost(SCAN_RETRY_MAX_MS)
                scanFailBackoffUntilMs = System.currentTimeMillis() + delayMs
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun subscribeCccdWithRetry(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor
    ): Boolean {
        repeat(SUBSCRIBE_ATTEMPTS) {
            if (!isRunning) return false
            val accepted = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            }.getOrDefault(false)
            if (accepted) return true
            delay(SUBSCRIBE_RETRY_MS)
        }
        return false
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val addr = gatt.device?.address ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (connectedGatts[addr] !== gatt || !isRunning) {
                    runCatching { gatt.disconnect() }
                    scope.launch {
                        delay(GATT_CLOSE_DELAY_MS)
                        runCatching { gatt.close() }
                    }
                    return
                }
                lastBleDiag = "connected"
                refreshStatusNote()
                // Upstream bitchat-android pattern: 200ms settle delay before requestMtu(517)
                scope.launch {
                    delay(MTU_SETTLE_DELAY_MS)
                    if (connectedGatts[addr] !== gatt || !isRunning) return@launch
                    val mtuStarted = runCatching { gatt.requestMtu(517) }.getOrDefault(false)
                    if (!mtuStarted) {
                        triggerDiscoverServicesOnce(addr, gatt)
                    } else {
                        delay(1_500L)
                        if (connectedGatts[addr] === gatt && !servicesRequested.contains(addr)) {
                            triggerDiscoverServicesOnce(addr, gatt)
                        }
                    }
                }
            } else {
                val isFailure = status != BluetoothGatt.GATT_SUCCESS || !linkCoordinator.isClientReady(addr)
                val diag = if (status != BluetoothGatt.GATT_SUCCESS) "gattStatus=$status" else null
                forceEvictClientGatt(addr, gatt, isFailure = isFailure, diag = diag)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                linkCoordinator.onClientMtuChanged(addr, mtu)
                lastBleDiag = "mtu=$mtu"
            } else {
                lastBleDiag = "mtuErr=$status"
            }
            refreshStatusNote()
            // Guard against Android firing onMtuChanged twice on a shared BLE ACL
            if (mtuConfigured.add(addr)) {
                triggerDiscoverServicesOnce(addr, gatt)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServiceChanged(gatt: BluetoothGatt) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            peerCharacteristics.remove(addr)
            servicesRequested.remove(addr)
            lastBleDiag = "svcChanged"
            refreshStatusNote()
            triggerDiscoverServicesOnce(addr, gatt)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastBleDiag = "discErr=$status"
                refreshStatusNote()
                runCatching { gatt.disconnect() }
                return
            }
            val service = gatt.getService(BitchatWireSpec.SERVICE_UUID)
            val char = service?.getCharacteristic(BitchatWireSpec.CHARACTERISTIC_UUID)
            if (char == null) {
                lastBleDiag = "svcMissing"
                refreshStatusNote()
                runCatching { gatt.disconnect() }
                return
            }

            peerCharacteristics[addr] = char
            runCatching { gatt.setCharacteristicNotification(char, true) }
            val cccd = char.getDescriptor(BitchatWireSpec.CCCD_UUID)
            if (cccd != null) {
                scope.launch {
                    val subscribed = subscribeCccdWithRetry(gatt, cccd)
                    if (connectedGatts[addr] !== gatt || !isRunning) return@launch
                    if (!subscribed) {
                        lastBleDiag = "cccdBusy"
                        linkCoordinator.onClientReady(addr)
                        refreshStatusNote()
                        sendAnnounce()
                        return@launch
                    }
                    // Fallback if remote peripheral does not emit onDescriptorWrite promptly
                    delay(1_000L)
                    if (connectedGatts[addr] === gatt && !linkCoordinator.isClientReady(addr)) {
                        linkCoordinator.onClientReady(addr)
                        lastBleDiag = "ready"
                        refreshStatusNote()
                        sendAnnounce()
                    }
                }
            } else {
                linkCoordinator.onClientReady(addr)
                lastBleDiag = "ready"
                refreshStatusNote()
                sendAnnounce()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (descriptor.uuid == BitchatWireSpec.CCCD_UUID) {
                linkCoordinator.onClientReady(addr)
                lastBleDiag = if (status == BluetoothGatt.GATT_SUCCESS) "notifyOK" else "cccdErr=$status"
                refreshStatusNote()
                scope.launch {
                    delay(150L)
                    if (connectedGatts[addr] === gatt) sendAnnounce()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID) {
                onSerializedFrameResult(clientLinkKey(addr), status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID) {
                handleIncomingFrame(value, sourceAddress = addr, viaServer = false)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val addr = gatt.device?.address ?: return
            if (connectedGatts[addr] !== gatt || !isRunning) return
            if (characteristic.uuid == BitchatWireSpec.CHARACTERISTIC_UUID) {
                @Suppress("DEPRECATION")
                characteristic.value?.let {
                    handleIncomingFrame(it, sourceAddress = addr, viaServer = false)
                }
            }
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid == BitchatWireSpec.SERVICE_UUID) {
                serviceAddedDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address ?: return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedServerDevices[addr] = device
                linkCoordinator.onServerConnected(addr)
                lastBleDiag = "srvConn"
                refreshStatusNote()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedServerDevices.remove(addr)
                subscribedCentrals.remove(addr)
                preparedWrites.discard(addr)
                sendQueue.dropLink(serverLinkKey(addr))
                inFlightSendSeq.remove(serverLinkKey(addr))
                linkCoordinator.onServerDisconnected(addr)
                refreshStatusNote()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val addr = device.address ?: return
            val prevMtu = linkCoordinator.getServerMtu(addr)
            linkCoordinator.onServerMtuChanged(addr, mtu)
            lastBleDiag = "srvMtu=$mtu"
            refreshStatusNote()
            // If peer already subscribed before MTU rose above default 23, immediately re-announce at full MTU
            if (prevMtu <= 23 && mtu > 23 && subscribedCentrals.containsKey(addr)) {
                scope.launch {
                    delay(120L)
                    if (subscribedCentrals.containsKey(addr)) {
                        sendAnnounce()
                    }
                }
            }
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
        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            val addr = device.address
            val value = if (addr != null && descriptor.uuid == BitchatWireSpec.CCCD_UUID &&
                subscribedCentrals.containsKey(addr)
            ) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
            runCatching {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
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
                connectedServerDevices[addr] = device
                val enable = value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true ||
                    value?.contentEquals(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == true
                if (enable) {
                    subscribedCentrals[addr] = device
                    linkCoordinator.onServerSubscriptionChanged(addr, true)
                    subscribedNow = true
                } else {
                    subscribedCentrals.remove(addr)
                    sendQueue.dropLink(serverLinkKey(addr))
                    inFlightSendSeq.remove(serverLinkKey(addr))
                    linkCoordinator.onServerSubscriptionChanged(addr, false)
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
                    delay(350L)
                    if (addr != null && subscribedCentrals.containsKey(addr)) {
                        sendAnnounce()
                    }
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
                    val ok = preparedWrites.append(addr, offset, value)
                    if (responseNeeded) {
                        val status = if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_INVALID_OFFSET
                        runCatching {
                            gattServer?.sendResponse(device, requestId, status, offset, value)
                        }
                    }
                    return
                }
                // Respond immediately BEFORE packet processing so remote ATT WriteWithResponse never times out
                if (responseNeeded) {
                    runCatching {
                        gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                    }
                }
                handleIncomingFrame(value, sourceAddress = addr, viaServer = true)
                return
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
            val assembled = if (addr != null) preparedWrites.finish(addr, execute) else null
            runCatching {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (assembled != null) {
                handleIncomingFrame(assembled, sourceAddress = addr, viaServer = true)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            val addr = device.address ?: return
            onSerializedFrameResult(serverLinkKey(addr), status == BluetoothGatt.GATT_SUCCESS)
        }
    }
}
