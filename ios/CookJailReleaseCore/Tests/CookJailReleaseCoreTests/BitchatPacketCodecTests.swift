import XCTest
@testable import CookJailReleaseCore

final class BitchatPacketCodecTests: XCTestCase {

    func testEncodeAndDecodeRoundTripsHeaderTtlTimestampSenderAndPayload() {
        let senderId = Data([0x01, 0x23, 0x45, 0x67, 0x89, 0xAB, 0xCD, 0xEF])
        let original = BitchatPacket(
            type: BitchatWireSpec.typeMessage,
            ttl: 4,
            timestampMs: 1_765_287_060_000,
            senderId: senderId,
            payload: Data("[Div5] Covering Division 5 door".utf8)
        )

        let encoded = BitchatPacketCodec.encode(original, allowCompression: false)
        XCTAssertEqual(encoded[0], BitchatWireSpec.protocolVersion)
        XCTAssertEqual(encoded[1], BitchatWireSpec.typeMessage)
        XCTAssertEqual(encoded[2], 4)

        let decoded = BitchatPacketCodec.decode(encoded)
        XCTAssertNotNil(decoded)
        XCTAssertEqual(decoded?.type, original.type)
        XCTAssertEqual(decoded?.ttl, original.ttl)
        XCTAssertEqual(decoded?.timestampMs, original.timestampMs)
        XCTAssertEqual(decoded?.senderId, senderId)
        XCTAssertEqual(
            String(data: decoded?.payload ?? Data(), encoding: .utf8),
            "[Div5] Covering Division 5 door"
        )

        // Dedup key must stay identical when TTL is decremented across hops
        let relayed = decoded?.withDecrementedTtl()
        XCTAssertNotNil(relayed)
        XCTAssertEqual(relayed?.ttl, 3)
        XCTAssertEqual(original.dedupKey(), relayed?.dedupKey())
    }

    func testSplitIntoFramesAndReassembleHandlesLargeCompressedBoardRelayOverMtu() {
        let senderId = BitchatWireSpec.generateEphemeralSenderId()
        let repeatedItems = (1...25).map { "item\($0)" }.joined(separator: " ")
        let bigText = "Cook County Division 5 offline board relay check " + repeatedItems
        let packet = BitchatPacket(
            type: BitchatWireSpec.typeMessage,
            ttl: 4,
            timestampMs: 1_765_287_123_000,
            senderId: senderId,
            payload: Data(bigText.utf8)
        )

        let frames = BitchatPacketCodec.splitIntoFrames(packet, maxFrameBytes: 90)
        XCTAssertGreaterThanOrEqual(frames.count, 2)
        XCTAssertTrue(frames.allSatisfy { $0.count <= 90 })

        let reassembler = MeshFragmentReassembler()
        var reconstructed: BitchatPacket?
        for frame in frames {
            guard let decodedFrame = BitchatPacketCodec.decode(frame) else {
                XCTFail("Fragment failed to decode")
                return
            }
            reconstructed = reassembler.ingest(decodedFrame)
        }
        XCTAssertNotNil(reconstructed)
        XCTAssertEqual(String(data: reconstructed?.payload ?? Data(), encoding: .utf8), bigText)
    }

