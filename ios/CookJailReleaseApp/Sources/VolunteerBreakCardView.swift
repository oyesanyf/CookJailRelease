import SwiftUI
import CookJailReleaseCore

struct VolunteerBreakCardView: View {
    let advisory: VolunteerBreakAdvisory
    let watchlistWarningBooking: String?
    let activeBreakRemainingSec: Int?
    let breakInterruptedByImminent: Bool
    let showDetailedMetrics: Bool
    let isMeshActive: Bool
    let breakPostedToMesh: Bool
    let activeBreakReturnTimeLabel: String?
    let palette: StatusPalette
    let onStartBreak: (Int) -> Void
    let onEndBreak: () -> Void
    @State private var metricsExpanded = false

    private var isOnBreak: Bool { activeBreakRemainingSec != nil }

    private var cardStyle: (bg: Color, fg: Color, badge: String) {
        if breakInterruptedByImminent {
            return (palette.noGoBg, palette.noGoFg, "RETURN TO DIV 5")
        }
        if isOnBreak {
            return (palette.dischargedBg, palette.dischargedFg, "ON BREAK")
        }
        switch advisory.status {
        case .extendedBreakQueueClear:
            return (palette.dischargedBg, palette.dischargedFg, "QUEUE CLEAR")
        case .pauseRecommendedBreak:
            return (palette.dischargedBg, palette.dischargedFg, "DISCHARGE PAUSE")
        case .shortRotationOnly:
            return (palette.cardBg, palette.accentAmber, "SHORT ROTATION")
        case .stayPostedActiveExits:
            return (palette.cardBg, palette.imminentFg, "STAY POSTED")
        }
    }

