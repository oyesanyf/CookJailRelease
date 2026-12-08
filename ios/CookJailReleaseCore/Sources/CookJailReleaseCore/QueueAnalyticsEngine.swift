import Foundation

public struct AnalyticsComputationResult: Equatable, Sendable {
    public let updatedObservations: [String: ObservationRecord]
    public let updatedQueueHistory: [QueueSample]
    public let statistics: QueueStatistics
    public let transitions: [BookingTransition]

    public init(
        updatedObservations: [String: ObservationRecord],
        updatedQueueHistory: [QueueSample],
        statistics: QueueStatistics,
        transitions: [BookingTransition]
    ) {
        self.updatedObservations = updatedObservations
        self.updatedQueueHistory = updatedQueueHistory
        self.statistics = statistics
        self.transitions = transitions
    }
}

public struct QueueAnalyticsEngine: Sendable {
    public let retentionHours: Int64
    public let minSampleSpacingMs: Int64
    public let maxStoredSamples: Int

    public init(
        retentionHours: Int64 = 72,
        minSampleSpacingMs: Int64 = 30_000,
        maxStoredSamples: Int = 2000
    ) {
        self.retentionHours = retentionHours
        self.minSampleSpacingMs = minSampleSpacingMs
        self.maxStoredSamples = maxStoredSamples
    }

