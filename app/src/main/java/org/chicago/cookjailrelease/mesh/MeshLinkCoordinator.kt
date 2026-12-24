package org.chicago.cookjailrelease.mesh

/**
 * Pure-Kotlin BLE dual-role link coordinator, retry backoff tracker, and ATT Long Write
 * reassembler adapted from permissionlesstech/bitchat-android's BluetoothConnectionTracker
 * and MeshConnectionTracker.
 *
 * Isolating this state machine from Android's Bluetooth binder types keeps every backoff,
 * dual-role deduplication, MTU framing, and prepared-write invariant directly unit-testable.
 */
internal class MeshLinkCoordinator(
    private val retryBaseDelayMs: Long = 5_000L,
    private val maxRetryDelayMs: Long = 30_000L,
    private val attemptExpiryMs: Long = 60_000L,
    private val inFlightTimeoutMs: Long = 12_000L,
    private val maxClientLinks: Int = 6
) {
    data class AddressLinks(
        val hasClient: Boolean = false,
        val clientReady: Boolean = false,
        val clientStartedAtMs: Long = 0L,
        val clientMtu: Int = 23,
        val clientPeerId: String? = null,
        val hasServer: Boolean = false,
        val serverSubscribed: Boolean = false,
        val serverMtu: Int = 23,
        val serverPeerId: String? = null
    ) {
        val isEmpty: Boolean get() = !hasClient && !hasServer
        val hasUsableLink: Boolean get() = hasClient || serverSubscribed
    }

    private data class FailureBackoff(
        val attempts: Int,
        val lastFailedAtMs: Long
    )

    private data class InFlightConnect(
        val address: String,
        val peerId: String?,
        val startedAtMs: Long
    )

    private val lock = Any()
    private val linksByAddress = HashMap<String, AddressLinks>()
    private val failureBackoffs = HashMap<String, FailureBackoff>()
    private var inFlightConnect: InFlightConnect? = null

    fun clear() = synchronized(lock) {
        linksByAddress.clear()
        failureBackoffs.clear()
        inFlightConnect = null
    }

    /**
     * Checks whether an outgoing GATT client connect to [address] should proceed now.
     *
     * Enforces upstream bitchat-android invariants that prevent Android gattStatus=133 storms:
     * 1. Never open a second connection while another outgoing connect handshake is in flight.
     * 2. Never connect as client to an address that already has a client link or subscribed server link.
     * 3. Never open a duplicate link to a peerID already reachable on another rotating RPA address.
     * 4. Honor exponential retry backoff (5s -> 10s -> 20s -> 30s) after failed attempts.
     */
    fun tryBeginClientConnect(
        address: String,
        advertisedPeerId: String?,
        nowMs: Long
    ): Boolean = synchronized(lock) {
        pruneExpiredLocked(nowMs)

        // Serialize outgoing connectGatt() handshakes so Bluedroid/Fluoride never collides on HCI
        val currentInFlight = inFlightConnect
        if (currentInFlight != null) {
            if (nowMs - currentInFlight.startedAtMs < inFlightTimeoutMs) {
                return@synchronized false
            }
            // Expired in-flight handshake; allow replacement
            inFlightConnect = null
        }

        // Skip if already usable via client or subscribed server link
        val existing = linksByAddress[address]
        if (existing != null && existing.hasUsableLink) {
            return@synchronized false
        }

        // Skip if peerID (from ScanResponse ServiceData) is already connected on another RPA
        if (!advertisedPeerId.isNullOrEmpty() && isPeerConnectedLocked(advertisedPeerId)) {
            return@synchronized false
        }

        // Enforce client connection limit
        val clientCount = linksByAddress.values.count { it.hasClient }
        if (clientCount >= maxClientLinks) {
            return@synchronized false
        }

        // Enforce exponential retry backoff after failures (e.g. gattStatus=133)
        val backoff = failureBackoffs[address]
        if (backoff != null) {
            val requiredDelay = backoffDelayMs(backoff.attempts)
            if (nowMs - backoff.lastFailedAtMs < requiredDelay) {
                return@synchronized false
            }
        }

        inFlightConnect = InFlightConnect(address, advertisedPeerId, nowMs)
        linksByAddress[address] = (existing ?: AddressLinks()).copy(
            hasClient = true,
            clientReady = false,
            clientStartedAtMs = nowMs,
            clientMtu = 23,
            clientPeerId = advertisedPeerId ?: existing?.clientPeerId
        )
        true
    }

    fun backoffDelayMs(attempts: Int): Long {
        if (attempts <= 0) return 0L
        val shift = (attempts - 1).coerceAtMost(3)
        return (retryBaseDelayMs shl shift).coerceAtMost(maxRetryDelayMs)
    }

    fun currentInFlightAddress(nowMs: Long): String? = synchronized(lock) {
        val f = inFlightConnect ?: return@synchronized null
        if (nowMs - f.startedAtMs >= inFlightTimeoutMs) {
            inFlightConnect = null
            null
        } else {
            f.address
        }
    }

    fun isInFlightExpired(address: String, nowMs: Long): Boolean = synchronized(lock) {
        val f = inFlightConnect
        f != null && f.address == address && (nowMs - f.startedAtMs >= inFlightTimeoutMs)
    }

    /**
     * Checks whether a half-open client slot at [address] has exceeded [timeoutMs], independent of
     * whether [inFlightConnect] has since rotated to another peer. Prevents permanent client slot leaks.
     */
    fun isClientSetupTimedOut(address: String, nowMs: Long, timeoutMs: Long): Boolean = synchronized(lock) {
        val cur = linksByAddress[address] ?: return@synchronized false
        cur.hasClient && !cur.clientReady && cur.clientStartedAtMs > 0L &&
            (nowMs - cur.clientStartedAtMs >= timeoutMs)
    }

    fun onClientMtuChanged(address: String, mtu: Int) = synchronized(lock) {
        val cur = linksByAddress[address] ?: return@synchronized
        linksByAddress[address] = cur.copy(clientMtu = mtu.coerceAtLeast(23))
    }

    fun onClientReady(address: String) = synchronized(lock) {
        if (inFlightConnect?.address == address) {
            inFlightConnect = null
        }
        failureBackoffs.remove(address)
        val cur = linksByAddress[address] ?: AddressLinks(hasClient = true)
        linksByAddress[address] = cur.copy(hasClient = true, clientReady = true)
    }

    fun onClientDisconnected(address: String, isFailure: Boolean, nowMs: Long) = synchronized(lock) {
        if (inFlightConnect?.address == address) {
            inFlightConnect = null
        }
        if (isFailure) {
            val prev = failureBackoffs[address]
            val nextAttempts = if (prev != null && nowMs - prev.lastFailedAtMs < attemptExpiryMs) {
                (prev.attempts + 1).coerceAtMost(8)
            } else {
                1
            }
            failureBackoffs[address] = FailureBackoff(nextAttempts, nowMs)
        }
        val cur = linksByAddress[address] ?: return@synchronized
        val updated = cur.copy(
            hasClient = false,
            clientReady = false,
            clientStartedAtMs = 0L,
            clientMtu = 23,
            clientPeerId = null
        )
        if (updated.isEmpty) {
            linksByAddress.remove(address)
        } else {
            linksByAddress[address] = updated
        }
    }

    fun onServerConnected(address: String) = synchronized(lock) {
        val cur = linksByAddress[address] ?: AddressLinks()
        linksByAddress[address] = cur.copy(hasServer = true)
    }

    fun onServerMtuChanged(address: String, mtu: Int) = synchronized(lock) {
        val cur = linksByAddress[address] ?: AddressLinks(hasServer = true)
        linksByAddress[address] = cur.copy(hasServer = true, serverMtu = mtu.coerceAtLeast(23))
    }

    fun onServerSubscriptionChanged(address: String, subscribed: Boolean) = synchronized(lock) {
        val cur = linksByAddress[address] ?: AddressLinks(hasServer = true)
        linksByAddress[address] = cur.copy(hasServer = true, serverSubscribed = subscribed)
        if (subscribed) {
            failureBackoffs.remove(address)
        }
    }

    fun onServerDisconnected(address: String) = synchronized(lock) {
        val cur = linksByAddress[address] ?: return@synchronized
        val updated = cur.copy(hasServer = false, serverSubscribed = false, serverMtu = 23, serverPeerId = null)
        if (updated.isEmpty) {
            linksByAddress.remove(address)
        } else {
            linksByAddress[address] = updated
        }
    }

    fun observePeerOnAddress(address: String, peerIdHex: String, viaServer: Boolean) = synchronized(lock) {
        val cur = linksByAddress[address] ?: return@synchronized
        linksByAddress[address] = if (viaServer) {
            cur.copy(serverPeerId = peerIdHex)
        } else {
            cur.copy(clientPeerId = peerIdHex)
        }
    }

    fun getClientMtu(address: String): Int = synchronized(lock) {
        linksByAddress[address]?.clientMtu ?: 23
    }

    fun getServerMtu(address: String): Int = synchronized(lock) {
        linksByAddress[address]?.serverMtu ?: 23
    }

    fun effectiveServerFrameBudget(address: String): Int {
        val usable = getServerMtu(address) - 3
        return if (usable >= 38) {
            usable.coerceAtMost(BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES)
        } else {
            BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES
        }
    }

    fun effectiveClientFrameBudget(address: String): Int {
        val usable = getClientMtu(address) - 3
        return if (usable >= 38) {
            usable.coerceAtMost(BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES)
        } else {
            BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES
        }
    }

    fun isServerSubscribed(address: String): Boolean = synchronized(lock) {
        linksByAddress[address]?.serverSubscribed == true
    }

    fun isClientReady(address: String): Boolean = synchronized(lock) {
        linksByAddress[address]?.clientReady == true
    }

    fun hasUsableLink(address: String): Boolean = synchronized(lock) {
        linksByAddress[address]?.hasUsableLink == true
    }

    fun readyClientCount(): Int = synchronized(lock) {
        linksByAddress.values.count { it.clientReady }
    }

    fun subscribedServerCount(): Int = synchronized(lock) {
        linksByAddress.values.count { it.serverSubscribed }
    }

    private fun isPeerConnectedLocked(peerIdHex: String): Boolean {
        return linksByAddress.values.any { links ->
            (links.hasClient && links.clientPeerId == peerIdHex) ||
                (links.serverSubscribed && links.serverPeerId == peerIdHex)
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val it = failureBackoffs.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.lastFailedAtMs > attemptExpiryMs) {
                it.remove()
            }
        }
    }
}