    func testMeshQueueSummaryEncodesStrictlyPublicFieldsAndNeverLeaksWatchlist() {
        let records = [
            DetaineeRecord(
                bookingNumber: "20261209001",
                progressPercent: 100,
                dischargeStatus: "Being Discharged",
                rawDischargedFlag: "NO",
                category: .imminent,
                boardPage: 1,
                boardRowOnPage: 1,
                priorityRank: 1,
                estimatedMinutesRemaining: WaitWindow(minMinutes: 5, maxMinutes: 30),
                intakeDateIso: "2026-12-09",
                intakeAgeDays: 0
            ),
            DetaineeRecord(
                bookingNumber: "20261209002",
                progressPercent: 0,
                dischargeStatus: "Reviewing for Discharge",
                rawDischargedFlag: "NO",
                category: .activeProcessing,
                boardPage: 1,
                boardRowOnPage: 2,
                priorityRank: 2,
                estimatedMinutesRemaining: WaitWindow(minMinutes: 120, maxMinutes: 300),
                intakeDateIso: "2026-12-09",
                intakeAgeDays: 0
            )
        ]

        let analytics = QueueAnalyticsEngine().recordAndCompute(
            currentRecords: records,
            existingObservations: [:],
            nowMs: 1_765_287_060_000
        )
        let snap = QueueSnapshot(
            records: records,
            statistics: analytics.statistics,
            officialBoardTimestamp: "Wednesday, December 9, 2026 9:10 AM",
            fetchedAtMs: 1_765_287_060_000,
            totalPagesFetched: 9,
            syncDurationMs: 700,
            isFromOfflineCache: false,
            transitions: []
        )

        let summary = MeshQueueSummary.fromPublicSnapshot(snap)
        let wire = summary.toWireMessage()
        XCTAssertTrue(wire.hasPrefix(MeshQueueSummary.wirePrefix))
        XCTAssertFalse(wire.localizedCaseInsensitiveContains("watchlist"))

        let decoded = MeshQueueSummary.decodeWireMessage(
            wire,
            senderHandle: "Div5-ABCD",
            hopCount: 2
        )
        XCTAssertNotNil(decoded)
        XCTAssertEqual(decoded?.imminentCount, 1)
        XCTAssertEqual(decoded?.activeProcessingCount, 1)
        XCTAssertEqual(decoded?.imminentBookings, ["20261209001"])
        XCTAssertEqual(decoded?.relayedByHandle, "Div5-ABCD")
        XCTAssertEqual(decoded?.hopCount, 2)

        let offlineSnap = decoded?.toRelayedQueueSnapshot()
        XCTAssertEqual(offlineSnap?.isFromOfflineCache, true)
        XCTAssertEqual(offlineSnap?.statistics.imminentCount, 1)
        XCTAssertEqual(offlineSnap?.records.first?.bookingNumber, "20261209001")
    }

    func testDeduplicatorDropsDuplicateKeysAndBoundsMemory() {
        let dedup = MeshPacketDeduplicator(maxEntries: 3)
        XCTAssertTrue(dedup.markIfNew("k1"))
        XCTAssertFalse(dedup.markIfNew("k1"))
        XCTAssertTrue(dedup.markIfNew("k2"))
        XCTAssertTrue(dedup.markIfNew("k3"))
        XCTAssertTrue(dedup.markIfNew("k4")) // Evicts k1
        XCTAssertTrue(dedup.markIfNew("k1"))
    }

    func testDecodeRejectsMalformedPacketsSafely() {
        XCTAssertNil(BitchatPacketCodec.decode(Data(repeating: 0x00, count: 5)))
        XCTAssertNil(BitchatPacketCodec.decode(Data(repeating: 0xFF, count: 30)))
    }

    func testMeshBreakAnnouncementsFitInSingleBleFrameAndFormatCleanly() {
        let started = MeshBreakAnnouncement.started(durationMin: 20, returnTimeLabel: "7:30 AM")
        let returned = MeshBreakAnnouncement.returned()
        let completed = MeshBreakAnnouncement.completed(durationMin: 20)
        let interrupted = MeshBreakAnnouncement.interrupted(imminentCount: 2)

        XCTAssertTrue(started.contains("20-min break"))
        XCTAssertTrue(started.contains("7:30 AM"))
        XCTAssertTrue(returned.contains("Back at Division 5"))
        XCTAssertTrue(completed.contains("20-min break finished"))
        XCTAssertTrue(interrupted.contains("2 imminent releases"))

        let senderId = BitchatWireSpec.generateEphemeralSenderId()
        for msg in [started, returned, completed, interrupted] {
            XCTAssertLessThanOrEqual(msg.count, BitchatWireSpec.maxUserMessageChars)
            let pkt = BitchatPacket(
                type: BitchatWireSpec.typeMessage,
                ttl: BitchatWireSpec.defaultTtl,
                timestampMs: 1_765_287_200_000,
                senderId: senderId,
                payload: Data(msg.utf8)
            )
            let frames = BitchatPacketCodec.splitIntoFrames(pkt)
            XCTAssertEqual(frames.count, 1, "Break announcement should fit in 1 BLE frame: \(msg)")
            let decoded = BitchatPacketCodec.decode(frames[0])
            XCTAssertNotNil(decoded)
            XCTAssertEqual(String(data: decoded?.payload ?? Data(), encoding: .utf8), msg)
        }
    }