    public func recordAndCompute(
        currentRecords: [DetaineeRecord],
        existingObservations: [String: ObservationRecord],
        nowMs: Int64,
        existingQueueHistory: [QueueSample] = []
    ) -> AnalyticsComputationResult {
        var updatedMap = existingObservations
        var transitions: [BookingTransition] = []
        let hasPriorHistory = !existingObservations.isEmpty

        for rec in currentRecords {
            if let existing = updatedMap[rec.bookingNumber] {
                let resolvedImminentMs: Int64?
                if let prevImminent = existing.firstImminentMs {
                    resolvedImminentMs = prevImminent
                } else if rec.category == .imminent {
                    resolvedImminentMs = nowMs
                } else {
                    resolvedImminentMs = nil
                }

                let resolvedDischargedMs: Int64?
                if let prevDischarged = existing.dischargedAtMs {
                    resolvedDischargedMs = prevDischarged
                } else if rec.isDischarged {
                    resolvedDischargedMs = nowMs
                } else {
                    resolvedDischargedMs = nil
                }

                if existing.lastCategory != rec.category ||
                    existing.lastStatus.caseInsensitiveCompare(rec.dischargeStatus) != .orderedSame {
                    transitions.append(
                        BookingTransition(
                            bookingNumber: rec.bookingNumber,
                            previousCategory: existing.lastCategory,
                            newCategory: rec.category,
                            previousStatus: existing.lastStatus,
                            newStatus: rec.dischargeStatus,
                            progressPercent: rec.progressPercent
                        )
                    )
                }

                updatedMap[rec.bookingNumber] = ObservationRecord(
                    bookingNumber: rec.bookingNumber,
                    firstSeenMs: existing.firstSeenMs,
                    firstImminentMs: resolvedImminentMs,
                    dischargedAtMs: resolvedDischargedMs,
                    lastSeenMs: nowMs,
                    lastStatus: rec.dischargeStatus,
                    lastCategory: rec.category,
                    lastProgressPercent: rec.progressPercent
                )
            } else {
                updatedMap[rec.bookingNumber] = ObservationRecord(
                    bookingNumber: rec.bookingNumber,
                    firstSeenMs: nowMs,
                    firstImminentMs: rec.category == .imminent ? nowMs : nil,
                    dischargedAtMs: rec.isDischarged ? nowMs : nil,
                    lastSeenMs: nowMs,
                    lastStatus: rec.dischargeStatus,
                    lastCategory: rec.category,
                    lastProgressPercent: rec.progressPercent
                )
                if hasPriorHistory {
                    transitions.append(
                        BookingTransition(
                            bookingNumber: rec.bookingNumber,
                            previousCategory: nil,
                            newCategory: rec.category,
                            previousStatus: nil,
                            newStatus: rec.dischargeStatus,
                            progressPercent: rec.progressPercent
                        )
                    )
                }
            }
        }

        // Prune observations older than retention window
        let cutoffMs = nowMs - (retentionHours * 3_600_000)
        let prunedMap = updatedMap.filter { $0.value.lastSeenMs >= cutoffMs }

        // 1. Live category counts
        let imminentRecords = currentRecords.filter { $0.category == .imminent }
        let activeProcessingRecords = currentRecords.filter { $0.category == .activeProcessing }
        let activelyReleasing = currentRecords.filter { $0.isActivelyReleasing }
        let noGoHoldRecords = currentRecords.filter { $0.isNoGoHold }
        let dischargedRecords = currentRecords.filter { $0.isDischarged }

        // 2. Cross-sectional wait estimates across actively releasing detainees only
        let activeMidpoints = activelyReleasing.map { $0.estimatedMinutesRemaining.midpoint }.sorted()
        let meanEst = activeMidpoints.isEmpty ? 0.0 : activeMidpoints.reduce(0.0, +) / Double(activeMidpoints.count)
        let medianEst = percentile(sortedValues: activeMidpoints, p: 50.0)
        let p25 = Int(percentile(sortedValues: activeMidpoints, p: 25.0).rounded())
        let p75 = Int(percentile(sortedValues: activeMidpoints, p: 75.0).rounded())
        let stdDevEst = populationStdDev(values: activeMidpoints, mean: meanEst)

        // 3. Empirical observed turnaround times (for bookings observed before discharge)
        let completedDurationsMin: [Double] = prunedMap.values.compactMap { obs in
            guard let dischargedAt = obs.dischargedAtMs, dischargedAt > obs.firstSeenMs else {
                return nil
            }
            return Double(dischargedAt - obs.firstSeenMs) / 60_000.0
        }.sorted()

        let obsMean = completedDurationsMin.isEmpty
            ? nil
            : completedDurationsMin.reduce(0.0, +) / Double(completedDurationsMin.count)
        let obsMedian = completedDurationsMin.isEmpty
            ? nil
            : percentile(sortedValues: completedDurationsMin, p: 50.0)
        let obsMin = completedDurationsMin.first.map { Int($0.rounded()) }
        let obsMax = completedDurationsMin.last.map { Int($0.rounded()) }
        let obsCi95 = computeCi95HalfWidth(values: completedDurationsMin)

        // 4. Imminent -> Exit empirical durations
        let imminentToExitMin: [Double] = prunedMap.values.compactMap { obs in
            guard let immAt = obs.firstImminentMs,
                  let disAt = obs.dischargedAtMs,
                  disAt > immAt else {
                return nil
            }
            return Double(disAt - immAt) / 60_000.0
        }
        let imminentToExitMean = imminentToExitMin.isEmpty
            ? nil
            : imminentToExitMin.reduce(0.0, +) / Double(imminentToExitMin.count)

        // 5. Rolling 60m & 3h discharge throughput and queue clearance ETA
        let oneHourAgoMs = nowMs - 3_600_000
        let threeHoursAgoMs = nowMs - (3 * 3_600_000)

        let releasesLastHour = prunedMap.values.filter { obs in
            guard let d = obs.dischargedAtMs else { return false }
            return d >= oneHourAgoMs
        }.count

        let releasesLast3Hours = prunedMap.values.filter { obs in
            guard let d = obs.dischargedAtMs else { return false }
            return d >= threeHoursAgoMs
        }.count

        let effectiveHourlyRate: Double?
        if releasesLastHour > 0 {
            effectiveHourlyRate = Double(releasesLastHour)
        } else if releasesLast3Hours > 0 {
            effectiveHourlyRate = Double(releasesLast3Hours) / 3.0
        } else {
            effectiveHourlyRate = nil
        }

        let clearanceHours: Double?
        if activelyReleasing.isEmpty {
            clearanceHours = 0.0
        } else if let rate = effectiveHourlyRate, rate > 0 {
            clearanceHours = Double(activelyReleasing.count) / rate
        } else {
            clearanceHours = nil
        }

        let nonDischargedCount = activelyReleasing.count + noGoHoldRecords.count
        let noGoHoldRatePct = nonDischargedCount == 0
            ? 0
            : Int(((Double(noGoHoldRecords.count) / Double(nonDischargedCount)) * 100.0).rounded())

        // 6. Intake cohort breakdown (actively releasing detainees)
        var sameDayCount = 0
        var recent1To7Count = 0
        var longTermCount = 0
        var unknownDateCount = 0
        for rec in activelyReleasing {
            if let age = rec.intakeAgeDays {
                if age == 0 {
                    sameDayCount += 1
                } else if (1...7).contains(age) {
                    recent1To7Count += 1
                } else {
                    longTermCount += 1
                }
            } else {
                unknownDateCount += 1
            }
        }
        let sameDayPct = activelyReleasing.isEmpty
            ? 0
            : Int(((Double(sameDayCount) / Double(activelyReleasing.count)) * 100.0).rounded())

        // 7. Stage breakdown sorted descending by count
        let activeStages = groupStages(records: activelyReleasing)
        let allStages = groupStages(records: currentRecords)

        // 8. Longitudinal queue length time-series statistics
        let currentSample = QueueSample(
            timestampMs: nowMs,
            activeQueueLength: activelyReleasing.count,
            imminentCount: imminentRecords.count,
            noGoHoldCount: noGoHoldRecords.count,
            dischargedCount: dischargedRecords.count,
            meanEstimatedWaitMin: meanEst
        )

        var prunedHistory = existingQueueHistory
            .filter { $0.timestampMs >= cutoffMs }
            .sorted { $0.timestampMs < $1.timestampMs }

        if let last = prunedHistory.last, nowMs - last.timestampMs < minSampleSpacingMs {
            prunedHistory[prunedHistory.count - 1] = currentSample
        } else {
            prunedHistory.append(currentSample)
        }

        if prunedHistory.count > maxStoredSamples {
            prunedHistory = Array(prunedHistory.suffix(maxStoredSamples))
        }

        let queueLengthStats = computeQueueLengthStats(samples: prunedHistory)

        let stats = QueueStatistics(
            totalBoardCount: currentRecords.count,
            imminentCount: imminentRecords.count,
            activeProcessingCount: activeProcessingRecords.count,
            totalActivelyReleasingCount: activelyReleasing.count,
            noGoHoldCount: noGoHoldRecords.count,
            dischargedOnBoardCount: dischargedRecords.count,
            queueLengthStats: queueLengthStats,
            meanEstimatedWaitMin: meanEst,
            medianEstimatedWaitMin: medianEst,
            iqrLowMin: p25,
            iqrHighMin: p75,
            stdDevEstimatedWaitMin: stdDevEst,
            observedCompletedCount: completedDurationsMin.count,
            observedMeanDurationMin: obsMean,
            observedMedianDurationMin: obsMedian,
            observedMinDurationMin: obsMin,
            observedMaxDurationMin: obsMax,
            observedCi95HalfWidthMin: obsCi95,
            observedImminentToExitCount: imminentToExitMin.count,
            observedImminentToExitMeanMin: imminentToExitMean,
            releasesLastHour: releasesLastHour,
            releasesLast3Hours: releasesLast3Hours,
            estimatedClearanceHours: clearanceHours,
            noGoHoldRatePercent: noGoHoldRatePct,
            sameDayCount: sameDayCount,
            sameDayPercent: sameDayPct,
            recent1To7DaysCount: recent1To7Count,
            longTermOver7DaysCount: longTermCount,
            unknownIntakeDateCount: unknownDateCount,
            activeStageBreakdown: activeStages,
            allStageBreakdown: allStages
        )

        return AnalyticsComputationResult(
            updatedObservations: prunedMap,
            updatedQueueHistory: prunedHistory,
            statistics: stats,
            transitions: transitions
        )
    }

