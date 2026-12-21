import SwiftUI
import Charts
import CookJailReleaseCore

struct StatisticsView: View {
    @ObservedObject var viewModel: DischargeViewModel
    @Environment(\.colorScheme) private var colorScheme
    @State private var expandTrend = false
    @State private var expandWait = false
    @State private var expandPace = false
    @State private var expandEmpirical = false
    @State private var expandStages = false
    @State private var expandCohorts = false

    private var palette: StatusPalette { StatusPalette.forColorScheme(colorScheme) }
    private var anyCollapsed: Bool {
        !expandTrend || !expandWait || !expandPace || !expandEmpirical || !expandStages || !expandCohorts
    }

    var body: some View {
        Group {
            if let snapshot = viewModel.snapshot {
                let stats = snapshot.statistics
                let warningWatchBooking = snapshot.records.first(where: { rec in
                    viewModel.watchedBookingNumbers.contains(rec.bookingNumber) &&
                        rec.isActivelyReleasing &&
                        (rec.category == .imminent || rec.progressPercent >= 50)
                })?.bookingNumber
                ScrollView {
                    VStack(spacing: 12) {
                        VolunteerBreakCardView(
                            advisory: stats.breakAdvisory,
                            watchlistWarningBooking: warningWatchBooking,
                            activeBreakRemainingSec: viewModel.activeBreakRemainingSec,
                            breakInterruptedByImminent: viewModel.breakInterruptedByImminent,
                            showDetailedMetrics: true,
                            isMeshActive: viewModel.meshState.transportState == .active,
                            breakPostedToMesh: viewModel.breakPostedToMesh,
                            activeBreakReturnTimeLabel: viewModel.activeBreakReturnTimeLabel,
                            palette: palette,
                            onStartBreak: { mins in viewModel.startVolunteerBreak(minutes: mins) },
                            onEndBreak: { viewModel.endVolunteerBreak() }
                        )
                        ExpandCollapseAllRow(
                            label: "Analytics • Tap any card to expand",
                            anyCollapsed: anyCollapsed
                        ) { expandAll in
                            expandTrend = expandAll
                            expandWait = expandAll
                            expandPace = expandAll
                            expandEmpirical = expandAll
                            expandStages = expandAll
                            expandCohorts = expandAll
                        }
                        queueLengthTrendCard(ql: stats.queueLengthStats)
                        waitEstimatesCard(stats: stats)
                        paceAndClearanceCard(stats: stats)
                        empiricalTurnaroundCard(stats: stats)
                        stageBreakdownCard(stats: stats)
                        cohortAgeCard(stats: stats)

                        ShareLink(item: viewModel.buildShiftReportText()) {
                            Label("Share Shift Handoff Report (iMessage / Signal / SMS)", systemImage: "square.and.arrow.up")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 6)
                        }
                        .buttonStyle(.borderedProminent)
                        .padding(.bottom, 12)
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 12)
                }
                .background(palette.canvasBg.ignoresSafeArea())
            } else {
                VStack(spacing: 10) {
                    Image(systemName: "chart.bar.xaxis")
                        .font(.largeTitle)
                        .foregroundColor(.secondary)
                    Text("Statistics will populate after the first live sync.")
                        .foregroundColor(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(palette.canvasBg.ignoresSafeArea())
            }
        }
    }

    private func queueLengthTrendCard(ql: QueueLengthStats) -> some View {
        let badge: (label: String, bg: Color, fg: Color)? = ql.deltaFromPrevious.map { delta in
            if delta < 0 { return ("↓ \(delta)", palette.imminentBg, palette.imminentFg) }
            if delta > 0 { return ("↑ +\(delta)", palette.noGoBg, palette.noGoFg) }
            return ("Steady", palette.cardAltBg, .secondary)
        }
        return CollapsibleSectionCard(
            title: "Queue Length & Shift Trend",
            summary: String(format: "Now %d • Avg %.1f • Peak %d", ql.currentLength, ql.meanLength, ql.maxLength),
            isExpanded: $expandTrend,
            backgroundColor: palette.cardBg,
            borderColor: palette.border,
            badgeText: badge?.label,
            badgeBg: badge?.bg,
            badgeFg: badge?.fg
        ) {
            if ql.recentSamples.count >= 2 {
                Chart {
                    ForEach(Array(ql.recentSamples.enumerated()), id: \.offset) { idx, sample in
                        AreaMark(
                            x: .value("Poll", idx),
                            y: .value("Active Queue", sample.activeQueueLength)
                        )
                        .foregroundStyle(
                            LinearGradient(
                                colors: [palette.accentSky.opacity(0.32), palette.accentSky.opacity(0.02)],
                                startPoint: .top,
                                endPoint: .bottom
                            )
                        )
                        LineMark(
                            x: .value("Poll", idx),
                            y: .value("Active Queue", sample.activeQueueLength)
                        )
                        .foregroundStyle(palette.accentSky)
                        .lineStyle(StrokeStyle(lineWidth: 2.5, lineCap: .round))
                    }
                    RuleMark(y: .value("Mean", ql.meanLength))
                        .foregroundStyle(palette.accentAmber)
                        .lineStyle(StrokeStyle(lineWidth: 1.5, dash: [5, 4]))
                }
                .chartXAxis(.hidden)
                .frame(height: 115)

                HStack {
                    Text("Min \(ql.minLength)")
                        .font(.caption2)
                        .foregroundColor(.secondary)
                    Spacer()
                    Text(String(format: "Dashed = Mean (%.1f)", ql.meanLength))
                        .font(.caption2)
                        .foregroundColor(palette.accentAmber)
                    Spacer()
                    Text("Peak \(ql.maxLength)")
                        .font(.caption2)
                        .foregroundColor(.secondary)
                }
            } else {
                Text("Recording sample #\(ql.sampleCount). Keep Shift Mode enabled or refresh over time to plot the live queue length curve.")
                    .font(.caption)
                    .foregroundColor(.secondary)
            }

            Divider()
            statRow("Current Active Queue Length", "\(ql.currentLength) detainees")
            statRow("Mean (Average) Queue Length", String(format: "%.1f (n = %d polls)", ql.meanLength, ql.sampleCount))
            statRow("Median Queue Length (50th %)", String(format: "%.1f", ql.medianLength))
            statRow("Min – Peak Range (SD)", String(format: "%d–%d (±%.1f)", ql.minLength, ql.maxLength, ql.stdDevLength))
            statRow("Net Queue Trend", formatTrend(ql.trendPerHour))
        }
    }

    private func waitEstimatesCard(stats: QueueStatistics) -> some View {
        let holdLabel = stats.noGoHoldCount == 1 ? "1 NO GO hold" : "\(stats.noGoHoldCount) NO GO holds"
        return CollapsibleSectionCard(
            title: "Cross-Sectional Wait Estimates",
            summary: "Mean \(Int(stats.meanEstimatedWaitMin))m • Median \(Int(stats.medianEstimatedWaitMin))m • IQR \(stats.iqrLowMin)–\(stats.iqrHighMin)m",
            isExpanded: $expandWait,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            Text("Computed strictly across \(stats.totalActivelyReleasingCount) actively releasing detainees (\(holdLabel) and \(stats.dischargedOnBoardCount) discharged excluded).")
                .font(.caption)
                .foregroundColor(.secondary)
            statRow("Mean Est. Wait", String(format: "%d min (%.1f hrs)", Int(stats.meanEstimatedWaitMin), stats.meanEstimatedWaitMin / 60.0))
            statRow("Median Wait (50th %)", "\(Int(stats.medianEstimatedWaitMin)) min")
            statRow("Typical Spread (IQR 25–75%)", "\(stats.iqrLowMin)–\(stats.iqrHighMin) min")
            statRow("Std. Deviation (SD)", "±\(Int(stats.stdDevEstimatedWaitMin)) min")
        }
    }

    private func paceAndClearanceCard(stats: QueueStatistics) -> some View {
        let etaShort: String
        let etaText: String
        if stats.totalActivelyReleasingCount == 0 {
            etaShort = "Clear"
            etaText = "Clear now (0 active)"
        } else if let hrs = stats.estimatedClearanceHours {
            etaShort = String(format: "~%.1fh ETA", hrs)
            etaText = String(format: "~%.1f hrs at current pace", hrs)
        } else {
            etaShort = "Paused"
            etaText = "Paused (0/hr observed)"
        }

        return CollapsibleSectionCard(
            title: "Release Pace & Queue Clearance",
            summary: "\(stats.releasesLastHour)/hr • \(etaShort) • \(stats.noGoHoldRatePercent)% NO GO",
            isExpanded: $expandPace,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            statRow("Releases Observed (Last 60m)", "\(stats.releasesLastHour) discharged")
            statRow("Releases Observed (Last 3h)", "\(stats.releasesLast3Hours) discharged")
            statRow("Est. Queue Clearance (ETA)", etaText)
            statRow("NO GO / Hold Rate", "\(stats.noGoHoldRatePercent)% (\(stats.noGoHoldCount) of \(stats.totalActivelyReleasingCount + stats.noGoHoldCount) non-discharged)")
        }
    }

    private func empiricalTurnaroundCard(stats: QueueStatistics) -> some View {
        let empSummary: String
        if stats.observedCompletedCount > 0, let obsMean = stats.observedMeanDurationMin {
            empSummary = "n = \(stats.observedCompletedCount) • Observed mean \(Int(obsMean))m"
        } else {
            empSummary = "Tracking \(viewModel.trackedObservationsCount) booking(s) on-device"
        }
        return CollapsibleSectionCard(
            title: "Observed Shift Turnaround (72h)",
            summary: empSummary,
            isExpanded: $expandEmpirical,
            backgroundColor: palette.cardAltBg,
            borderColor: palette.border
        ) {
            if stats.observedCompletedCount > 0,
               let obsMean = stats.observedMeanDurationMin,
               let obsMedian = stats.observedMedianDurationMin {
                let ciSuffix = stats.observedCi95HalfWidthMin.map { String(format: " (±%.0f min 95%% CI)", $0) } ?? ""
                statRow("Tracked Completions", "n = \(stats.observedCompletedCount)")
                statRow("Observed Mean Duration", "\(Int(obsMean)) min\(ciSuffix)")
                statRow("Observed Median Duration", "\(Int(obsMedian)) min")
                statRow("Observed Min – Max Range", "\(stats.observedMinDurationMin ?? 0)–\(stats.observedMaxDurationMin ?? 0) min")
                if stats.observedImminentToExitCount > 0, let immMean = stats.observedImminentToExitMeanMin {
                    Divider()
                    statRow("Being Discharged -> Exit Mean", "\(Int(immMean)) min (n = \(stats.observedImminentToExitCount))")
                }
            } else {
                Text("Tracking \(viewModel.trackedObservationsCount) booking number(s) locally. Keep Shift Mode (3-min auto-refresh) enabled so the app timestamps each booking from first-seen to YES discharge and calculates real empirical turnaround times.")
                    .font(.caption)
                    .foregroundColor(.secondary)
            }
        }
    }

    private func stageBreakdownCard(stats: QueueStatistics) -> some View {
        let denom = Double(max(stats.totalBoardCount, 1))
        let topSummary: String
        if let top = stats.allStageBreakdown.first {
            topSummary = "Top: \(top.stage) (\(top.count)) • \(stats.allStageBreakdown.count) stage(s)"
        } else {
            topSummary = "No entries on board"
        }
        return CollapsibleSectionCard(
            title: "Board Stage Breakdown (\(stats.totalBoardCount) Total)",
            summary: topSummary,
            isExpanded: $expandStages,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            if stats.allStageBreakdown.isEmpty {
                Text("No entries on board.")
                    .font(.caption)
                    .foregroundColor(.secondary)
            } else {
                ForEach(stats.allStageBreakdown) { item in
                    let ratio = min(max(Double(item.count) / denom, 0.0), 1.0)
                    let pct = Int(ratio * 100.0)
                    let lower = item.stage.lowercased()
                    let barColor: Color = lower.hasPrefix("no go") || lower.contains("hold")
                        ? palette.noGoFg
                        : (lower.contains("being discharged")
                            ? palette.imminentFg
                            : (lower == "discharged" ? palette.dischargedFg : palette.activeFg))
                    VStack(spacing: 4) {
                        HStack {
                            Text(item.stage).font(.subheadline)
                            Spacer()
                            Text("\(item.count) (\(pct)%)")
                                .font(.caption.bold())
                                .foregroundColor(barColor)
                        }
                        ProgressView(value: ratio)
                            .tint(barColor)
                    }
                }
            }
        }
    }

    private func cohortAgeCard(stats: QueueStatistics) -> some View {
        let denom = Double(max(stats.totalActivelyReleasingCount, 1))
        return CollapsibleSectionCard(
            title: "Intake Cohort Age Breakdown",
            summary: "Same-day \(stats.sameDayCount) (\(stats.sameDayPercent)%) • 1–7d: \(stats.recent1To7DaysCount) • >7d: \(stats.longTermOver7DaysCount)",
            isExpanded: $expandCohorts,
            backgroundColor: palette.cardBg,
            borderColor: palette.border
        ) {
            Text("Parsed from Cook County YYYYMMDD booking prefixes. Long-term detainees often require additional property and warrant clearance.")
                .font(.caption)
                .foregroundColor(.secondary)
            cohortBarRow("Same-Day Intakes (0d)", count: stats.sameDayCount, denom: denom, color: palette.imminentFg)
            cohortBarRow("Recent Intakes (1–7 days)", count: stats.recent1To7DaysCount, denom: denom, color: palette.activeFg)
            cohortBarRow("Long-Term Detainees (> 7 days)", count: stats.longTermOver7DaysCount, denom: denom, color: palette.accentAmber)
        }
    }

    private func cohortBarRow(_ label: String, count: Int, denom: Double, color: Color) -> some View {
        let ratio = min(max(Double(count) / denom, 0.0), 1.0)
        return VStack(spacing: 4) {
            HStack {
                Text(label).font(.subheadline)
                Spacer()
                Text("\(count) (\(Int(ratio * 100.0))%)")
                    .font(.caption.bold())
            }
            ProgressView(value: ratio)
                .tint(color)
        }
    }

    private func statRow(_ label: String, _ value: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(label)
                .font(.subheadline)
                .foregroundColor(.secondary)
            Spacer()
            Text(value)
                .font(.subheadline.weight(.semibold))
                .multilineTextAlignment(.trailing)
        }
    }

    private func formatTrend(_ rate: Double?) -> String {
        guard let rate else { return "Collecting ≥ 2 min of shift history" }
        if rate <= -0.5 { return String(format: "Draining (%.1f/hr)", rate) }
        if rate >= 0.5 { return String(format: "Growing (+%.1f/hr)", rate) }
        return String(format: "Steady (%+.1f/hr)", abs(rate))
    }
}
