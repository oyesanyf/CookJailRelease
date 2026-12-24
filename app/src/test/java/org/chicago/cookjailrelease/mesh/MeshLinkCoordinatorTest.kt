package org.chicago.cookjailrelease.mesh

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class MeshLinkCoordinatorTest {

    @Test
    fun connectBackoff_preventsGatt133ReconnectStormAndResetsOnSuccess() {
        val coord = MeshLinkCoordinator(
            retryBaseDelayMs = 5_000L,
            maxRetryDelayMs = 30_000L,
            attemptExpiryMs = 60_000L,
            inFlightTimeoutMs = 12_000L
        )
        val addr = "AA:BB:CC:DD:EE:01"

        // Attempt 1 starts cleanly
        assertTrue(coord.tryBeginClientConnect(addr, advertisedPeerId = null, nowMs = 1_000L))
        // Second immediate scan result while in-flight is blocked
        assertFalse(coord.tryBeginClientConnect(addr, advertisedPeerId = null, nowMs = 1_050L))
        // Different peer while first handshake is in-flight is also serialized (1-at-a-time HCI)
        assertFalse(coord.tryBeginClientConnect("AA:BB:CC:DD:EE:02", advertisedPeerId = null, nowMs = 1_100L))

        // Failure #1 (e.g. gattStatus=133) -> must wait 5,000ms
        coord.onClientDisconnected(addr, isFailure = true, nowMs = 2_000L)
        assertFalse(coord.tryBeginClientConnect(addr, null, nowMs = 2_050L))
        assertFalse(coord.tryBeginClientConnect(addr, null, nowMs = 6_999L))
        assertTrue(coord.tryBeginClientConnect(addr, null, nowMs = 7_000L))

        // Failure #2 -> exponential backoff 10,000ms
        coord.onClientDisconnected(addr, isFailure = true, nowMs = 8_000L)
        assertFalse(coord.tryBeginClientConnect(addr, null, nowMs = 17_999L))
        assertTrue(coord.tryBeginClientConnect(addr, null, nowMs = 18_000L))

        // Failure #3 -> exponential backoff 20,000ms
        coord.onClientDisconnected(addr, isFailure = true, nowMs = 19_000L)
        assertFalse(coord.tryBeginClientConnect(addr, null, nowMs = 38_999L))
        assertTrue(coord.tryBeginClientConnect(addr, null, nowMs = 39_000L))

        // Becoming ready clears backoff completely
        coord.onClientReady(addr)
        assertEquals(1, coord.readyClientCount())
        coord.onClientDisconnected(addr, isFailure = false, nowMs = 45_000L)
        assertTrue(coord.tryBeginClientConnect(addr, null, nowMs = 45_100L))
    }

    @Test
    fun dualRoleSlots_blocksRedundantClientWhenServerSubscribedAndDedupsRotatingRpa() {
        val coord = MeshLinkCoordinator()
        val laptopAddr1 = "11:22:33:44:55:66"
        val laptopAddr2 = "11:22:33:44:55:77" // Same peer after BLE RPA rotation
        val laptopPeerId = "0123456789abcdef"

        // Unsubscribed server connection does NOT block outgoing client attempt (bitchat-android invariant)
        coord.onServerConnected(laptopAddr1)
        assertFalse(coord.hasUsableLink(laptopAddr1))

        // Once remote peer subscribes to our GATT server CCCD, link is usable 2-way -> skip client connect
        coord.onServerSubscriptionChanged(laptopAddr1, subscribed = true)
        coord.observePeerOnAddress(laptopAddr1, laptopPeerId, viaServer = true)
        assertTrue(coord.hasUsableLink(laptopAddr1))
        assertEquals(1, coord.subscribedServerCount())
        assertFalse(coord.tryBeginClientConnect(laptopAddr1, laptopPeerId, nowMs = 1_000L))

        // Same peer advertising from rotated RPA address is ALSO skipped because peerId is already linked
        assertFalse(coord.tryBeginClientConnect(laptopAddr2, laptopPeerId, nowMs = 1_500L))

        // Disconnecting server frees the peer cleanly
        coord.onServerDisconnected(laptopAddr1)
        assertEquals(0, coord.subscribedServerCount())
        assertTrue(coord.tryBeginClientConnect(laptopAddr2, laptopPeerId, nowMs = 2_000L))
    }

    @Test
    fun mtuTracking_computesSafeFrameBudgetForClientAndServerLinks() {
        val coord = MeshLinkCoordinator()
        val addr = "AA:BB:CC:DD:EE:09"
        coord.onServerConnected(addr)
        coord.onServerMtuChanged(addr, 45)
        assertEquals(42, coord.effectiveServerFrameBudget(addr))

        coord.onServerMtuChanged(addr, 100)
        assertEquals(97, coord.effectiveServerFrameBudget(addr))

        coord.onServerMtuChanged(addr, 517)
        assertEquals(BitchatWireSpec.DEFAULT_MAX_FRAME_BYTES, coord.effectiveServerFrameBudget(addr))

        assertTrue(coord.tryBeginClientConnect(addr, null, nowMs = 1_000L))
        coord.onClientMtuChanged(addr, 45)
        assertEquals(42, coord.effectiveClientFrameBudget(addr))

        // Verify a message splits & reassembles cleanly at 42-byte budget (MTU=45)
        val pkt = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = 4,
            timestampMs = 1_798_122_500_000L,
            senderId = BitchatWireSpec.generateEphemeralSenderId(),
            payload = "Small MTU 45 test message outside Division 5".toByteArray(StandardCharsets.UTF_8)
        )
        val frames = BitchatPacketCodec.splitIntoFrames(pkt, maxFrameBytes = 42)
        assertTrue(frames.size >= 4)
        assertTrue(frames.all { it.size <= 42 })
        val reassembler = MeshFragmentReassembler()
        var decoded: BitchatPacket? = null
        for (f in frames) {
            decoded = reassembler.ingest(BitchatPacketCodec.decode(f)!!)
        }
        assertEquals(
            "Small MTU 45 test message outside Division 5",
            String(decoded!!.payload, StandardCharsets.UTF_8)
        )
    }

    @Test
    fun clientSetupTimeout_detectsHungHalfOpenLinkEvenAfterInFlightRotates() {
        val coord = MeshLinkCoordinator(inFlightTimeoutMs = 12_000L)
        val addrA = "AA:00:00:00:00:01"
        val addrB = "AA:00:00:00:00:02"

        assertTrue(coord.tryBeginClientConnect(addrA, null, nowMs = 1_000L))
        assertFalse(coord.isClientSetupTimedOut(addrA, nowMs = 12_500L, timeoutMs = 15_000L))

        // After 12s inFlight expires, addrB starts connecting and overwrites inFlightConnect
        assertTrue(coord.tryBeginClientConnect(addrB, null, nowMs = 13_500L))
        assertFalse(coord.isInFlightExpired(addrA, nowMs = 16_500L))
        // Per-link setup timeout STILL detects addrA so its GATT handle can never leak permanently
        assertTrue(coord.isClientSetupTimedOut(addrA, nowMs = 16_500L, timeoutMs = 15_000L))

        coord.onClientDisconnected(addrA, isFailure = true, nowMs = 16_500L)
        assertFalse(coord.isClientSetupTimedOut(addrA, nowMs = 17_000L, timeoutMs = 15_000L))
    }

    @Test
    fun preparedWriteAssembler_reassemblesLongWriteChunksAndRejectsOversizedOrCancelled() {
        val asm = PreparedWriteAssembler(maxBytes = 256)
        val addr = "22:33:44:55:66:77"
        val packet = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = 4,
            timestampMs = 1_798_122_000_000L,
            senderId = BitchatWireSpec.generateEphemeralSenderId(),
            payload = "Hello from Windows laptop over ATT Long Write!".toByteArray(StandardCharsets.UTF_8)
        )
        val encoded = BitchatPacketCodec.encode(packet, allowCompression = false)
        assertTrue(encoded.size > 40)

        // Split into 18-byte ATT Prepare Write chunks (simulating 23-byte ATT MTU Long Write)
        var offset = 0
        while (offset < encoded.size) {
            val end = (offset + 18).coerceAtMost(encoded.size)
            assertTrue(asm.append(addr, offset, encoded.copyOfRange(offset, end)))
            offset = end
        }
        val assembled = asm.finish(addr, execute = true)
        assertArrayEquals(encoded, assembled)
        assertEquals(
            "Hello from Windows laptop over ATT Long Write!",
            String(BitchatPacketCodec.decode(assembled!!)!!.payload, StandardCharsets.UTF_8)
        )

        // Cancelled execute write discards buffer cleanly
        assertTrue(asm.append(addr, 0, byteArrayOf(1, 2, 3)))
        assertNull(asm.finish(addr, execute = false))

        // Oversized or negative offset rejected safely
        assertFalse(asm.append(addr, -1, byteArrayOf(1)))
        assertFalse(asm.append(addr, 250, ByteArray(20)))
    }

    @Test
    fun serializedGattSendQueue_enforcesSingleInFlightFifoAndRetryBackoff() {
        val q = SerializedGattSendQueue<String>(maxPendingPerLink = 4)
        val key = "C:AA:BB:CC:DD:EE:01"

        // First enqueue starts immediately; subsequent frames queue behind it
        assertEquals("f1", q.enqueue(key, "f1"))
        assertNull(q.enqueue(key, "f2"))
        assertNull(q.enqueue(key, "f3"))

        // Busy start schedules bounded exponential backoff (25ms -> 50ms)
        assertEquals(25L, q.scheduleRetryOrDrop(key, maxRetries = 2, baseDelayMs = 25L))
        assertEquals("f1", q.takeHeadForRetry(key))
        assertEquals(50L, q.scheduleRetryOrDrop(key, maxRetries = 2, baseDelayMs = 25L))
        assertEquals("f1", q.takeHeadForRetry(key))

        // Completing f1 advances immediately to f2, then f3, then idle
        assertEquals("f2", q.completeHead(key))
        // Non-SUCCESS callback status retries head before dropping (mirrors upstream MAX_CALLBACK_RETRIES)
        val retry1 = q.completeHeadWithStatus(key, success = false, maxCallbackRetries = 2, baseDelayMs = 25L)
        assertEquals(SerializedGattSendQueue.CallbackOutcome.RetryHeadAfterDelay(25L), retry1)
        assertEquals("f2", q.takeHeadForRetry(key))
        val retry2 = q.completeHeadWithStatus(key, success = false, maxCallbackRetries = 2, baseDelayMs = 25L)
        assertEquals(SerializedGattSendQueue.CallbackOutcome.RetryHeadAfterDelay(50L), retry2)
        assertEquals("f2", q.takeHeadForRetry(key))
        // Exceeding maxCallbackRetries drops f2 and advances cleanly to f3
        val advance = q.completeHeadWithStatus(key, success = false, maxCallbackRetries = 2, baseDelayMs = 25L)
        assertEquals(SerializedGattSendQueue.CallbackOutcome.StartNext("f3"), advance)
        assertNull(q.completeHead(key))
    }
}
