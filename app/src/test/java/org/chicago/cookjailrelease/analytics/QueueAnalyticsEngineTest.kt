package org.chicago.cookjailrelease.analytics

import org.chicago.cookjailrelease.model.BreakWindowStatus
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.ObservationRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueAnalyticsEngineTest {

    private val engine = QueueAnalyticsEngine(retentionHours = 72L)

    private fun makeRecord(
        booking: String,
        category: DischargeCategory,
        status: String,
        progress: Int,
        waitRange: IntRange,
        ageDays: Int?
    ): DetaineeRecord = DetaineeRecord(
        bookingNumber = booking,
        progressPercent = progress,
        dischargeStatus = status,
        rawDischargedFlag = if (category == DischargeCategory.DISCHARGED) "YES" else "NO",
        category = category,
        boardPage = 1,
        boardRowOnPage = 1,
        priorityRank = if (category == DischargeCategory.IMMINENT || category == DischargeCategory.ACTIVE_PROCESSING) 1 else null,
        estimatedMinutesRemaining = waitRange,
        intakeDateIso = null,
        intakeAgeDays = ageDays
    )

    @Test
    fun crossSectionalStats_excludesNoGoAndDischarged_andComputesExactMoments() {
        val records = listOf(
            // Midpoint = 20
            makeRecord("20261207001", DischargeCategory.IMMINENT, "Being Discharged", 100, 10..30, 0),
            // Midpoint = 120
            makeRecord("20261205002", DischargeCategory.ACTIVE_PROCESSING, "Clearing", 50, 60..180, 2),
            // Midpoint = 210
            makeRecord("20261101003", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 36),
            // Excluded from wait stats
            makeRecord("20250604160", DischargeCategory.NO_GO_HOLD, "NO GO - Other Case", 0, 0..0, 550),
            makeRecord("20261207099", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0)
        )

        val result = engine.recordAndCompute(records, emptyMap(), nowMs = 1_700_000_000_000L)
        val st = result.statistics

        assertEquals(5, st.totalBoardCount)
        assertEquals(1, st.imminentCount)
        assertEquals(2, st.activeProcessingCount)
        assertEquals(3, st.totalActivelyReleasingCount)
        assertEquals(1, st.noGoHoldCount)
        assertEquals(1, st.dischargedOnBoardCount)

        // Mean of [20, 120, 210] = 350 / 3 = 116.666...
        assertEquals(116.666, st.meanEstimatedWaitMin, 0.01)
        // Median of [20, 120, 210] = 120
        assertEquals(120.0, st.medianEstimatedWaitMin, 0.001)
        // IQR: P25 = 70, P75 = 165
        assertEquals(70 to 165, st.iqrWaitMin)
        assertTrue(st.stdDevEstimatedWaitMin > 70.0)

        // Hold rate: 1 NO GO out of 4 non-discharged = 25%
        assertEquals(25, st.noGoHoldRatePercent)

        // Cohorts across 3 actively releasing: 1 same-day (33%), 1 recent (1-7d), 1 long-term (>7d)
        assertEquals(1, st.sameDayCount)
        assertEquals(33, st.sameDayPercent)
        assertEquals(1, st.recent1To7DaysCount)
        assertEquals(1, st.longTermOver7DaysCount)
    }

    @Test
    fun longitudinalTracking_computesEmpiricalMeanCi95_imminentToExit_andTransitions() {
        val t0 = 1_700_000_000_000L
        val t45m = t0 + 45L * 60_000L
        val t60m = t0 + 60L * 60_000L
        val t90m = t0 + 90L * 60_000L

        // Poll 1: Two detainees start in Reviewing
        val poll1 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261207001", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261207002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261207003", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0)
            ),
            existingObservations = emptyMap(),
            nowMs = t0
        )
        assertTrue(poll1.transitions.isEmpty()) // No transitions emitted on cold start
        assertEquals(0, poll1.statistics.observedCompletedCount)

        // Poll 2 (+45m): #001 flips to Being Discharged, #003 hits NO GO
        val poll2 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261207001", DischargeCategory.IMMINENT, "Being Discharged", 100, 5..30, 0),
                makeRecord("20261207002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261207003", DischargeCategory.NO_GO_HOLD, "NO GO - Other Case", 0, 0..0, 0)
            ),
            existingObservations = poll1.updatedObservations,
            nowMs = t45m
        )
        assertEquals(2, poll2.transitions.size)
        assertTrue(poll2.transitions.any { it.bookingNumber == "20261207001" && it.newCategory == DischargeCategory.IMMINENT })
        assertTrue(poll2.transitions.any { it.bookingNumber == "20261207003" && it.newCategory == DischargeCategory.NO_GO_HOLD })

        // Poll 3 (+60m): #001 flips to Discharged (60m total, 15m from imminent -> exit)
        val poll3 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261207001", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0),
                makeRecord("20261207002", DischargeCategory.IMMINENT, "Being Discharged", 100, 5..30, 0),
                makeRecord("20261207003", DischargeCategory.NO_GO_HOLD, "NO GO - Other Case", 0, 0..0, 0)
            ),
            existingObservations = poll2.updatedObservations,
            nowMs = t60m
        )
        assertEquals(1, poll3.statistics.observedCompletedCount)
        assertEquals(60.0, poll3.statistics.observedMeanDurationMin!!, 0.01)
        assertNull(poll3.statistics.observedCi95HalfWidthMin) // Requires n >= 2
        assertEquals(15.0, poll3.statistics.observedImminentToExitMeanMin!!, 0.01)
        assertEquals(1, poll3.statistics.releasesLastHour)
        // 1 active remaining / 1 release per hour = 1.0 hr ETA
        assertEquals(1.0, poll3.statistics.estimatedClearanceHours!!, 0.01)

        // Poll 4 (+90m): #002 flips to Discharged (90m total, 30m from imminent -> exit)
        val poll4 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261207001", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0),
                makeRecord("20261207002", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0),
                makeRecord("20261207003", DischargeCategory.NO_GO_HOLD, "NO GO - Other Case", 0, 0..0, 0)
            ),
            existingObservations = poll3.updatedObservations,
            nowMs = t90m
        )
        assertEquals(2, poll4.statistics.observedCompletedCount)
        assertEquals(75.0, poll4.statistics.observedMeanDurationMin!!, 0.01)
        assertEquals(75.0, poll4.statistics.observedMedianDurationMin!!, 0.01)
        assertEquals(60, poll4.statistics.observedMinDurationMin)
        assertEquals(90, poll4.statistics.observedMaxDurationMin)
        assertNotNull(poll4.statistics.observedCi95HalfWidthMin)
        assertEquals(22.5, poll4.statistics.observedImminentToExitMeanMin!!, 0.01)
        // 0 active releasing (only NO GO + Discharged left) => clearance ETA = 0.0
        assertEquals(0, poll4.statistics.totalActivelyReleasingCount)
        assertEquals(0.0, poll4.statistics.estimatedClearanceHours!!, 0.001)
    }

    @Test
    fun pruning_evictsObservationsOlderThanRetentionWindow() {
        val nowMs = 1_700_000_000_000L
        val oldMs = nowMs - (75L * 3_600_000L) // 75 hours ago (> 72h retention)
        val stale = mapOf(
            "20261201001" to ObservationRecord(
                bookingNumber = "20261201001",
                firstSeenMs = oldMs,
                firstImminentMs = null,
                dischargedAtMs = oldMs + 3_600_000L,
                lastSeenMs = oldMs,
                lastStatus = "Discharged",
                lastCategory = DischargeCategory.DISCHARGED,
                lastProgressPercent = 100
            )
        )
        val res = engine.recordAndCompute(emptyList(), stale, nowMs)
        assertTrue(res.updatedObservations.isEmpty())
    }

    @Test
    fun queueLengthTimeSeries_computesMeanMedianPeakDeltaTrend_andDeduplicatesRapidPolls() {
        val t0 = 1_700_000_000_000L
        val t15m = t0 + 15L * 60_000L
        val t30m = t0 + 30L * 60_000L
        val t30m10s = t30m + 10_000L // Within 30s -> should overwrite latest sample, not double-count

        fun activeList(n: Int) = (1..n).map { i ->
            makeRecord("20261207%03d".format(i), DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0)
        }

        val r1 = engine.recordAndCompute(activeList(10), emptyMap(), t0, emptyList())
        assertEquals(1, r1.statistics.queueLengthStats.sampleCount)
        assertEquals(10.0, r1.statistics.queueLengthStats.meanLength, 0.001)
        assertNull(r1.statistics.queueLengthStats.deltaFromPrevious)

        val r2 = engine.recordAndCompute(activeList(8), r1.updatedObservations, t15m, r1.updatedQueueHistory)
        assertEquals(2, r2.statistics.queueLengthStats.sampleCount)
        assertEquals(9.0, r2.statistics.queueLengthStats.meanLength, 0.001)
        assertEquals(-2, r2.statistics.queueLengthStats.deltaFromPrevious)

        val r3 = engine.recordAndCompute(activeList(6), r2.updatedObservations, t30m, r2.updatedQueueHistory)
        val r4 = engine.recordAndCompute(activeList(6), r3.updatedObservations, t30m10s, r3.updatedQueueHistory)
        val ql = r4.statistics.queueLengthStats

        // 3 distinct polls [10, 8, 6] (4th poll 10s later replaced 3rd in-place)
        assertEquals(3, ql.sampleCount)
        assertEquals(6, ql.currentLength)
        assertEquals(8.0, ql.meanLength, 0.001)
        assertEquals(8.0, ql.medianLength, 0.001)
        assertEquals(6, ql.minLength)
        assertEquals(10, ql.maxLength)
        assertEquals(-2, ql.deltaFromPrevious)
        // Dropped 4 people over 30m10s (~ -7.95 people/hr)
        assertNotNull(ql.trendPerHour)
        assertTrue(ql.trendPerHour!! < -7.0)
    }

    @Test
    fun breakAdvisor_detectsQueueClear_verifiedPause_elapsedWaitTightening_andStayPosted() {
        val t0 = 1_700_000_000_000L
        val t20m = t0 + 20L * 60_000L
        val t95m = t0 + 95L * 60_000L
        val t100m = t0 + 100L * 60_000L

        // 1. Poll 1 (cold start): 2 early-stage Reviewing detainees + 1 pre-existing Discharged row
        //    Already-discharged row on cold start must NOT inflate releasesLastHour!
        val poll1 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261209001", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261209002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261209099", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0)
            ),
            existingObservations = emptyMap(),
            nowMs = t0
        )
        assertEquals(0, poll1.statistics.releasesLastHour)
        assertEquals(BreakWindowStatus.PAUSE_RECOMMENDED_BREAK, poll1.statistics.breakAdvisory.status)
        assertTrue(poll1.statistics.breakAdvisory.isPauseDetected)
        assertEquals(false, poll1.statistics.breakAdvisory.isVerifiedByShiftHistory)
        assertTrue(poll1.statistics.breakAdvisory.recommendedBreakMaxMinutes <= 25)

        // 2. Poll 2 (+20m, same unchanged board): confirmed pause with verified shift history
        val poll2 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261209001", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261209002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261209099", DischargeCategory.DISCHARGED, "Discharged", 100, 0..0, 0)
            ),
            existingObservations = poll1.updatedObservations,
            nowMs = t20m,
            existingQueueHistory = poll1.updatedQueueHistory
        )
        val ba2 = poll2.statistics.breakAdvisory
        assertEquals(BreakWindowStatus.PAUSE_RECOMMENDED_BREAK, ba2.status)
        assertTrue(ba2.isVerifiedByShiftHistory)
        assertEquals(20, ba2.monitoringSpanMinutes)
        assertEquals(20, ba2.minutesSinceLastBoardActivity)
        assertEquals(100, ba2.nearestExpectedExitMinutes) // 120 - 20m elapsed
        assertEquals(45, ba2.recommendedBreakMaxMinutes)

        // 3. Poll 3 (+95m elapsed on same Reviewing detainees): adjusted remaining drops to 25m -> SHORT_ROTATION_ONLY
        val poll3 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261209001", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0),
                makeRecord("20261209002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0)
            ),
            existingObservations = poll2.updatedObservations,
            nowMs = t95m,
            existingQueueHistory = poll2.updatedQueueHistory
        )
        val ba3 = poll3.statistics.breakAdvisory
        assertEquals(BreakWindowStatus.SHORT_ROTATION_ONLY, ba3.status)
        assertEquals(25, ba3.nearestExpectedExitMinutes)

        // 4. Poll 4 (+100m): #001 flips to Being Discharged -> STAY_POSTED_ACTIVE_EXITS immediately
        val poll4 = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20261209001", DischargeCategory.IMMINENT, "Being Discharged", 100, 5..30, 0),
                makeRecord("20261209002", DischargeCategory.ACTIVE_PROCESSING, "Reviewing for Discharge", 0, 120..300, 0)
            ),
            existingObservations = poll3.updatedObservations,
            nowMs = t100m,
            existingQueueHistory = poll3.updatedQueueHistory
        )
        assertEquals(BreakWindowStatus.STAY_POSTED_ACTIVE_EXITS, poll4.statistics.breakAdvisory.status)
        assertEquals(0, poll4.statistics.breakAdvisory.recommendedBreakMaxMinutes)

        // 5. Queue Clear (only NO GO hold left) -> EXTENDED_BREAK_QUEUE_CLEAR (30-60 min)
        val pollClear = engine.recordAndCompute(
            currentRecords = listOf(
                makeRecord("20250604160", DischargeCategory.NO_GO_HOLD, "NO GO - Other Case", 0, 0..0, 550)
            ),
            existingObservations = poll4.updatedObservations,
            nowMs = t100m + 10L * 60_000L,
            existingQueueHistory = poll4.updatedQueueHistory
        )
        assertEquals(BreakWindowStatus.EXTENDED_BREAK_QUEUE_CLEAR, pollClear.statistics.breakAdvisory.status)
        assertEquals(30, pollClear.statistics.breakAdvisory.recommendedBreakMinMinutes)
        assertEquals(60, pollClear.statistics.breakAdvisory.recommendedBreakMaxMinutes)
    }
}