    var body: some View {
        let style = cardStyle
        let highlighted = breakInterruptedByImminent || isOnBreak || advisory.isPauseDetected

        VStack(alignment: .leading, spacing: 10) {
            HStack {
                HStack(spacing: 8) {
                    Image(systemName: breakInterruptedByImminent ? "exclamationmark.triangle.fill" : (isOnBreak ? "timer" : "cup.and.saucer.fill"))
                        .foregroundColor(style.fg)
                    Text(showDetailedMetrics ? "Volunteer Break & Activity" : "Volunteer Break Window")
                        .font(.headline.bold())
                        .foregroundColor(style.fg)
                }
                Spacer()
                Text(style.badge)
                    .font(.caption2.bold())
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(style.fg.opacity(0.16))
                    .foregroundColor(style.fg)
                    .cornerRadius(8)
            }

            if breakInterruptedByImminent {
                Text("Imminent release posted — wrap up your break and return to Division 5.")
                    .font(.subheadline.bold())
                    .foregroundColor(style.fg)
                Text(advisory.guidance)
                    .font(.caption)
                    .foregroundColor(style.fg.opacity(0.92))
                Button("Dismiss / I'm Back at Division 5", action: onEndBreak)
                    .buttonStyle(.borderedProminent)
                    .tint(style.fg)
                    .frame(maxWidth: .infinity)
            } else if let remaining = activeBreakRemainingSec {
                Text(String(format: "Break Timer: %d:%02d remaining", remaining / 60, remaining % 60))
                    .font(.title3.bold())
                    .foregroundColor(style.fg)
                Text("Shift Mode (3-min auto-refresh) and Imminent Release alerts are active. If anyone enters Being Discharged early, we'll alert you right away.")
                    .font(.caption)
                    .foregroundColor(style.fg.opacity(0.9))
                Text(advisory.evidenceSummary)
                    .font(.caption2)
                    .foregroundColor(style.fg.opacity(0.8))
                Text(activeBreakMeshNote)
                    .font(.caption2)
                    .foregroundColor(style.fg.opacity(0.85))
                Button("End Break / I'm Back", action: onEndBreak)
                    .buttonStyle(.bordered)
                    .tint(style.fg)
                    .frame(maxWidth: .infinity)
            } else {
                Text(advisory.headline)
                    .font(.subheadline.bold())
                    .foregroundColor(advisory.isPauseDetected ? style.fg : .primary)
                Text(advisory.guidance)
                    .font(.caption)
                    .foregroundColor(advisory.isPauseDetected ? style.fg.opacity(0.9) : .secondary)
                Text(advisory.evidenceSummary)
                    .font(.caption2)
                    .foregroundColor(advisory.isPauseDetected ? style.fg.opacity(0.82) : .secondary)

                if advisory.status == .pauseRecommendedBreak {
                    Text(
                        advisory.isVerifiedByShiftHistory
                            ? "Verified by \(advisory.monitoringSpanMinutes)m of live shift tracking"
                            : "Initial board snapshot — verifying pause over next 15 min of polling"
                    )
                    .font(.caption2.weight(.semibold))
                    .foregroundColor(style.fg.opacity(0.85))
                }

                if let watchId = watchlistWarningBooking, advisory.recommendedBreakMaxMinutes > 0 {
                    Text("Watchlist heads-up: pinned booking #\(watchId) is active and advancing — keep notifications on before stepping away.")
                        .font(.caption2)
                        .foregroundColor(palette.noGoFg)
                        .padding(8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(palette.noGoBg)
                        .cornerRadius(8)
                }

                if advisory.recommendedBreakMaxMinutes >= 10 && (advisory.isPauseDetected || showDetailedMetrics) {
                    let options = quickBreakOptions(
                        minMin: advisory.recommendedBreakMinMinutes,
                        maxMin: advisory.recommendedBreakMaxMinutes
                    )
                    if !options.isEmpty {
                        HStack(spacing: 8) {
                            ForEach(Array(options.enumerated()), id: \.offset) { idx, mins in
                                if idx == 0 && advisory.isPauseDetected {
                                    Button {
                                        onStartBreak(mins)
                                    } label: {
                                        Label("Start \(mins)m Break", systemImage: "timer")
                                            .font(.caption.bold())
                                            .frame(maxWidth: .infinity)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .tint(style.fg)
                                } else {
                                    Button("\(mins)m Break") {
                                        onStartBreak(mins)
                                    }
                                    .font(.caption.bold())
                                    .buttonStyle(.bordered)
                                    .tint(style.fg)
                                    .frame(maxWidth: .infinity)
                                }
                            }
                        }
                        Text(
                            isMeshActive
                                ? "Nearby Bluetooth Chat is ON — starting a break automatically posts a coverage message to nearby volunteers."
                                : "Turn on Nearby Bluetooth Chat to automatically announce breaks to nearby volunteers."
                        )
                        .font(.caption2)
                        .foregroundColor(advisory.isPauseDetected ? style.fg.opacity(0.82) : .secondary)
                    }
                }
            }

            if showDetailedMetrics {
                Divider().overlay(style.fg.opacity(0.2))
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        metricsExpanded.toggle()
                    }
                } label: {
                    HStack {
                        Text(metricsExpanded ? "Hide Activity Details" : "Show Activity Details")
                            .font(.caption.weight(.semibold))
                            .foregroundColor(style.fg)
                        Spacer()
                        Image(systemName: "chevron.down")
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(style.fg)
                            .rotationEffect(.degrees(metricsExpanded ? 180 : 0))
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)

                if metricsExpanded {
                    metricRow(
                        "Shift Monitoring Span",
                        advisory.monitoringSpanMinutes > 0 ? "\(advisory.monitoringSpanMinutes) min" : "Initial sync",
                        fg: highlighted ? style.fg : .primary
                    )
                    metricRow(
                        "Time Since Last Observed Discharge",
                        advisory.minutesSinceLastDischarge.map { "\($0) min ago" } ?? "None observed in session",
                        fg: highlighted ? style.fg : .primary
                    )
                    metricRow(
                        "Board Quiet (No Status Changes)",
                        advisory.minutesSinceLastBoardActivity.map { "\($0) min" } ?? "Collecting history",
                        fg: highlighted ? style.fg : .primary
                    )
                    metricRow(
                        "Earliest Active Exit Estimate",
                        advisory.nearestExpectedExitMinutes.map { "≥ \($0) min (max \(advisory.highestActiveProgressPercent)% progress)" } ?? "Clear (0 active)",
                        fg: highlighted ? style.fg : .primary
                    )
                }
            }
        }
        .padding(16)
        .background(style.bg)
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(style.fg.opacity(0.45), lineWidth: highlighted ? 1.5 : 1)
        )
        .cornerRadius(14)
    }

    private func metricRow(_ label: String, _ value: String, fg: Color) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(label)
                .font(.caption)
                .foregroundColor(fg.opacity(0.78))
            Spacer()
            Text(value)
                .font(.caption.weight(.semibold))
                .foregroundColor(fg)
                .multilineTextAlignment(.trailing)
        }
    }

    private var activeBreakMeshNote: String {
        if breakPostedToMesh {
            let backSuffix = activeBreakReturnTimeLabel.map { " (back ~\($0))" } ?? ""
            return "Posted to Nearby Bluetooth Chat\(backSuffix) — ending your break will also notify teammates."
        }
        if isMeshActive {
            return "Nearby Bluetooth Chat is ON — ending your break will notify nearby volunteers."
        }
        return "Tip: Turn on Nearby Bluetooth Chat to automatically post break updates to nearby volunteers."
    }

    private func quickBreakOptions(minMin: Int, maxMin: Int) -> [Int] {
        guard maxMin >= 10 else { return [] }
        let first = min(max(minMin, 10), maxMin)
        let second = min(maxMin, 45)
        return (second - first >= 5) ? [first, second] : [first]
    }
}
