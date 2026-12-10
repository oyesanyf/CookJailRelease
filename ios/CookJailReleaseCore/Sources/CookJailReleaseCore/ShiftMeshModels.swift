import Foundation

public enum MeshTransportState: String, Sendable {
    case off = "OFF"
    case permissionRequired = "PERMISSION_REQUIRED"
    case bluetoothDisabled = "BLUETOOTH_DISABLED"
    case unsupported = "UNSUPPORTED"
    case active = "ACTIVE"
}

public enum VolunteerShiftBeacon: String, CaseIterable, Identifiable, Sendable {
    case coveringDoor = "Covering Div 5 Door"
    case needBreakCover = "Taking Break — Need Cover"
    case haveSupplies = "Have Coats / CTA Cards"
    case imminentOutside = "Watching Imminent Exits"

    public var id: String { rawValue }

    public var wireText: String {
        switch self {
        case .coveringDoor:
            return "[Div5] Covering Division 5 exit door right now."
        case .needBreakCover:
            return "[Div5] Stepping away for a short break — can someone cover Div 5?"
        case .haveSupplies:
            return "[Div5] Supplies ready outside Division 5 (warm gear / CTA cards / water)."
        case .imminentOutside:
            return "[Div5] Active exits coming out now — volunteers standing by at the door."
        }
    }
}

/// Automated Division 5 break announcements posted to Nearby Bluetooth Chat when a volunteer
/// starts, finishes, cancels, or is called back early from a guarded break.
/// Strictly public shift coordination text; never contains private watchlists or notes.
public enum MeshBreakAnnouncement {
    public static func started(durationMin: Int, returnTimeLabel: String? = nil) -> String {
        let safeMin = min(max(durationMin, 5), 60)
        let cleanReturn = returnTimeLabel?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !cleanReturn.isEmpty {
            return "[Div5] Taking a \(safeMin)-min break (back ~\(cleanReturn)). Guarded exit alerts ON — can someone cover Div 5?"
        }
        return "[Div5] Taking a \(safeMin)-min break. Guarded exit alerts ON — can someone cover Div 5?"
    }

    public static func returned() -> String {
        "[Div5] Back at Division 5 from break."
    }

    public static func completed(durationMin: Int) -> String {
        let safeMin = min(max(durationMin, 5), 60)
        return "[Div5] \(safeMin)-min break finished — heading back to Division 5."
    }

    public static func interrupted(imminentCount: Int) -> String {
        let count = max(imminentCount, 1)
        let suffix = count == 1 ? "" : "s"
        return "[Div5] Break cut short — \(count) imminent release\(suffix) posted! Heading back to Division 5."
    }
}

public struct MeshPeer: Identifiable, Equatable, Sendable {
    public var id: String { peerIdHex }
    public let peerIdHex: String
    public let handle: String
    public let rssi: Int
    public let lastSeenMs: Int64

    public init(peerIdHex: String, handle: String, rssi: Int, lastSeenMs: Int64) {
        self.peerIdHex = peerIdHex
        self.handle = handle
        self.rssi = rssi
        self.lastSeenMs = lastSeenMs
    }
}

public struct MeshShiftMessage: Identifiable, Equatable, Sendable {
    public let id: String
    public let senderIdHex: String
    public let senderHandle: String
    public let text: String
    public let timestampMs: Int64
    public let hopCount: Int
    public let isFromSelf: Bool

    public init(
        id: String,
        senderIdHex: String,
        senderHandle: String,
        text: String,
        timestampMs: Int64,
        hopCount: Int,
        isFromSelf: Bool
    ) {
        self.id = id
        self.senderIdHex = senderIdHex
        self.senderHandle = senderHandle
        self.text = text
        self.timestampMs = timestampMs
        self.hopCount = hopCount
        self.isFromSelf = isFromSelf
    }
}

/// Strictly public Cook County board summary relayed over BLE mesh to nearby offline phones.
/// Privacy invariant: NEVER contains private watchlists, user notes, or search queries.
public struct MeshQueueSummary: Equatable, Sendable {
    public static let wirePrefix = "[CCRM-SNAP-v1]"

