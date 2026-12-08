import XCTest
@testable import CookJailReleaseCore

final class ShiftReportFormatterTests: XCTestCase {
    func testFormatShiftHandoffReportContainsAllOperationalSectionsAndDisclaimer() {
        let records = [
            DetaineeRecord(
                bookingNumber: "20261207095",
                progressPercent: 100,
                dischargeStatus: "Being Discharged",
                rawDischargedFlag: "NO",
                category: .imminent,
                boardPage: 1,
                boardRowOnPage: 1,
                priorityRank: 1,
                estimatedMinutesRemaining: WaitWindow(minMinutes: 5, maxMinutes: 30),
                intakeDateIso: "2026-12-07",
                intakeAgeDays: 0
            ),
            DetaineeRecord(
                bookingNumber: "20250604160",
                progressPercent: 0,
                dischargeStatus: "NO GO - Other Case",
                rawDischargedFlag: "NO",
                category: .noGoHold,
                boardPage: 10,
                boardRowOnPage: 4,
                priorityRank: nil,
                estimatedMinutesRemaining: WaitWindow(minMinutes: 0, maxMinutes: 0),
                intakeDateIso: "2025-06-04",
                intakeAgeDays: 551
            )
        ]

        let computed = QueueAnalyticsEngine().recordAndCompute(
            currentRecords: records,
            existingObservations: [:],
            nowMs: 1_765_154_520_000
        )
        let snap = QueueSnapshot(
            records: records,
            statistics: computed.statistics,
            officialBoardTimestamp: "Monday, December 7, 2026 6:42 PM",
            fetchedAtMs: 1_765_154_520_000,
            totalPagesFetched: 10,
            syncDurationMs: 780
        )
        let watchlist = [
            WatchlistEntry(bookingNumber: "20261207095", note: "Family waiting at Div 5"),
            WatchlistEntry(bookingNumber: "20260610163", note: "Checking bond")
        ]

        let report = ShiftReportFormatter.formatShiftHandoffReport(snapshot: snap, watchlist: watchlist)

        XCTAssertTrue(report.contains("Imminent (Being Discharged): 1"))
        XCTAssertTrue(report.contains("Blocked / NO GO Holds: 1"))
        XCTAssertTrue(report.contains("Queue Length: Current 1 | Mean 1.0"))
        XCTAssertTrue(report.contains("#20261207095"))
        XCTAssertTrue(report.contains("Family waiting at Div 5"))
        XCTAssertTrue(report.contains("#20260610163: Not currently listed"))
        XCTAssertTrue(report.contains("not affiliated with CCSO"))
        XCTAssertTrue(report.contains("https://iic.ccsheriff.org/DetaineeDischarge"))
    }
}
