package org.chicago.cookjailrelease.ui

import org.chicago.cookjailrelease.data.DischargeRepository
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.WatchlistEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object ShiftReportFormatter {
    private val chicagoZone = ZoneId.of("America/Chicago")
    private val timeFmt = DateTimeFormatter.ofPattern("MMM d, h:mm a z", Locale.US)
    private val shortClockFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

    fun formatShortClockTime(epochMs: Long): String {
        return Instant.ofEpochMilli(epochMs).atZone(chicagoZone).format(shortClockFmt)
    }

    fun formatShiftHandoffReport(
        snapshot: QueueSnapshot,
        watchlist: List<WatchlistEntry>
    ): String {
        val st = snapshot.statistics
        val localSync = Instant.ofEpochMilli(snapshot.fetchedAtMs).atZone(chicagoZone).format(timeFmt)

        return buildString {
            appendLine("Cook County Release Shift Report (Div 5)")
            snapshot.officialBoardTimestamp?.let {
                appendLine("CCSO Board Time: $it")
            }
            appendLine("Synced: $localSync (${snapshot.totalPagesFetched} pages)")
            appendLine()
            appendLine("QUEUE SUMMARY (${st.totalBoardCount} total listed)")
            appendLine("- Imminent (Being Discharged): ${st.imminentCount}")
            appendLine("- Actively Reviewing/Processing: ${st.activeProcessingCount}")
            appendLine("- Blocked / NO GO Holds: ${st.noGoHoldCount}")
            appendLine("- Discharged (YES): ${st.dischargedOnBoardCount}")
            val ql = st.queueLengthStats
            appendLine(
                "- Queue Length: Current ${ql.currentLength} | Mean ${String.format(Locale.US, "%.1f", ql.meanLength)} | " +
                    "Range ${ql.minLength}-${ql.maxLength} (n=${ql.sampleCount} polls)"
            )
            appendLine()

            if (st.totalActivelyReleasingCount == 0) {
                appendLine("SHIFT STATUS: Active release queue is CLEAR right now.")
            } else {
                appendLine(
                    "WAIT STATS (Active n=${st.totalActivelyReleasingCount}): " +
                        "Mean ${st.meanEstimatedWaitMin.toInt()}m | " +
                        "Median ${st.medianEstimatedWaitMin.toInt()}m | " +
                        "IQR ${st.iqrWaitMin.first}-${st.iqrWaitMin.second}m"
                )
                val eta = when {
                    st.estimatedClearanceHours == null -> "Paused (0 releases/hr observed)"
                    else -> String.format(Locale.US, "~%.1f hrs at current pace", st.estimatedClearanceHours)
                }
                appendLine("PACE: ${st.releasesLastHour} releases/last 60m | Clearance ETA: $eta")
                appendLine(
                    "COHORTS: ${st.sameDayCount} same-day (${st.sameDayPercent}%), " +
                        "${st.recent1To7DaysCount} recent (1-7d), ${st.longTermOver7DaysCount} long-term (>7d)"
                )
            }
            val ba = st.breakAdvisory
            appendLine("BREAK WINDOW: ${ba.headline} (${ba.evidenceSummary})")

            val imminentBookings = snapshot.records
                .filter { it.category == DischargeCategory.IMMINENT }
                .take(8)
            if (imminentBookings.isNotEmpty()) {
                appendLine()
                appendLine("IMMINENT RELEASES:")
                imminentBookings.forEach { rec ->
                    appendLine("  #${rec.bookingNumber} - ${rec.dischargeStatus} (${rec.progressPercent}%)")
                }
            }

            if (watchlist.isNotEmpty()) {
                val byBooking = snapshot.records.associateBy { it.bookingNumber }
                appendLine()
                appendLine("WATCHLIST:")
                watchlist.forEach { entry ->
                    val rec = byBooking[entry.bookingNumber]
                    val statusDesc = if (rec != null) {
                        "${rec.dischargeStatus} (${rec.progressPercent}%, Discharged=${rec.rawDischargedFlag})"
                    } else {
                        "Not currently listed on board"
                    }
                    val noteSuffix = if (entry.note.isNotBlank()) " [${entry.note}]" else ""
                    appendLine("  #${entry.bookingNumber}: $statusDesc$noteSuffix")
                }
            }

            appendLine()
            append("Independent community tool (not affiliated with CCSO). Official board: ${DischargeRepository.OFFICIAL_PORTAL_URL}")
        }
    }

    fun formatLocalSyncTime(epochMs: Long): String {
        return Instant.ofEpochMilli(epochMs).atZone(chicagoZone).format(timeFmt)
    }
}