    public let officialBoardTimestamp: String?
    public let fetchedAtMs: Int64
    public let totalPagesFetched: Int
    public let totalBoardCount: Int
    public let imminentCount: Int
    public let activeProcessingCount: Int
    public let noGoHoldCount: Int
    public let dischargedOnBoardCount: Int
    public let meanEstimatedWaitMin: Int
    public let medianEstimatedWaitMin: Int
    public let iqrLowMin: Int
    public let iqrHighMin: Int
    public let releasesLastHour: Int
    public let breakStatus: BreakWindowStatus
    public let breakMinMinutes: Int
    public let breakMaxMinutes: Int
    public let breakHeadline: String
    public let imminentBookings: [String]
    public let relayedByHandle: String
    public let hopCount: Int

    public init(
        officialBoardTimestamp: String?,
        fetchedAtMs: Int64,
        totalPagesFetched: Int,
        totalBoardCount: Int,
        imminentCount: Int,
        activeProcessingCount: Int,
        noGoHoldCount: Int,
        dischargedOnBoardCount: Int,
        meanEstimatedWaitMin: Int,
        medianEstimatedWaitMin: Int,
        iqrLowMin: Int,
        iqrHighMin: Int,
        releasesLastHour: Int,
        breakStatus: BreakWindowStatus,
        breakMinMinutes: Int,
        breakMaxMinutes: Int,
        breakHeadline: String,
        imminentBookings: [String],
        relayedByHandle: String = "",
        hopCount: Int = 0
    ) {
        self.officialBoardTimestamp = officialBoardTimestamp
        self.fetchedAtMs = fetchedAtMs
        self.totalPagesFetched = totalPagesFetched
        self.totalBoardCount = totalBoardCount
        self.imminentCount = imminentCount
        self.activeProcessingCount = activeProcessingCount
        self.noGoHoldCount = noGoHoldCount
        self.dischargedOnBoardCount = dischargedOnBoardCount
        self.meanEstimatedWaitMin = meanEstimatedWaitMin
        self.medianEstimatedWaitMin = medianEstimatedWaitMin
        self.iqrLowMin = iqrLowMin
        self.iqrHighMin = iqrHighMin
        self.releasesLastHour = releasesLastHour
        self.breakStatus = breakStatus
        self.breakMinMinutes = breakMinMinutes
        self.breakMaxMinutes = breakMaxMinutes
        self.breakHeadline = breakHeadline
        self.imminentBookings = imminentBookings
        self.relayedByHandle = relayedByHandle
        self.hopCount = hopCount
    }

    public static func fromPublicSnapshot(_ snapshot: QueueSnapshot) -> MeshQueueSummary {
        let st = snapshot.statistics
        let ba = st.breakAdvisory
        let imminentIds = snapshot.records
            .filter { $0.category == .imminent }
            .prefix(8)
            .map { $0.bookingNumber }

        return MeshQueueSummary(
            officialBoardTimestamp: snapshot.officialBoardTimestamp,
            fetchedAtMs: snapshot.fetchedAtMs,
            totalPagesFetched: snapshot.totalPagesFetched,
            totalBoardCount: st.totalBoardCount,
            imminentCount: st.imminentCount,
            activeProcessingCount: st.activeProcessingCount,
            noGoHoldCount: st.noGoHoldCount,
            dischargedOnBoardCount: st.dischargedOnBoardCount,
            meanEstimatedWaitMin: Int(st.meanEstimatedWaitMin),
            medianEstimatedWaitMin: Int(st.medianEstimatedWaitMin),
            iqrLowMin: st.iqrLowMin,
            iqrHighMin: st.iqrHighMin,
            releasesLastHour: st.releasesLastHour,
            breakStatus: ba.status,
            breakMinMinutes: ba.recommendedBreakMinMinutes,
            breakMaxMinutes: ba.recommendedBreakMaxMinutes,
            breakHeadline: String(ba.headline.prefix(72)),
            imminentBookings: imminentIds
        )
    }

    private struct WirePayload: Codable {
        let t: String?
        let f: Int64
        let p: Int
        let tot: Int
        let imm: Int
        let rev: Int
        let nogo: Int
        let dis: Int
        let mw: Int
        let mdw: Int
        let iqr: [Int]
        let rlh: Int
        let brk: String
        let bmin: Int
        let bmax: Int
        let bhead: String
        let ib: [String]
    }