    func testTwoWayMacAndMobilePeerChatExchangeOverSmallMtuAndMultiHopRelay() {
        // Simulate Mac / iPhone peer A <-> Windows / Android peer B two-way BLE chat
        let macSender = Data([0xA1, 0xB2, 0xC3, 0xD4, 0x01, 0x02, 0x03, 0x04])
        let phoneSender = Data([0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80])
        let macHandle = BitchatWireSpec.defaultEphemeralHandle(senderId: macSender)
        let phoneHandle = BitchatWireSpec.defaultEphemeralHandle(senderId: phoneSender)

        let macReassembler = MeshFragmentReassembler()
        let phoneReassembler = MeshFragmentReassembler()
        let macDedup = MeshPacketDeduplicator(maxEntries: 64)
        let phoneDedup = MeshPacketDeduplicator(maxEntries: 64)

        // 1. Mac -> Phone ANNOUNCE + Chat message + Break announcement (at constrained 64-byte ATT MTU)
        let macAnnounce = BitchatPacket(
            type: BitchatWireSpec.typeAnnounce,
            ttl: 2,
            timestampMs: 1_765_287_300_000,
            senderId: macSender,
            payload: Data(macHandle.utf8)
        )
        let announceFrames = BitchatPacketCodec.splitIntoFrames(macAnnounce, maxFrameBytes: 64)
        var phoneGotAnnounce: BitchatPacket?
        for frame in announceFrames {
            guard let decoded = BitchatPacketCodec.decode(frame) else {
                XCTFail("Phone failed to decode Mac announce frame")
                return
            }
            phoneGotAnnounce = phoneReassembler.ingest(decoded)
        }
        XCTAssertEqual(String(data: phoneGotAnnounce?.payload ?? Data(), encoding: .utf8), macHandle)
        XCTAssertTrue(phoneDedup.markIfNew(phoneGotAnnounce!.dedupKey()))

        let macChatText = BitchatWireSpec.sanitizeUserMessage(
            "[Div5] Mac station online outside Division 5 — 2 imminent exits coming out now!"
        )
        let macMsg = BitchatPacket(
            type: BitchatWireSpec.typeMessage,
            ttl: BitchatWireSpec.defaultTtl,
            timestampMs: 1_765_287_301_000,
            senderId: macSender,
            payload: Data(macChatText.utf8)
        )
        let macMsgFrames = BitchatPacketCodec.splitIntoFrames(macMsg, maxFrameBytes: 64)
        XCTAssertGreaterThanOrEqual(macMsgFrames.count, 2)
        // Deliver out-of-order to verify fragment reassembly resilience
        var phoneGotMsg: BitchatPacket?
        for frame in macMsgFrames.reversed() {
            guard let decoded = BitchatPacketCodec.decode(frame) else {
                XCTFail("Phone failed to decode Mac message fragment")
                return
            }
            phoneGotMsg = phoneReassembler.ingest(decoded)
        }
        XCTAssertEqual(String(data: phoneGotMsg?.payload ?? Data(), encoding: .utf8), macChatText)
        XCTAssertTrue(phoneDedup.markIfNew(phoneGotMsg!.dedupKey()))
        // Duplicate flood replay with decremented TTL must be suppressed
        let relayedCopy = phoneGotMsg!.withDecrementedTtl()!
        XCTAssertFalse(phoneDedup.markIfNew(relayedCopy.dedupKey()))

        // 2. Phone -> Mac reply (including VolunteerShiftBeacon wire format)
        let phoneReply = BitchatPacket(
            type: BitchatWireSpec.typeMessage,
            ttl: BitchatWireSpec.defaultTtl,
            timestampMs: 1_765_287_302_000,
            senderId: phoneSender,
            payload: Data(VolunteerShiftBeacon.coveringDoor.wireText.utf8)
        )
        let phoneFrames = BitchatPacketCodec.splitIntoFrames(phoneReply, maxFrameBytes: 42)
        XCTAssertGreaterThanOrEqual(phoneFrames.count, 4)
        XCTAssertTrue(phoneFrames.allSatisfy { $0.count <= 42 })
        var macGotReply: BitchatPacket?
        for frame in phoneFrames {
            guard let decoded = BitchatPacketCodec.decode(frame) else {
                XCTFail("Mac failed to decode Phone reply frame")
                return
            }
            macGotReply = macReassembler.ingest(decoded)
        }
        XCTAssertEqual(
            String(data: macGotReply?.payload ?? Data(), encoding: .utf8),
            VolunteerShiftBeacon.coveringDoor.wireText
        )
        XCTAssertEqual(macGotReply?.senderIdHex, BitchatWireSpec.toHex(phoneSender))
        XCTAssertTrue(macDedup.markIfNew(macGotReply!.dedupKey()))
        XCTAssertEqual(phoneHandle, "Div5-1020")
    }
}
