package org.chicago.cookjailrelease.mesh

import org.chicago.cookjailrelease.analytics.QueueAnalyticsEngine
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class BitchatPacketCodecTest {

    @Test
    fun encodeAndDecode_roundTripsHeaderTtlTimestampSenderAndPayload() {
        val senderId = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte())
        val original = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = 4,
            timestampMs = 1_765_287_060_000L,
            senderId = senderId,
            payload = "[Div5] Covering Division 5 door".toByteArray(StandardCharsets.UTF_8)
        )

        val encoded = BitchatPacketCodec.encode(original, allowCompression = false)
        assertEquals(BitchatWireSpec.PROTOCOL_VERSION, encoded[0])
        assertEquals(BitchatWireSpec.TYPE_MESSAGE, encoded[1])
        assertEquals(4.toByte(), encoded[2])

        val decoded = BitchatPacketCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(original.type, decoded!!.type)
        assertEquals(original.ttl, decoded.ttl)
        assertEquals(original.timestampMs, decoded.timestampMs)
        assertArrayEquals(senderId, decoded.senderId)
        assertEquals("[Div5] Covering Division 5 door", String(decoded.payload, StandardCharsets.UTF_8))

        // Dedup key must stay identical when TTL is decremented across hops
        val relayed = decoded.withDecrementedTtl()!!
        assertEquals(3, relayed.ttl)
        assertEquals(original.dedupKey(), relayed.dedupKey())
    }

    @Test
    fun splitIntoFramesAndReassemble_handlesLargeCompressedBoardRelayOverMtu() {
        val senderId = BitchatWireSpec.generateEphemeralSenderId()
        val bigText = ("Cook County Division 5 offline board relay check " + (1..25).joinToString(" ") { "item$it" })
        val packet = BitchatPacket(
            type = BitchatWireSpec.TYPE_MESSAGE,
            ttl = 4,
            timestampMs = 1_765_287_123_000L,
            senderId = senderId,
            payload = bigText.toByteArray(StandardCharsets.UTF_8)
        )

        val frames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes = 90)
        assertTrue(frames.size >= 2)
        assertTrue(frames.all { it.size <= 90 })

        val reassembler = MeshFragmentReassembler()
        var reconstructed: BitchatPacket? = null
        for (frame in frames) {
            val decodedFrame = BitchatPacketCodec.decode(frame)!!
            reconstructed = reassembler.ingest(decodedFrame)
        }
        assertNotNull(reconstructed)
        assertEquals(bigText, String(reconstructed!!.payload, StandardCharsets.UTF_8))
    }

    @Test
    fun meshQueueSummary_encodesStrictlyPublicFieldsAndNeverLeaksPrivateWatchlistNotes() {
        val records = listOf(
            DetaineeRecord(
                bookingNumber = "20261209001",
                progressPercent = 100,
                dischargeStatus = "Being Discharged",
                rawDischargedFlag = "NO",
                category = DischargeCategory.IMMINENT,
                boardPage = 1,
                boardRowOnPage = 1,
                priorityRank = 1,
                estimatedMinutesRemaining = 5..30,
                intakeDateIso = "2026-12-09",
                intakeAgeDays = 0
            ),
            DetaineeRecord(
                bookingNumber = "20261209002",
                progressPercent = 0,
                dischargeStatus = "Reviewing for Discharge",
                rawDischargedFlag = "NO",
                category = DischargeCategory.ACTIVE_PROCESSING,
                boardPage = 1,
                boardRowOnPage = 2,
                priorityRank = 2,
                estimatedMinutesRemaining = 120..300,
                intakeDateIso = "2026-12-09",
                intakeAgeDays = 0
            )
        )
        val analytics = QueueAnalyticsEngine().recordAndCompute(records, emptyMap(), 1_765_287_060_000L)
        val snap = QueueSnapshot(
            records = records,
            statistics = analytics.statistics,
            officialBoardTimestamp = "Wednesday, December 9, 2026 9:10 AM",
            fetchedAtMs = 1_765_287_060_000L,
            totalPagesFetched = 9,
            syncDurationMs = 700L
        )

        val summary = MeshQueueSummary.fromPublicSnapshot(snap)
        val wire = summary.toWireMessage()
        assertTrue(wire.startsWith(MeshQueueSummary.WIRE_PREFIX))
        assertFalse(wire.contains("watchlist", ignoreCase = true))

        val decoded = MeshQueueSummary.decodeWireMessage(wire, senderHandle = "Div5-ABCD", hopCount = 2)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.imminentCount)
        assertEquals(1, decoded.activeProcessingCount)
        assertEquals(listOf("20261209001"), decoded.imminentBookings)
        assertEquals("Div5-ABCD", decoded.relayedByHandle)
        assertEquals(2, decoded.hopCount)

        val offlineSnap = decoded.toRelayedQueueSnapshot()
        assertTrue(offlineSnap.isFromOfflineCache)
        assertEquals(1, offlineSnap.statistics.imminentCount)
        assertEquals("20261209001", offlineSnap.records.first().bookingNumber)
    }

    @Test
    fun deduplicator_dropsDuplicateKeysAndBoundsMemory() {
        val dedup = MeshPacketDeduplicator(maxEntries = 3)
        assertTrue(dedup.markIfNew("k1"))
        assertFalse(dedup.markIfNew("k1"))
        assertTrue(dedup.markIfNew("k2"))
        assertTrue(dedup.markIfNew("k3"))
        assertTrue(dedup.markIfNew("k4")) // Evicts k1
        assertTrue(dedup.markIfNew("k1"))
    }

    @Test
    fun decode_rejectsMalformedOrOversizedPacketsSafely() {
        assertNull(BitchatPacketCodec.decode(ByteArray(5)))
        assertNull(BitchatPacketCodec.decode(ByteArray(30) { 0xFF.toByte() }))
    }

    @Test
    fun meshBreakAnnouncements_fitInSingleBleFrameAndFormatCleanly() {
        val started = MeshBreakAnnouncement.started(durationMin = 20, returnTimeLabel = "7:30 AM")
        val returned = MeshBreakAnnouncement.returned()
        val completed = MeshBreakAnnouncement.completed(durationMin = 20)
        val interrupted = MeshBreakAnnouncement.interrupted(imminentCount = 2)

        assertTrue(started.contains("20-min break"))
        assertTrue(started.contains("7:30 AM"))
        assertTrue(returned.contains("Back at Division 5"))
        assertTrue(completed.contains("20-min break finished"))
        assertTrue(interrupted.contains("2 imminent releases"))

        val senderId = BitchatWireSpec.generateEphemeralSenderId()
        listOf(started, returned, completed, interrupted).forEach { msg ->
            assertTrue(msg.length <= BitchatWireSpec.MAX_USER_MESSAGE_CHARS)
            val pkt = BitchatPacket(
                type = BitchatWireSpec.TYPE_MESSAGE,
                ttl = BitchatWireSpec.DEFAULT_TTL,
                timestampMs = 1_765_287_200_000L,
                senderId = senderId,
                payload = msg.toByteArray(StandardCharsets.UTF_8)
            )
            val frames = BitchatPacketCodec.splitIntoFrames(pkt)
            assertEquals("Break announcement should fit in 1 BLE frame: $msg", 1, frames.size)
            val decoded = BitchatPacketCodec.decode(frames.first())
            assertNotNull(decoded)
            assertEquals(msg, String(decoded!!.payload, StandardCharsets.UTF_8))
        }
    }
}
