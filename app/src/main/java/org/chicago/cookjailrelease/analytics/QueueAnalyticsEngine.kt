package org.chicago.cookjailrelease.analytics

import org.chicago.cookjailrelease.model.BookingTransition
import org.chicago.cookjailrelease.model.BreakWindowStatus
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.ObservationRecord
import org.chicago.cookjailrelease.model.QueueLengthStats
import org.chicago.cookjailrelease.model.QueueSample
import org.chicago.cookjailrelease.model.QueueStatistics
import org.chicago.cookjailrelease.model.VolunteerBreakAdvisory
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class AnalyticsComputationResult(
    val updatedObservations: Map<String, ObservationRecord>,
    val updatedQueueHistory: List<QueueSample>,
    val statistics: QueueStatistics,
    val transitions: List<BookingTransition>
)

class QueueAnalyticsEngine(
    private val retentionHours: Long = 72L,
    private val minSampleSpacingMs: Long = 30_000L,
    private val maxStoredSamples: Int = 2000
) {
    fun recordAndCompute(
        currentRecords: List<DetaineeRecord>,
        existingObservations: Map<String, ObservationRecord>,
        nowMs: Long,
        existingQueueHistory: List<QueueSample> = emptyList()
    ): AnalyticsComputationResult {
        val updatedMap = existingObservations.toMutableMap()
        val transitions = mutableListOf<BookingTransition>()
        val hasPriorHistory = existingObservations.isNotEmpty()

        for (rec in currentRecords) {
            val existing = updatedMap[rec.bookingNumber]
            if (existing == null) {
                // On cold start (!hasPriorHistory), rows already marked Discharged may have left hours ago;
                // only timestamp newly observed discharges once live monitoring has started.
                val initialDischargedAt = if (rec.isDischarged && hasPriorHistory) nowMs else null
                updatedMap[rec.bookingNumber] = ObservationRecord(
                    bookingNumber = rec.bookingNumber,
                    firstSeenMs = nowMs,
                    firstImminentMs = if (rec.category == DischargeCategory.IMMINENT) nowMs else null,
                    dischargedAtMs = initialDischargedAt,
                    lastSeenMs = nowMs,
                    lastStatus = rec.dischargeStatus,
                    lastCategory = rec.category,
                    lastProgressPercent = rec.progressPercent,
                    lastTransitionMs = nowMs
                )
                if (hasPriorHistory) {
                    transitions.add(
                        BookingTransition(
                            bookingNumber = rec.bookingNumber,
                            previousCategory = null,
                            newCategory = rec.category,
                            previousStatus = null,
                            newStatus = rec.dischargeStatus,
                            progressPercent = rec.progressPercent
                        )
                    )
                }
            } else {
                val resolvedImminentMs = when {
                    existing.firstImminentMs != null -> existing.firstImminentMs
                    rec.category == DischargeCategory.IMMINENT -> nowMs
                    else -> null
                }
                val resolvedDischargedMs = when {
                    existing.dischargedAtMs != null -> existing.dischargedAtMs
                    rec.isDischarged && existing.lastCategory != DischargeCategory.DISCHARGED -> nowMs
                    else -> null
                }

                val statusOrCategoryChanged = existing.lastCategory != rec.category ||
                    !existing.lastStatus.equals(rec.dischargeStatus, ignoreCase = true)
                val progressChanged = existing.lastProgressPercent != rec.progressPercent

                if (statusOrCategoryChanged) {
                    transitions.add(
                        BookingTransition(
                            bookingNumber = rec.bookingNumber,
                            previousCategory = existing.lastCategory,
                            newCategory = rec.category,
                            previousStatus = existing.lastStatus,
                            newStatus = rec.dischargeStatus,
                            progressPercent = rec.progressPercent
                        )
                    )
                }

                updatedMap[rec.bookingNumber] = existing.copy(
                    firstImminentMs = resolvedImminentMs,
                    dischargedAtMs = resolvedDischargedMs,
                    lastSeenMs = nowMs,
                    lastStatus = rec.dischargeStatus,
                    lastCategory = rec.category,
                    lastProgressPercent = rec.progressPercent,
                    lastTransitionMs = if (statusOrCategoryChanged || progressChanged) nowMs else existing.lastTransitionMs
                )
            }
        }

        // Prune records older than retention window to keep storage compact
        val cutoffMs = nowMs - (retentionHours * 3_600_000L)
        val prunedMap = updatedMap.filterValues { it.lastSeenMs >= cutoffMs }

        // 1. Live category counts
        val imminentRecords = currentRecords.filter { it.category == DischargeCategory.IMMINENT }
        val activeProcessingRecords = currentRecords.filter { it.category == DischargeCategory.ACTIVE_PROCESSING }
        val activelyReleasing = currentRecords.filter { it.isActivelyReleasing }
        val noGoHoldRecords = currentRecords.filter { it.isNoGoHold }
        val dischargedRecords = currentRecords.filter { it.isDischarged }

        // 2. Cross-sectional wait estimates strictly over actively releasing detainees
        val activeMidpoints = activelyReleasing
            .map { (it.estimatedMinutesRemaining.first + it.estimatedMinutesRemaining.last) / 2.0 }
            .sorted()

        val meanEst = if (activeMidpoints.isEmpty()) 0.0 else activeMidpoints.average()
        val medianEst = percentile(activeMidpoints, 50.0)
        val p25 = percentile(activeMidpoints, 25.0).roundToInt()
        val p75 = percentile(activeMidpoints, 75.0).roundToInt()
        val stdDevEst = populationStdDev(activeMidpoints, meanEst)

        // 3. Empirical observed turnaround times (only detainees first observed BEFORE discharge)
        val completedDurationsMin = prunedMap.values.mapNotNull { obs ->
            val dischargedAt = obs.dischargedAtMs
            if (dischargedAt != null && dischargedAt > obs.firstSeenMs) {
                (dischargedAt - obs.firstSeenMs) / 60_000.0
            } else {
                null
            }
        }.sorted()

        val obsMean = if (completedDurationsMin.isEmpty()) null else completedDurationsMin.average()
        val obsMedian = if (completedDurationsMin.isEmpty()) null else percentile(completedDurationsMin, 50.0)
        val obsMin = completedDurationsMin.firstOrNull()?.roundToInt()
        val obsMax = completedDurationsMin.lastOrNull()?.roundToInt()
        val obsCi95 = computeCi95HalfWidth(completedDurationsMin)

        // 4. Empirical Imminent -> Discharged exit times
        val imminentToExitMin = prunedMap.values.mapNotNull { obs ->
            val imminentAt = obs.firstImminentMs
            val dischargedAt = obs.dischargedAtMs
            if (imminentAt != null && dischargedAt != null && dischargedAt > imminentAt) {
                (dischargedAt - imminentAt) / 60_000.0
            } else {
                null
            }
        }
        val imminentToExitMean = if (imminentToExitMin.isEmpty()) null else imminentToExitMin.average()

        // 5. Rolling 60-minute and 3-hour discharge throughput & queue clearance ETA
        val oneHourAgoMs = nowMs - 3_600_000L
        val threeHoursAgoMs = nowMs - (3L * 3_600_000L)

        val releasesLastHour = prunedMap.values.count { obs ->
            val d = obs.dischargedAtMs
            d != null && d >= oneHourAgoMs
        }
        val releasesLast3Hours = prunedMap.values.count { obs ->
            val d = obs.dischargedAtMs
            d != null && d >= threeHoursAgoMs
        }

        val effectiveHourlyRate: Double? = when {
            releasesLastHour > 0 -> releasesLastHour.toDouble()
            releasesLast3Hours > 0 -> releasesLast3Hours.toDouble() / 3.0
            else -> null
        }

        val clearanceHours: Double? = when {
            activelyReleasing.isEmpty() -> 0.0
            effectiveHourlyRate != null && effectiveHourlyRate > 0.0 ->
                activelyReleasing.size.toDouble() / effectiveHourlyRate
            else -> null
        }

        val nonDischargedCount = activelyReleasing.size + noGoHoldRecords.size
        val noGoHoldRatePct = if (nonDischargedCount == 0) {
            0
        } else {
            ((noGoHoldRecords.size.toDouble() / nonDischargedCount.toDouble()) * 100.0).roundToInt()
        }

        // 6. Intake cohort age breakdown (among actively releasing detainees)
        var sameDayCount = 0
        var recent1To7Count = 0
        var longTermCount = 0
        var unknownDateCount = 0
        for (rec in activelyReleasing) {
            val age = rec.intakeAgeDays
            when {
                age == null -> unknownDateCount++
                age == 0 -> sameDayCount++
                age in 1..7 -> recent1To7Count++
                else -> longTermCount++
            }
        }
        val sameDayPct = if (activelyReleasing.isEmpty()) {
            0
        } else {
            ((sameDayCount.toDouble() / activelyReleasing.size.toDouble()) * 100.0).roundToInt()
        }

        // 7. Stage breakdown maps sorted descending by count
        val activeStages = activelyReleasing
            .groupingBy { it.dischargeStatus.ifBlank { "Unspecified" } }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }

        val allStages = currentRecords
            .groupingBy { it.dischargeStatus.ifBlank { "Unspecified" } }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .associate { it.key to it.value }

        // 8. Longitudinal queue length time-series statistics (mean/avg queue length, peak, trend)
        val currentSample = QueueSample(
            timestampMs = nowMs,
            activeQueueLength = activelyReleasing.size,
            imminentCount = imminentRecords.size,
            noGoHoldCount = noGoHoldRecords.size,
            dischargedCount = dischargedRecords.size,
            meanEstimatedWaitMin = meanEst
        )
        val prunedHistory = existingQueueHistory
            .filter { it.timestampMs >= cutoffMs }
            .sortedBy { it.timestampMs }
            .toMutableList()
        if (prunedHistory.isNotEmpty() &&
            nowMs - prunedHistory.last().timestampMs < minSampleSpacingMs
        ) {
            prunedHistory[prunedHistory.lastIndex] = currentSample
        } else {
            prunedHistory.add(currentSample)
        }
        val boundedHistory = if (prunedHistory.size > maxStoredSamples) {
            prunedHistory.takeLast(maxStoredSamples)
        } else {
            prunedHistory
        }
        val queueLengthStats = computeQueueLengthStats(boundedHistory)

        // 9. Activity-based volunteer break window advisor
        val breakAdvisory = computeVolunteerBreakAdvisory(
            imminentRecords = imminentRecords,
            activelyReleasing = activelyReleasing,
            noGoHoldCount = noGoHoldRecords.size,
            observations = prunedMap,
            queueHistory = boundedHistory,
            releasesLastHour = releasesLastHour,
            observedCompletedCount = completedDurationsMin.size,
            observedMinDurationMin = obsMin,
            nowMs = nowMs
        )

        val stats = QueueStatistics(
            totalBoardCount = currentRecords.size,
            imminentCount = imminentRecords.size,
            activeProcessingCount = activeProcessingRecords.size,
            totalActivelyReleasingCount = activelyReleasing.size,
            noGoHoldCount = noGoHoldRecords.size,
            dischargedOnBoardCount = dischargedRecords.size,
            queueLengthStats = queueLengthStats,
            meanEstimatedWaitMin = meanEst,
            medianEstimatedWaitMin = medianEst,
            iqrWaitMin = p25 to p75,
            stdDevEstimatedWaitMin = stdDevEst,
            observedCompletedCount = completedDurationsMin.size,
            observedMeanDurationMin = obsMean,
            observedMedianDurationMin = obsMedian,
            observedMinDurationMin = obsMin,
            observedMaxDurationMin = obsMax,
            observedCi95HalfWidthMin = obsCi95,
            observedImminentToExitCount = imminentToExitMin.size,
            observedImminentToExitMeanMin = imminentToExitMean,
            releasesLastHour = releasesLastHour,
            releasesLast3Hours = releasesLast3Hours,
            estimatedClearanceHours = clearanceHours,
            noGoHoldRatePercent = noGoHoldRatePct,
            sameDayCount = sameDayCount,
            sameDayPercent = sameDayPct,
            recent1To7DaysCount = recent1To7Count,
            longTermOver7DaysCount = longTermCount,
            unknownIntakeDateCount = unknownDateCount,
            activeStageBreakdown = activeStages,
            allStageBreakdown = allStages,
            breakAdvisory = breakAdvisory
        )

        return AnalyticsComputationResult(
            updatedObservations = prunedMap,
            updatedQueueHistory = boundedHistory,
            statistics = stats,
            transitions = transitions
        )
    }

    private fun computeQueueLengthStats(samples: List<QueueSample>): QueueLengthStats {
        if (samples.isEmpty()) {
            return QueueLengthStats(
                sampleCount = 0,
                currentLength = 0,
                meanLength = 0.0,
                medianLength = 0.0,
                minLength = 0,
                maxLength = 0,
                stdDevLength = 0.0,
                deltaFromPrevious = null,
                trendPerHour = null,
                recentSamples = emptyList()
            )
        }

        val lengthsDouble = samples.map { it.activeQueueLength.toDouble() }.sorted()
        val current = samples.last()
        val meanLen = lengthsDouble.average()
        val medianLen = percentile(lengthsDouble, 50.0)
        val minLen = samples.minOf { it.activeQueueLength }
        val maxLen = samples.maxOf { it.activeQueueLength }
        val stdDevLen = populationStdDev(lengthsDouble, meanLen)

        val delta = if (samples.size >= 2) {
            current.activeQueueLength - samples[samples.size - 2].activeQueueLength
        } else {
            null
        }

        // Compute hourly net change rate from earliest sample within last 60 minutes (min 2 min elapsed)
        val oneHourAgo = current.timestampMs - 3_600_000L
        val baseline = samples.firstOrNull { it.timestampMs >= oneHourAgo } ?: samples.first()
        val elapsedMs = current.timestampMs - baseline.timestampMs
        val trendPerHour = if (elapsedMs >= 120_000L) {
            val deltaLen = (current.activeQueueLength - baseline.activeQueueLength).toDouble()
            deltaLen / (elapsedMs / 3_600_000.0)
        } else {
            null
        }

        return QueueLengthStats(
            sampleCount = samples.size,
            currentLength = current.activeQueueLength,
            meanLength = meanLen,
            medianLength = medianLen,
            minLength = minLen,
            maxLength = maxLen,
            stdDevLength = stdDevLen,
            deltaFromPrevious = delta,
            trendPerHour = trendPerHour,
            recentSamples = samples.takeLast(48)
        )
    }

    private fun computeVolunteerBreakAdvisory(
        imminentRecords: List<DetaineeRecord>,
        activelyReleasing: List<DetaineeRecord>,
        noGoHoldCount: Int,
        observations: Map<String, ObservationRecord>,
        queueHistory: List<QueueSample>,
        releasesLastHour: Int,
        observedCompletedCount: Int,
        observedMinDurationMin: Int?,
        nowMs: Long
    ): VolunteerBreakAdvisory {
        // 1. Contiguous monitoring session span (ignores stale polls separated by > 45 min gaps)
        val maxSessionGapMs = 45L * 60_000L
        var sessionStartMs = queueHistory.lastOrNull()?.timestampMs ?: nowMs
        if (queueHistory.size >= 2) {
            for (i in queueHistory.lastIndex downTo 1) {
                val gap = queueHistory[i].timestampMs - queueHistory[i - 1].timestampMs
                if (gap <= maxSessionGapMs) {
                    sessionStartMs = queueHistory[i - 1].timestampMs
                } else {
                    break
                }
            }
        }
        val monitoringSpanMinutes = ((nowMs - sessionStartMs) / 60_000L).toInt().coerceAtLeast(0)

        // 2. Time since last genuinely observed discharge (within last 6 hours)
        val sixHoursAgoMs = nowMs - (6L * 3_600_000L)
        val latestDischargeMs = observations.values
            .mapNotNull { it.dischargedAtMs }
            .filter { it >= sixHoursAgoMs }
            .maxOrNull()
        val minutesSinceLastDischarge = latestDischargeMs?.let {
            ((nowMs - it) / 60_000L).toInt().coerceAtLeast(0)
        }

        // 3. Time since any real board activity in the current monitoring session
        var latestActivityMs: Long? = null
        for (obs in observations.values) {
            val d = obs.dischargedAtMs
            if (d != null && d >= sessionStartMs && (d > obs.firstSeenMs || obs.firstSeenMs > sessionStartMs)) {
                latestActivityMs = maxOf(latestActivityMs ?: d, d)
            }
            if (obs.lastTransitionMs > obs.firstSeenMs && obs.lastTransitionMs >= sessionStartMs) {
                latestActivityMs = maxOf(latestActivityMs ?: obs.lastTransitionMs, obs.lastTransitionMs)
            }
            if (obs.firstSeenMs > sessionStartMs && obs.lastCategory != DischargeCategory.NO_GO_HOLD) {
                latestActivityMs = maxOf(latestActivityMs ?: obs.firstSeenMs, obs.firstSeenMs)
            }
        }
        val minutesSinceLastBoardActivity: Int? = if (latestActivityMs != null) {
            ((nowMs - latestActivityMs) / 60_000L).toInt().coerceAtLeast(0)
        } else if (monitoringSpanMinutes > 0) {
            monitoringSpanMinutes
        } else {
            null
        }

        // 4. Elapsed-time-adjusted conservative lower bound on earliest next exit
        val highestActiveProgress = activelyReleasing.maxOfOrNull { it.progressPercent } ?: 0
        var longestActiveWaitObservedMin = 0
        val nearestExpectedExitMinutes: Int? = when {
            activelyReleasing.isEmpty() -> null
            imminentRecords.isNotEmpty() -> imminentRecords.minOf { it.estimatedMinutesRemaining.first }
            else -> {
                activelyReleasing.minOf { rec ->
                    val obs = observations[rec.bookingNumber]
                    val elapsedMin = obs?.let { ((nowMs - it.firstSeenMs) / 60_000L).toInt().coerceAtLeast(0) } ?: 0
                    if (elapsedMin > longestActiveWaitObservedMin) {
                        longestActiveWaitObservedMin = elapsedMin
                    }
                    val stageFloor = rec.estimatedMinutesRemaining.first
                    val empiricalBaseline = if (observedCompletedCount >= 2 && observedMinDurationMin != null) {
                        min(stageFloor, observedMinDurationMin.coerceAtLeast(30))
                    } else {
                        stageFloor
                    }
                    val minTransitionFloor = if (rec.progressPercent >= 50) 10 else 15
                    (empiricalBaseline - elapsedMin).coerceAtLeast(minTransitionFloor)
                }
            }
        }

        // 5. Evidence summary string (transparent, zero black-box claims)
        val quietDisplay = minutesSinceLastBoardActivity?.let { "Quiet ${it}m" } ?: "First sync"
        val dischargeDisplay = when {
            releasesLastHour > 0 -> "$releasesLastHour discharge(s) in 60m"
            minutesSinceLastDischarge != null -> "Last discharge ${minutesSinceLastDischarge}m ago"
            else -> "0 discharges in 60m"
        }

        // Case 1: Active queue completely clear (0 active releases)
        if (activelyReleasing.isEmpty()) {
            val holdNote = if (noGoHoldCount > 0) {
                " Only $noGoHoldCount NO GO hold(s) remain."
            } else {
                ""
            }
            return VolunteerBreakAdvisory(
                status = BreakWindowStatus.EXTENDED_BREAK_QUEUE_CLEAR,
                isPauseDetected = true,
                isVerifiedByShiftHistory = true,
                recommendedBreakMinMinutes = 30,
                recommendedBreakMaxMinutes = 60,
                monitoringSpanMinutes = monitoringSpanMinutes,
                minutesSinceLastDischarge = minutesSinceLastDischarge,
                minutesSinceLastBoardActivity = minutesSinceLastBoardActivity,
                nearestExpectedExitMinutes = null,
                highestActiveProgressPercent = 0,
                longestActiveWaitObservedMinutes = 0,
                headline = "Queue Clear — Good Time for a Break",
                guidance = "0 active releases are pending on the Cook County board.$holdNote Safe for a 30–60 min break or shift wrap-up; keep Shift Mode on to alert if new paperwork begins.",
                evidenceSummary = "0 imminent • 0 active • $dischargeDisplay • $quietDisplay"
            )
        }

        val nearestExit = nearestExpectedExitMinutes ?: 5

        // Case 2: Imminent releases or active detainee approaching exit threshold -> Stay Posted
        if (imminentRecords.isNotEmpty() || nearestExit < 15) {
            val guidance = if (imminentRecords.isNotEmpty()) {
                "${imminentRecords.size} detainee(s) marked Being Discharged / final stage (est. 5–30 min exit). Stay posted at Division 5 until this wave clears."
            } else {
                "An active detainee has already waited ${longestActiveWaitObservedMin}m on the board and may enter Being Discharged soon (est. ≥ ${nearestExit}m). Hold off on solo breaks."
            }
            return VolunteerBreakAdvisory(
                status = BreakWindowStatus.STAY_POSTED_ACTIVE_EXITS,
                isPauseDetected = false,
                isVerifiedByShiftHistory = true,
                recommendedBreakMinMinutes = 0,
                recommendedBreakMaxMinutes = 0,
                monitoringSpanMinutes = monitoringSpanMinutes,
                minutesSinceLastDischarge = minutesSinceLastDischarge,
                minutesSinceLastBoardActivity = minutesSinceLastBoardActivity,
                nearestExpectedExitMinutes = nearestExit,
                highestActiveProgressPercent = highestActiveProgress,
                longestActiveWaitObservedMinutes = longestActiveWaitObservedMin,
                headline = "Stay Posted — Active Exits Soon",
                guidance = guidance,
                evidenceSummary = "${imminentRecords.size} imminent • Nearest est. ≥ ${nearestExit}m • $dischargeDisplay"
            )
        }

        // Case 3: Genuine Discharge Pause (0 imminent, 0/hr releases, early-stage only, >= 35m buffer)
        if (releasesLastHour == 0 && highestActiveProgress < 50 && nearestExit >= 35) {
            val effectiveQuiet = minutesSinceLastBoardActivity ?: monitoringSpanMinutes
            val verified = monitoringSpanMinutes >= 15 && effectiveQuiet >= 15
            var safeMax = (((nearestExit - 20) / 5) * 5).coerceIn(15, 45)
            if (!verified) {
                // Be extra conservative on first launch before 15 min of live monitoring confirms the lull
                safeMax = safeMax.coerceAtMost(25)
            }
            val safeMin = ((safeMax / 2 / 5) * 5).coerceIn(10, 20).coerceAtMost(safeMax)

            val headline = if (verified) {
                "Discharge Pause — Take a $safeMin–$safeMax Min Break"
            } else {
                "Possible Pause — $safeMin–$safeMax Min Break Window"
            }
            val guidance = if (verified) {
                "0 imminent exits and 0 discharges in the last 60 min (no board movement for ${effectiveQuiet}m). Earliest active detainee is est. ≥ ${nearestExit}m away. Good window to step away if you need a break."
            } else {
                "0 imminent exits and all active detainees are early-stage ($highestActiveProgress% max progress, est. ≥ ${nearestExit}m away). Start a short break with Shift Mode on — pause confidence locks in after 15m of live polling."
            }

            return VolunteerBreakAdvisory(
                status = BreakWindowStatus.PAUSE_RECOMMENDED_BREAK,
                isPauseDetected = true,
                isVerifiedByShiftHistory = verified,
                recommendedBreakMinMinutes = safeMin,
                recommendedBreakMaxMinutes = safeMax,
                monitoringSpanMinutes = monitoringSpanMinutes,
                minutesSinceLastDischarge = minutesSinceLastDischarge,
                minutesSinceLastBoardActivity = minutesSinceLastBoardActivity,
                nearestExpectedExitMinutes = nearestExit,
                highestActiveProgressPercent = highestActiveProgress,
                longestActiveWaitObservedMinutes = longestActiveWaitObservedMin,
                headline = headline,
                guidance = guidance,
                evidenceSummary = "0 imminent • $dischargeDisplay • $quietDisplay • Earliest active est. ≥ ${nearestExit}m"
            )
        }

        // Case 4: Active flow or mid-stage progress (0 imminent, but releases moving or progress >= 50%)
        val reason = when {
            releasesLastHour > 0 -> "Discharges are moving ($releasesLastHour in last 60m)"
            highestActiveProgress >= 50 -> "Detainee(s) reached $highestActiveProgress% progress (est. ≥ ${nearestExit}m)"
            else -> "Earliest active detainee is est. ≥ ${nearestExit}m away after ${longestActiveWaitObservedMin}m waited"
        }
        return VolunteerBreakAdvisory(
            status = BreakWindowStatus.SHORT_ROTATION_ONLY,
            isPauseDetected = false,
            isVerifiedByShiftHistory = monitoringSpanMinutes >= 15,
            recommendedBreakMinMinutes = 10,
            recommendedBreakMaxMinutes = 15,
            monitoringSpanMinutes = monitoringSpanMinutes,
            minutesSinceLastDischarge = minutesSinceLastDischarge,
            minutesSinceLastBoardActivity = minutesSinceLastBoardActivity,
            nearestExpectedExitMinutes = nearestExit,
            highestActiveProgressPercent = highestActiveProgress,
            longestActiveWaitObservedMinutes = longestActiveWaitObservedMin,
            headline = "Short Tag-Team Rotation Only (10–15 Min)",
            guidance = "$reason. Rotate one volunteer at a time and keep Imminent Release alerts enabled.",
            evidenceSummary = "0 imminent • $dischargeDisplay • Max progress $highestActiveProgress% • Earliest est. ≥ ${nearestExit}m"
        )
    }

    internal fun percentile(sortedValues: List<Double>, p: Double): Double {
        if (sortedValues.isEmpty()) return 0.0
        if (sortedValues.size == 1) return sortedValues[0]
        val clampedP = p.coerceIn(0.0, 100.0)
        val rank = (clampedP / 100.0) * (sortedValues.size - 1)
        val lower = rank.toInt()
        val upper = (lower + 1).coerceAtMost(sortedValues.lastIndex)
        val weight = rank - lower
        return sortedValues[lower] * (1.0 - weight) + sortedValues[upper] * weight
    }

    private fun populationStdDev(values: List<Double>, mean: Double): Double {
        if (values.size < 2) return 0.0
        val variance = values.sumOf { (it - mean).pow(2) } / values.size
        return sqrt(variance)
    }

    private fun computeCi95HalfWidth(values: List<Double>): Double? {
        val n = values.size
        if (n < 2) return null
        val mean = values.average()
        val sampleVariance = values.sumOf { (it - mean).pow(2) } / (n - 1)
        val sampleStdDev = sqrt(sampleVariance)
        val tCrit = studentTCritical95(df = n - 1)
        return tCrit * (sampleStdDev / sqrt(n.toDouble()))
    }

    private fun studentTCritical95(df: Int): Double {
        // Two-tailed 95% (alpha = 0.05) Student-t critical values for df = 1..30
        return when (df) {
            1 -> 12.706
            2 -> 4.303
            3 -> 3.182
            4 -> 2.776
            5 -> 2.571
            6 -> 2.447
            7 -> 2.365
            8 -> 2.306
            9 -> 2.262
            10 -> 2.228
            11 -> 2.201
            12 -> 2.179
            13 -> 2.160
            14 -> 2.145
            15 -> 2.131
            16 -> 2.120
            17 -> 2.110
            18 -> 2.101
            19 -> 2.093
            20 -> 2.086
            in 21..25 -> 2.069
            in 26..30 -> 2.048
            else -> 1.960
        }
    }
}