/**
 * Reassembles Bluetooth ATT Prepared Write (Long Write) chunks by byte offset per remote address.
 * Handles sequential and retried offset writes safely up to [maxBytes].
 */
internal class PreparedWriteAssembler(private val maxBytes: Int = 8192) {
    private val buffers = HashMap<String, ByteArray>()

    @Synchronized
    fun append(address: String, offset: Int, chunk: ByteArray): Boolean {
        if (offset < 0 || chunk.isEmpty()) return false
        val end = offset + chunk.size
        if (end > maxBytes) return false

        val existing = if (offset == 0) ByteArray(0) else (buffers[address] ?: ByteArray(0))
        val targetSize = maxOf(existing.size, end)
        val updated = if (targetSize == existing.size) existing else existing.copyOf(targetSize)
        System.arraycopy(chunk, 0, updated, offset, chunk.size)
        buffers[address] = updated
        return true
    }

    @Synchronized
    fun finish(address: String, execute: Boolean): ByteArray? {
        val data = buffers.remove(address) ?: return null
        return if (execute && data.isNotEmpty()) data else null
    }

    @Synchronized
    fun discard(address: String) {
        buffers.remove(address)
    }

    @Synchronized
    fun clear() {
        buffers.clear()
    }
}

/**
 * Pure per-link FIFO send queue enforcing Android's single-in-flight GATT operation rule
 * (adapted from permissionlesstech/bitchat-android's BluetoothPacketBroadcaster).
 */
