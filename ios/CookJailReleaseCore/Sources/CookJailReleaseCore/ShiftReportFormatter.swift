import Foundation

public enum ShiftReportFormatter {
    private static func makeFormatter() -> DateFormatter {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = CcsoHtmlParser.chicagoTimeZone
        df.dateFormat = "MMM d, h:mm a zzz"
        return df
    }

    public static func formatLocalSyncTime(epochMs: Int64) -> String {
        let date = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        return makeFormatter().string(from: date)
    }

    public static func formatShortClockTime(epochMs: Int64) -> String {
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = CcsoHtmlParser.chicagoTimeZone
        df.dateFormat = "h:mm a"
        let date = Date(timeIntervalSince1970: Double(epochMs) / 1000.0)
        return df.string(from: date)
    }

    public static func formatShiftHandoffReport(
        snapshot: QueueSnapshot,
        watchlist: [WatchlistEntry]
    ) -> String {
        let st = snapshot.statistics
        let ql = st.queueLengthStats
        let localSync = formatLocalSyncTime(epochMs: snapshot.fetchedAtMs)

        var lines: [String] = []
        lines.append("Cook County Release Shift Report (Div 5)")
        if let boardClock = snapshot.officialBoardTimestamp {
            lines.append("CCSO Board Time: \(boardClock)")
        }
        lines.append("Synced: \(localSync) (\(snapshot.totalPagesFetched) pages)")
        lines.append("")
        lines.append("QUEUE SUMMARY (\(st.totalBoardCount) total listed)")
        lines.append("- Imminent (Being Discharged): \(st.imminentCount)")
        lines.append("- Actively Reviewing/Processing: \(st.activeProcessingCount)")
        lines.append("- Blocked / NO GO Holds: \(st.noGoHoldCount)")
        lines.append("- Discharged (YES): \(st.dischargedOnBoardCount)")
        lines.append(
            String(
                format: "- Queue Length: Current %d | Mean %.1f | Range %d-%d (n=%d polls)",
                ql.currentLength,
                ql.meanLength,
                ql.minLength,
                ql.maxLength,
                ql.sampleCount
            )
        )
        lines.append("")

        if st.totalActivelyReleasingCount == 0 {
            lines.append("SHIFT STATUS: Active release queue is CLEAR right now.")
        } else {
            lines.append(
                "WAIT STATS (Active n=\(st.totalActivelyReleasingCount)): " +
                    "Mean \(Int(st.meanEstimatedWaitMin))m | " +
                    "Median \(Int(st.medianEstimatedWaitMin))m | " +
                    "IQR \(st.iqrLowMin)-\(st.iqrHighMin)m"
            )
            let eta: String
            if let hrs = st.estimatedClearanceHours {
                eta = String(format: "~%.1f hrs at current pace", hrs)
            } else {
                eta = "Paused (0 releases/hr observed)"
            }
            lines.append("PACE: \(st.releasesLastHour) releases/last 60m | Clearance ETA: \(eta)")
            lines.append(
                "COHORTS: \(st.sameDayCount) same-day (\(st.sameDayPercent)%), " +
                    "\(st.recent1To7DaysCount) recent (1-7d), \(st.longTermOver7DaysCount) long-term (>7d)"
            )
        }
        let ba = st.breakAdvisory
        lines.append("BREAK WINDOW: \(ba.headline) (\(ba.evidenceSummary))")

        let imminentBookings = snapshot.records
            .filter { $0.category == .imminent }
            .prefix(8)
        if !imminentBookings.isEmpty {
            lines.append("")
            lines.append("IMMINENT RELEASES:")
            for rec in imminentBookings {
                lines.append("  #\(rec.bookingNumber) - \(rec.dischargeStatus) (\(rec.progressPercent)%)")
            }
        }

        if !watchlist.isEmpty {
            let byBooking = Dictionary(
                snapshot.records.map { ($0.bookingNumber, $0) },
                uniquingKeysWith: { first, _ in first }
            )
            lines.append("")
            lines.append("WATCHLIST:")
            for entry in watchlist {
                let statusDesc: String
                if let rec = byBooking[entry.bookingNumber] {
                    statusDesc = "\(rec.dischargeStatus) (\(rec.progressPercent)%, Discharged=\(rec.rawDischargedFlag))"
                } else {
                    statusDesc = "Not currently listed on board"
                }
                let noteSuffix = entry.note.isEmpty ? "" : " [\(entry.note)]"
                lines.append("  #\(entry.bookingNumber): \(statusDesc)\(noteSuffix)")
            }
        }

        lines.append("")
        lines.append("Independent community tool (not affiliated with CCSO). Official board: \(DischargeRepository.officialPortalUrl)")
        return lines.joined(separator: "\n")
    }
}