    public func toWireMessage() -> String {
        let payload = WirePayload(
            t: officialBoardTimestamp,
            f: fetchedAtMs,
            p: totalPagesFetched,
            tot: totalBoardCount,
            imm: imminentCount,
            rev: activeProcessingCount,
            nogo: noGoHoldCount,
            dis: dischargedOnBoardCount,
            mw: meanEstimatedWaitMin,
            mdw: medianEstimatedWaitMin,
            iqr: [iqrLowMin, iqrHighMin],
            rlh: releasesLastHour,
            brk: breakStatus.rawValue,
            bmin: breakMinMinutes,
            bmax: breakMaxMinutes,
            bhead: String(breakHeadline.prefix(72)),
            ib: Array(imminentBookings.prefix(8))
        )
        let encoder = JSONEncoder()
        guard let data = try? encoder.encode(payload),
              let json = String(data: data, encoding: .utf8) else {
            return Self.wirePrefix + "{}"
        }
        return Self.wirePrefix + json
    }

    public static func decodeWireMessage(
        _ wireText: String,
        senderHandle: String,
        hopCount: Int
    ) -> MeshQueueSummary? {
        guard wireText.hasPrefix(wirePrefix) else { return nil }
        let jsonPart = String(wireText.dropFirst(wirePrefix.count)).trimmingCharacters(in: .whitespacesAndNewlines)
        guard let data = jsonPart.data(using: .utf8),
              let decoded = try? JSONDecoder().decode(WirePayload.self, from: data) else {
            return nil
        }

        let brk = BreakWindowStatus(rawValue: decoded.brk) ?? .shortRotationOnly
        let safeBookings = decoded.ib.prefix(8).filter { !$0.isEmpty && $0.allSatisfy { ch in ch.isNumber } }
        return MeshQueueSummary(
            officialBoardTimestamp: decoded.t?.isEmpty == true ? nil : decoded.t,
            fetchedAtMs: decoded.f,
            totalPagesFetched: max(1, decoded.p),
            totalBoardCount: max(0, decoded.tot),
            imminentCount: max(0, decoded.imm),
            activeProcessingCount: max(0, decoded.rev),
            noGoHoldCount: max(0, decoded.nogo),
            dischargedOnBoardCount: max(0, decoded.dis),
            meanEstimatedWaitMin: max(0, decoded.mw),
            medianEstimatedWaitMin: max(0, decoded.mdw),
            iqrLowMin: max(0, decoded.iqr.first ?? 0),
            iqrHighMin: max(0, decoded.iqr.dropFirst().first ?? 0),
            releasesLastHour: max(0, decoded.rlh),
            breakStatus: brk,
            breakMinMinutes: max(0, decoded.bmin),
            breakMaxMinutes: max(0, decoded.bmax),
            breakHeadline: decoded.bhead,
            imminentBookings: Array(safeBookings),
            relayedByHandle: senderHandle,
            hopCount: hopCount
        )
    }