internal class SerializedGattSendQueue<T>(private val maxPendingPerLink: Int = 64) {
    private class LinkState<T> {
        val queue = ArrayDeque<T>()
        var inFlight: Boolean = false
        var retries: Int = 0
        var callbackFailures: Int = 0
    }

    sealed class CallbackOutcome<out T> {
        data object Idle : CallbackOutcome<Nothing>()
        data class StartNext<T>(val item: T) : CallbackOutcome<T>()
        data class RetryHeadAfterDelay(val delayMs: Long) : CallbackOutcome<Nothing>()
    }

    private val lock = Any()
    private val states = HashMap<String, LinkState<T>>()

    /** Enqueues [item] for [linkKey]; returns the item to start immediately if the link was idle. */
    fun enqueue(linkKey: String, item: T): T? = synchronized(lock) {
        val st = states.getOrPut(linkKey) { LinkState() }
        if (st.queue.size >= maxPendingPerLink) return@synchronized null
        st.queue.addLast(item)
        if (!st.inFlight) {
            st.inFlight = true
            st.retries = 0
            st.callbackFailures = 0
            st.queue.firstOrNull()
        } else {
            null
        }
    }

    /** Called when the current in-flight item completes successfully; returns next item to start (if any). */
    fun completeHead(linkKey: String): T? = when (val outcome = completeHeadWithStatus(linkKey, success = true)) {
        is CallbackOutcome.StartNext -> outcome.item
        else -> null
    }

