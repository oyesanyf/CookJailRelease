package org.chicago.cookjailrelease.ui

import org.chicago.cookjailrelease.analytics.QueueAnalyticsEngine
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.WatchlistEntry
import org.junit.Assert.assertTrue
import org.junit.Test

class ShiftReportFormatterTest {

    @Test
    fun formatShiftHandoffReport_containsAllOperationalSectionsAndDisclaimer() {
        val records = listOf(
            DetaineeRecord(
                bookingNumber = "20261207095",
                progressPercent = 100,
                dischargeStatus = "Being Discharged",
                rawDischargedFlag = "NO",
                category = DischargeCategory.IMMINENT,
                boardPage = 1,
                boardRowOnPage = 1,
                priorityRank = 1,
                estimatedMinutesRemaining = 5..30,
                intakeDateIso = "2026-12-07",
                intakeAgeDays = 0
            ),
            DetaineeRecord(
                bookingNumber = "20250604160",
                progressPercent = 0,
                dischargeStatus = "NO GO - Other Case",
                rawDischargedFlag = "NO",
                category = DischargeCategory.NO_GO_HOLD,
                boardPage = 10,
                boardRowOnPage = 4,
                priorityRank = null,
                estimatedMinutesRemaining = 0..0,
                intakeDateIso = "2025-06-04",
                intakeAgeDays = 551
            )
        )
        val computed = QueueAnalyticsEngine().recordAndCompute(records, emptyMap(), 1_765_154_520_000L)
        val snap = QueueSnapshot(
            records = records,
            statistics = computed.statistics,
            officialBoardTimestamp = "Monday, December 7, 2026 6:42 PM",
            fetchedAtMs = 1_765_154_520_000L,
            totalPagesFetched = 10,
            syncDurationMs = 820L
        )
        val watchlist = listOf(
            WatchlistEntry("20261207095", "Family waiting at Div 5"),
            WatchlistEntry("20260610163", "Checking bond")
        )

        val report = ShiftReportFormatter.formatShiftHandoffReport(snap, watchlist)

        assertTrue(report.contains("Imminent (Being Discharged): 1"))
        assertTrue(report.contains("Blocked / NO GO Holds: 1"))
        assertTrue(report.contains("Queue Length: Current 1 | Mean 1.0"))
        assertTrue(report.contains("#20261207095"))
        assertTrue(report.contains("Family waiting at Div 5"))
        assertTrue(report.contains("#20260610163: Not currently listed"))
        assertTrue(report.contains("not affiliated with CCSO"))
        assertTrue(report.contains("https://iic.ccsheriff.org/DetaineeDischarge"))
    }
}
