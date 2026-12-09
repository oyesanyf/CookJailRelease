import XCTest
@testable import CookJailReleaseCore

final class QueueAnalyticsEngineTests: XCTestCase {
    private let engine = QueueAnalyticsEngine(retentionHours: 72)

    private func makeRecord(
        booking: String,
        category: DischargeCategory,
        status: String,
        progress: Int,
        minWait: Int,
        maxWait: Int,
        ageDays: Int?
    ) -> DetaineeRecord {
        DetaineeRecord(
            bookingNumber: booking,
            progressPercent: progress,
            dischargeStatus: status,
            rawDischargedFlag: category == .discharged ? "YES" : "NO",
            category: category,
            boardPage: 1,
            boardRowOnPage: 1,
            priorityRank: (category == .imminent || category == .activeProcessing) ? 1 : nil,
            estimatedMinutesRemaining: WaitWindow(minMinutes: minWait, maxMinutes: maxWait),
            intakeDateIso: nil,
            intakeAgeDays: ageDays
        )
    }

    func testCrossSectionalStatsExcludesNoGoAndDischargedAndComputesExactMoments() {
        let records = [
            makeRecord(booking: "20261207001", category: .imminent, status: "Being Discharged", progress: 100, minWait: 10, maxWait: 30, ageDays: 0),
            makeRecord(booking: "20261205002", category: .activeProcessing, status: "Clearing", progress: 50, minWait: 60, maxWait: 180, ageDays: 2),
            makeRecord(booking: "20261101003", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 36),
            makeRecord(booking: "20250604160", category: .noGoHold, status: "NO GO - Other Case", progress: 0, minWait: 0, maxWait: 0, ageDays: 550),
            makeRecord(booking: "20261207099", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0)
        ]

        let result = engine.recordAndCompute(currentRecords: records, existingObservations: [:], nowMs: 1_700_000_000_000)
        let st = result.statistics

        XCTAssertEqual(st.totalBoardCount, 5)
        XCTAssertEqual(st.imminentCount, 1)
        XCTAssertEqual(st.activeProcessingCount, 2)
        XCTAssertEqual(st.totalActivelyReleasingCount, 3)
        XCTAssertEqual(st.noGoHoldCount, 1)
        XCTAssertEqual(st.dischargedOnBoardCount, 1)

        XCTAssertEqual(st.meanEstimatedWaitMin, 116.666, accuracy: 0.01)
        XCTAssertEqual(st.medianEstimatedWaitMin, 120.0, accuracy: 0.001)
        XCTAssertEqual(st.iqrLowMin, 70)
        XCTAssertEqual(st.iqrHighMin, 165)
        XCTAssertGreaterThan(st.stdDevEstimatedWaitMin, 70.0)
        XCTAssertEqual(st.noGoHoldRatePercent, 25)
        XCTAssertEqual(st.sameDayCount, 1)
        XCTAssertEqual(st.sameDayPercent, 33)
        XCTAssertEqual(st.recent1To7DaysCount, 1)
        XCTAssertEqual(st.longTermOver7DaysCount, 1)
    }