    /**
     * Handles GATT write/notify callback completion with status-aware retry (mirrors upstream
     * bitchat-android BluetoothPacketBroadcaster MAX_CALLBACK_RETRIES = 3).
     */
    fun completeHeadWithStatus(
        linkKey: String,
        success: Boolean,
        maxCallbackRetries: Int = 3,
        baseDelayMs: Long = 25L
    ): CallbackOutcome<T> = synchronized(lock) {
        val st = states[linkKey] ?: return@synchronized CallbackOutcome.Idle
        st.inFlight = false
        if (st.queue.isEmpty()) {
            states.remove(linkKey)
            return@synchronized CallbackOutcome.Idle
        }
        if (!success && st.callbackFailures < maxCallbackRetries) {
            st.callbackFailures++
            val shift = (st.callbackFailures - 1).coerceAtMost(3)
            val delayMs = (baseDelayMs shl shift).coerceAtMost(250L)
            return@synchronized CallbackOutcome.RetryHeadAfterDelay(delayMs)
        }
        st.queue.removeFirst()
        st.retries = 0
        st.callbackFailures = 0
        if (st.queue.isEmpty()) {
            states.remove(linkKey)
            CallbackOutcome.Idle
        } else {
            st.inFlight = true
            CallbackOutcome.StartNext(st.queue.first())
        }
    }

    /**
     * Records a retryable start failure (e.g. Android GATT busy).
     * Returns retry delay in ms, or null if max retries exceeded (in which case head is dropped).
     */
    fun scheduleRetryOrDrop(linkKey: String, maxRetries: Int = 4, baseDelayMs: Long = 25L): Long? =
        synchronized(lock) {
            val st = states[linkKey] ?: return@synchronized null
            st.inFlight = false
            if (st.queue.isEmpty()) {
                states.remove(linkKey)
                return@synchronized null
            }
            st.retries++
            if (st.retries > maxRetries) {
                st.queue.removeFirst()
                st.retries = 0
                st.callbackFailures = 0
                if (st.queue.isEmpty()) states.remove(linkKey)
                null
            } else {
                val shift = (st.retries - 1).coerceAtMost(3)
                (baseDelayMs shl shift).coerceAtMost(250L)
            }
        }

    /** Acquires the head item for retry after delay; returns null if link was dropped or already in flight. */
    fun takeHeadForRetry(linkKey: String): T? = synchronized(lock) {
        val st = states[linkKey] ?: return@synchronized null
        if (st.inFlight || st.queue.isEmpty()) return@synchronized null
        st.inFlight = true
        st.queue.firstOrNull()
    }

    fun dropLink(linkKey: String) {
        synchronized(lock) {
            states.remove(linkKey)
        }
    }

    fun clear() {
        synchronized(lock) {
            states.clear()
        }
    }
}
