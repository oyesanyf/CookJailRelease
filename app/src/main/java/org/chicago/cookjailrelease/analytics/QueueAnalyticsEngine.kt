package org.chicago.cookjailrelease.analytics

import org.chicago.cookjailrelease.model.BookingTransition
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.ObservationRecord
import org.chicago.cookjailrelease.model.QueueLengthStats
import org.chicago.cookjailrelease.model.QueueSample
import org.chicago.cookjailrelease.model.QueueStatistics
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
                updatedMap[rec.bookingNumber] = ObservationRecord(
                    bookingNumber = rec.bookingNumber,
                    firstSeenMs = nowMs,
                    firstImminentMs = if (rec.category == DischargeCategory.IMMINENT) nowMs else null,
                    dischargedAtMs = if (rec.isDischarged) nowMs else null,
                    lastSeenMs = nowMs,
                    lastStatus = rec.dischargeStatus,
                    lastCategory = rec.category,
                    lastProgressPercent = rec.progressPercent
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
                    rec.isDischarged -> nowMs
                    else -> null
                }

                if (existing.lastCategory != rec.category ||
                    !existing.lastStatus.equals(rec.dischargeStatus, ignoreCase = true)
                ) {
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
                    lastProgressPercent = rec.progressPercent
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
            allStageBreakdown = allStages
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