    public func toRelayedQueueSnapshot() -> QueueSnapshot {
        let activeTotal = imminentCount + activeProcessingCount
        let imminentRecords = imminentBookings.enumerated().map { idx, booking in
            DetaineeRecord(
                bookingNumber: booking,
                progressPercent: 100,
                dischargeStatus: "Being Discharged (via Local Mesh)",
                rawDischargedFlag: "NO",
                category: .imminent,
                boardPage: 1,
                boardRowOnPage: idx + 1,
                priorityRank: idx + 1,
                estimatedMinutesRemaining: WaitWindow(minMinutes: 5, maxMinutes: 30),
                intakeDateIso: nil,
                intakeAgeDays: nil
            )
        }
        let isPause = breakStatus == .extendedBreakQueueClear || breakStatus == .pauseRecommendedBreak
        let sender = relayedByHandle.isEmpty ? "nearby volunteer" : relayedByHandle
        let advisory = VolunteerBreakAdvisory(
            status: breakStatus,
            isPauseDetected: isPause,
            isVerifiedByShiftHistory: false,
            recommendedBreakMinMinutes: breakMinMinutes,
            recommendedBreakMaxMinutes: breakMaxMinutes,
            monitoringSpanMinutes: 0,
            minutesSinceLastDischarge: nil,
            minutesSinceLastBoardActivity: nil,
            nearestExpectedExitMinutes: imminentCount > 0 ? 5 : (activeTotal == 0 ? nil : meanEstimatedWaitMin),
            highestActiveProgressPercent: imminentCount > 0 ? 100 : 0,
            longestActiveWaitObservedMinutes: 0,
            headline: breakHeadline.isEmpty
                ? VolunteerBreakAdvisory.fallback(imminentCount: imminentCount, activeCount: activeTotal).headline
                : breakHeadline,
            guidance: "Relayed over local Bluetooth mesh from \(sender) (\(hopCount) hop\(hopCount == 1 ? "" : "s")). Reconnect to cellular when available for full row details.",
            evidenceSummary: "\(imminentCount) imminent • \(activeProcessingCount) reviewing • \(noGoHoldCount) NO GO • Via Local Mesh"
        )
        let nonDischarged = activeTotal + noGoHoldCount
        let holdRate = nonDischarged == 0 ? 0 : Int((Double(noGoHoldCount) / Double(nonDischarged)) * 100.0)

        var activeStages: [StageCount] = []
        if imminentCount > 0 { activeStages.append(StageCount(stage: "Being Discharged", count: imminentCount)) }
        if activeProcessingCount > 0 { activeStages.append(StageCount(stage: "Reviewing for Discharge", count: activeProcessingCount)) }
        var allStages = activeStages
        if noGoHoldCount > 0 { allStages.append(StageCount(stage: "NO GO / Hold", count: noGoHoldCount)) }
        if dischargedOnBoardCount > 0 { allStages.append(StageCount(stage: "Discharged", count: dischargedOnBoardCount)) }

        let stats = QueueStatistics(
            totalBoardCount: totalBoardCount,
            imminentCount: imminentCount,
            activeProcessingCount: activeProcessingCount,
            totalActivelyReleasingCount: activeTotal,
            noGoHoldCount: noGoHoldCount,
            dischargedOnBoardCount: dischargedOnBoardCount,
            queueLengthStats: QueueLengthStats(
                sampleCount: 1,
                currentLength: activeTotal,
                meanLength: Double(activeTotal),
                medianLength: Double(activeTotal),
                minLength: activeTotal,
                maxLength: activeTotal,
                stdDevLength: 0.0,
                deltaFromPrevious: nil,
                trendPerHour: nil,
                recentSamples: []
            ),
            meanEstimatedWaitMin: Double(meanEstimatedWaitMin),
            medianEstimatedWaitMin: Double(medianEstimatedWaitMin),
            iqrLowMin: iqrLowMin,
            iqrHighMin: iqrHighMin,
            stdDevEstimatedWaitMin: 0.0,
            observedCompletedCount: 0,
            observedMeanDurationMin: nil,
            observedMedianDurationMin: nil,
            observedMinDurationMin: nil,
            observedMaxDurationMin: nil,
            observedCi95HalfWidthMin: nil,
            observedImminentToExitCount: 0,
            observedImminentToExitMeanMin: nil,
            releasesLastHour: releasesLastHour,
            releasesLast3Hours: releasesLastHour,
            estimatedClearanceHours: activeTotal == 0 ? 0.0 : (releasesLastHour > 0 ? Double(activeTotal) / Double(releasesLastHour) : nil),
            noGoHoldRatePercent: holdRate,
            sameDayCount: 0,
            sameDayPercent: 0,
            recent1To7DaysCount: 0,
            longTermOver7DaysCount: 0,
            unknownIntakeDateCount: activeTotal,
            activeStageBreakdown: activeStages,
            allStageBreakdown: allStages,
            breakAdvisory: advisory
        )

        return QueueSnapshot(
            records: imminentRecords,
            statistics: stats,
            officialBoardTimestamp: officialBoardTimestamp,
            fetchedAtMs: fetchedAtMs,
            totalPagesFetched: totalPagesFetched,
            syncDurationMs: 1,
            isFromOfflineCache: true,
            transitions: []
        )
    }
}