    private func computeQueueLengthStats(samples: [QueueSample]) -> QueueLengthStats {
        guard let current = samples.last else {
            return QueueLengthStats(
                sampleCount: 0,
                currentLength: 0,
                meanLength: 0.0,
                medianLength: 0.0,
                minLength: 0,
                maxLength: 0,
                stdDevLength: 0.0,
                deltaFromPrevious: nil,
                trendPerHour: nil,
                recentSamples: []
            )
        }

        let lengthsDouble = samples.map { Double($0.activeQueueLength) }.sorted()
        let meanLen = lengthsDouble.reduce(0.0, +) / Double(lengthsDouble.count)
        let medianLen = percentile(sortedValues: lengthsDouble, p: 50.0)
        let minLen = samples.map { $0.activeQueueLength }.min() ?? current.activeQueueLength
        let maxLen = samples.map { $0.activeQueueLength }.max() ?? current.activeQueueLength
        let stdDevLen = populationStdDev(values: lengthsDouble, mean: meanLen)

        let delta: Int? = samples.count >= 2
            ? current.activeQueueLength - samples[samples.count - 2].activeQueueLength
            : nil

        let oneHourAgo = current.timestampMs - 3_600_000
        let baseline = samples.first(where: { $0.timestampMs >= oneHourAgo }) ?? samples[0]
        let elapsedMs = current.timestampMs - baseline.timestampMs
        let trendPerHour: Double?
        if elapsedMs >= 120_000 {
            let deltaLen = Double(current.activeQueueLength - baseline.activeQueueLength)
            trendPerHour = deltaLen / (Double(elapsedMs) / 3_600_000.0)
        } else {
            trendPerHour = nil
        }

        return QueueLengthStats(
            sampleCount: samples.count,
            currentLength: current.activeQueueLength,
            meanLength: meanLen,
            medianLength: medianLen,
            minLength: minLen,
            maxLength: maxLen,
            stdDevLength: stdDevLen,
            deltaFromPrevious: delta,
            trendPerHour: trendPerHour,
            recentSamples: Array(samples.suffix(48))
        )
    }