    func testLongitudinalTrackingComputesEmpiricalMeanCi95ImminentToExitAndTransitions() {
        let t0: Int64 = 1_700_000_000_000
        let t45m = t0 + 45 * 60_000
        let t60m = t0 + 60 * 60_000
        let t90m = t0 + 90 * 60_000

        let poll1 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261207001", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261207002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261207003", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0)
            ],
            existingObservations: [:],
            nowMs: t0
        )
        XCTAssertTrue(poll1.transitions.isEmpty)
        XCTAssertEqual(poll1.statistics.observedCompletedCount, 0)

        let poll2 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261207001", category: .imminent, status: "Being Discharged", progress: 100, minWait: 5, maxWait: 30, ageDays: 0),
                makeRecord(booking: "20261207002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261207003", category: .noGoHold, status: "NO GO - Other Case", progress: 0, minWait: 0, maxWait: 0, ageDays: 0)
            ],
            existingObservations: poll1.updatedObservations,
            nowMs: t45m,
            existingQueueHistory: poll1.updatedQueueHistory
        )
        XCTAssertEqual(poll2.transitions.count, 2)

        let poll3 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261207001", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0),
                makeRecord(booking: "20261207002", category: .imminent, status: "Being Discharged", progress: 100, minWait: 5, maxWait: 30, ageDays: 0),
                makeRecord(booking: "20261207003", category: .noGoHold, status: "NO GO - Other Case", progress: 0, minWait: 0, maxWait: 0, ageDays: 0)
            ],
            existingObservations: poll2.updatedObservations,
            nowMs: t60m,
            existingQueueHistory: poll2.updatedQueueHistory
        )
        XCTAssertEqual(poll3.statistics.observedCompletedCount, 1)
        XCTAssertEqual(poll3.statistics.observedMeanDurationMin ?? 0, 60.0, accuracy: 0.01)
        XCTAssertNil(poll3.statistics.observedCi95HalfWidthMin)
        XCTAssertEqual(poll3.statistics.observedImminentToExitMeanMin ?? 0, 15.0, accuracy: 0.01)
        XCTAssertEqual(poll3.statistics.releasesLastHour, 1)
        XCTAssertEqual(poll3.statistics.estimatedClearanceHours ?? -1, 1.0, accuracy: 0.01)

        let poll4 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261207001", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0),
                makeRecord(booking: "20261207002", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0),
                makeRecord(booking: "20261207003", category: .noGoHold, status: "NO GO - Other Case", progress: 0, minWait: 0, maxWait: 0, ageDays: 0)
            ],
            existingObservations: poll3.updatedObservations,
            nowMs: t90m,
            existingQueueHistory: poll3.updatedQueueHistory
        )
        XCTAssertEqual(poll4.statistics.observedCompletedCount, 2)
        XCTAssertEqual(poll4.statistics.observedMeanDurationMin ?? 0, 75.0, accuracy: 0.01)
        XCTAssertNotNil(poll4.statistics.observedCi95HalfWidthMin)
        XCTAssertEqual(poll4.statistics.observedImminentToExitMeanMin ?? 0, 22.5, accuracy: 0.01)
        XCTAssertEqual(poll4.statistics.estimatedClearanceHours ?? -1, 0.0, accuracy: 0.001)
    }

    func testQueueLengthTimeSeriesComputesMeanMedianPeakDeltaTrendAndDeduplicatesRapidPolls() {
        let t0: Int64 = 1_700_000_000_000
        let t15m = t0 + 15 * 60_000
        let t30m = t0 + 30 * 60_000
        let t30m10s = t30m + 10_000

        func activeList(_ count: Int) -> [DetaineeRecord] {
            (1...count).map { i in
                makeRecord(
                    booking: String(format: "20261207%03d", i),
                    category: .activeProcessing,
                    status: "Reviewing for Discharge",
                    progress: 0,
                    minWait: 120,
                    maxWait: 300,
                    ageDays: 0
                )
            }
        }

        let r1 = engine.recordAndCompute(currentRecords: activeList(10), existingObservations: [:], nowMs: t0)
        XCTAssertEqual(r1.statistics.queueLengthStats.sampleCount, 1)
        XCTAssertEqual(r1.statistics.queueLengthStats.meanLength, 10.0, accuracy: 0.001)
        XCTAssertNil(r1.statistics.queueLengthStats.deltaFromPrevious)

        let r2 = engine.recordAndCompute(
            currentRecords: activeList(8),
            existingObservations: r1.updatedObservations,
            nowMs: t15m,
            existingQueueHistory: r1.updatedQueueHistory
        )
        XCTAssertEqual(r2.statistics.queueLengthStats.deltaFromPrevious, -2)

        let r3 = engine.recordAndCompute(
            currentRecords: activeList(6),
            existingObservations: r2.updatedObservations,
            nowMs: t30m,
            existingQueueHistory: r2.updatedQueueHistory
        )
        let r4 = engine.recordAndCompute(
            currentRecords: activeList(6),
            existingObservations: r3.updatedObservations,
            nowMs: t30m10s,
            existingQueueHistory: r3.updatedQueueHistory
        )

        let ql = r4.statistics.queueLengthStats
        XCTAssertEqual(ql.sampleCount, 3)
        XCTAssertEqual(ql.currentLength, 6)
        XCTAssertEqual(ql.meanLength, 8.0, accuracy: 0.001)
        XCTAssertEqual(ql.medianLength, 8.0, accuracy: 0.001)
        XCTAssertEqual(ql.minLength, 6)
        XCTAssertEqual(ql.maxLength, 10)
        XCTAssertEqual(ql.deltaFromPrevious, -2)
        XCTAssertNotNil(ql.trendPerHour)
        XCTAssertLessThan(ql.trendPerHour ?? 0, -7.0)
    }

    func testPruningEvictsStaleObservations() {
        let nowMs: Int64 = 1_700_000_000_000
        let oldMs = nowMs - (75 * 3_600_000)
        let stale: [String: ObservationRecord] = [
            "20261201001": ObservationRecord(
                bookingNumber: "20261201001",
                firstSeenMs: oldMs,
                firstImminentMs: nil,
                dischargedAtMs: oldMs + 3_600_000,
                lastSeenMs: oldMs,
                lastStatus: "Discharged",
                lastCategory: .discharged,
                lastProgressPercent: 100
            )
        ]
        let res = engine.recordAndCompute(currentRecords: [], existingObservations: stale, nowMs: nowMs)
        XCTAssertTrue(res.updatedObservations.isEmpty)
    }

    func testBreakAdvisorDetectsQueueClearVerifiedPauseElapsedTighteningAndStayPosted() {
        let t0: Int64 = 1_700_000_000_000
        let t20m = t0 + 20 * 60_000
        let t95m = t0 + 95 * 60_000
        let t100m = t0 + 100 * 60_000

        // 1. Cold start with 2 Reviewing + 1 pre-existing Discharged row:
        //    pre-existing Discharged row must NOT inflate releasesLastHour!
        let poll1 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261209001", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261209002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261209099", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0)
            ],
            existingObservations: [:],
            nowMs: t0
        )
        XCTAssertEqual(poll1.statistics.releasesLastHour, 0)
        XCTAssertEqual(poll1.statistics.breakAdvisory.status, .pauseRecommendedBreak)
        XCTAssertTrue(poll1.statistics.breakAdvisory.isPauseDetected)
        XCTAssertFalse(poll1.statistics.breakAdvisory.isVerifiedByShiftHistory)
        XCTAssertLessThanOrEqual(poll1.statistics.breakAdvisory.recommendedBreakMaxMinutes, 25)

        // 2. +20m with unchanged board -> verified pause
        let poll2 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261209001", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261209002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261209099", category: .discharged, status: "Discharged", progress: 100, minWait: 0, maxWait: 0, ageDays: 0)
            ],
            existingObservations: poll1.updatedObservations,
            nowMs: t20m,
            existingQueueHistory: poll1.updatedQueueHistory
        )
        let ba2 = poll2.statistics.breakAdvisory
        XCTAssertEqual(ba2.status, .pauseRecommendedBreak)
        XCTAssertTrue(ba2.isVerifiedByShiftHistory)
        XCTAssertEqual(ba2.monitoringSpanMinutes, 20)
        XCTAssertEqual(ba2.minutesSinceLastBoardActivity, 20)
        XCTAssertEqual(ba2.nearestExpectedExitMinutes, 100)
        XCTAssertEqual(ba2.recommendedBreakMaxMinutes, 45)

        // 3. +95m elapsed on same detainees -> nearest exit shrinks to 25m -> short rotation
        let poll3 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261209001", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0),
                makeRecord(booking: "20261209002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0)
            ],
            existingObservations: poll2.updatedObservations,
            nowMs: t95m,
            existingQueueHistory: poll2.updatedQueueHistory
        )
        XCTAssertEqual(poll3.statistics.breakAdvisory.status, .shortRotationOnly)
        XCTAssertEqual(poll3.statistics.breakAdvisory.nearestExpectedExitMinutes, 25)

        // 4. +100m: #001 enters Being Discharged -> stay posted
        let poll4 = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20261209001", category: .imminent, status: "Being Discharged", progress: 100, minWait: 5, maxWait: 30, ageDays: 0),
                makeRecord(booking: "20261209002", category: .activeProcessing, status: "Reviewing for Discharge", progress: 0, minWait: 120, maxWait: 300, ageDays: 0)
            ],
            existingObservations: poll3.updatedObservations,
            nowMs: t100m,
            existingQueueHistory: poll3.updatedQueueHistory
        )
        XCTAssertEqual(poll4.statistics.breakAdvisory.status, .stayPostedActiveExits)
        XCTAssertEqual(poll4.statistics.breakAdvisory.recommendedBreakMaxMinutes, 0)

        // 5. Queue Clear (only NO GO hold left) -> 30-60m extended break
        let pollClear = engine.recordAndCompute(
            currentRecords: [
                makeRecord(booking: "20250604160", category: .noGoHold, status: "NO GO - Other Case", progress: 0, minWait: 0, maxWait: 0, ageDays: 550)
            ],
            existingObservations: poll4.updatedObservations,
            nowMs: t100m + 10 * 60_000,
            existingQueueHistory: poll4.updatedQueueHistory
        )
        XCTAssertEqual(pollClear.statistics.breakAdvisory.status, .extendedBreakQueueClear)
        XCTAssertEqual(pollClear.statistics.breakAdvisory.recommendedBreakMinMinutes, 30)
        XCTAssertEqual(pollClear.statistics.breakAdvisory.recommendedBreakMaxMinutes, 60)
    }
}