    private func groupStages(records: [DetaineeRecord]) -> [StageCount] {
        var counts: [String: Int] = [:]
        for rec in records {
            let key = rec.dischargeStatus.trimmingCharacters(in: .whitespacesAndNewlines)
            let label = key.isEmpty ? "Unspecified" : key
            counts[label, default: 0] += 1
        }
        return counts
            .map { StageCount(stage: $0.key, count: $0.value) }
            .sorted { lhs, rhs in
                if lhs.count != rhs.count { return lhs.count > rhs.count }
                return lhs.stage < rhs.stage
            }
    }

    func percentile(sortedValues: [Double], p: Double) -> Double {
        guard !sortedValues.isEmpty else { return 0.0 }
        if sortedValues.count == 1 { return sortedValues[0] }
        let clampedP = min(max(p, 0.0), 100.0)
        let rank = (clampedP / 100.0) * Double(sortedValues.count - 1)
        let lower = Int(rank)
        let upper = min(lower + 1, sortedValues.count - 1)
        let weight = rank - Double(lower)
        return sortedValues[lower] * (1.0 - weight) + sortedValues[upper] * weight
    }

    private func populationStdDev(values: [Double], mean: Double) -> Double {
        guard values.count >= 2 else { return 0.0 }
        let variance = values.reduce(0.0) { acc, v in
            let d = v - mean
            return acc + d * d
        } / Double(values.count)
        return sqrt(variance)
    }

    private func computeCi95HalfWidth(values: [Double]) -> Double? {
        let n = values.count
        guard n >= 2 else { return nil }
        let mean = values.reduce(0.0, +) / Double(n)
        let sampleVariance = values.reduce(0.0) { acc, v in
            let d = v - mean
            return acc + d * d
        } / Double(n - 1)
        let sampleStdDev = sqrt(sampleVariance)
        return studentTCritical95(df: n - 1) * (sampleStdDev / sqrt(Double(n)))
    }

    private func studentTCritical95(df: Int) -> Double {
        switch df {
        case 1: return 12.706
        case 2: return 4.303
        case 3: return 3.182
        case 4: return 2.776
        case 5: return 2.571
        case 6: return 2.447
        case 7: return 2.365
        case 8: return 2.306
        case 9: return 2.262
        case 10: return 2.228
        case 11: return 2.201
        case 12: return 2.179
        case 13: return 2.160
        case 14: return 2.145
        case 15: return 2.131
        case 16: return 2.120
        case 17: return 2.110
        case 18: return 2.101
        case 19: return 2.093
        case 20: return 2.086
        case 21...25: return 2.069
        case 26...30: return 2.048
        default: return 1.960
        }
    }
}
