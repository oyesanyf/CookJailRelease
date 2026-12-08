import XCTest
@testable import CookJailReleaseCore

final class CcsoHtmlParserTests: XCTestCase {
    private let parser = CcsoHtmlParser()

    private let realisticPage1Html = """
    <!DOCTYPE html>
    <html lang="en">
    <body>
    <div class="card">
      <div class="card-header card-header-primary">
        <div class="row pt-4">
          <div class="float-left col-md-6">
            <p>Monday, December 7, 2026  &nbsp; &nbsp; 6:42 PM</p>
          </div>
        </div>
      </div>
      <div class="card-body">
        <div class="mvc-grid mvc-grid-excel-mode" data-source-url="/">
          <table class="table">
            <thead>
              <tr class="mvc-grid-headers">
                <th><span class="mvc-grid-title">Booking Number</span></th>
                <th><span class="mvc-grid-title">Progress</span></th>
                <th><span class="mvc-grid-title">Discharge Status</span></th>
                <th><span class="mvc-grid-title">Discharged</span></th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td class="bolded">20261207095</td>
                <td class="example-class bolded"><div class='progress'><div class='progress-bar bg-info' role='progressbar' aria-valuenow='75' aria-valuemin='0' aria-valuemax='100' style='width: 100%'></div></div></td>
                <td class="bolded">Being Discharged</td>
                <td class="bolded">NO</td>
              </tr>
              <tr>
                <td class="bolded">20261207058</td>
                <td class="example-class bolded"><div class='progress'><div class='progress-bar bg-info' role='progressbar' aria-valuenow='75' aria-valuemin='0' aria-valuemax='100' style='width: 0%'></div></div></td>
                <td class="bolded">Reviewing for Discharge</td>
                <td class="bolded">NO</td>
              </tr>
              <tr>
                <td class="bolded">20250604160</td>
                <td class="example-class bolded"><div class='progress'><div class='progress-bar bg-info' role='progressbar' aria-valuenow='75' aria-valuemin='0' aria-valuemax='100' style='width: 0%'></div></div></td>
                <td class="bolded">NO GO - Other Case</td>
                <td class="bolded">NO</td>
              </tr>
              <tr>
                <td class="bolded">20261207001</td>
                <td class="example-class bolded"><div class='progress'><div class='progress-bar bg-info' role='progressbar' aria-valuenow='75' aria-valuemin='0' aria-valuemax='100' style='width: 100%'></div></div></td>
                <td class="bolded">Discharged</td>
                <td class="bolded">YES</td>
              </tr>
            </tbody>
          </table>
          <div class="mvc-grid-pager" data-show-page-sizes="False">
            <button type="button" class="active" data-page="1">1</button>
            <button type="button" data-page="2">2</button>
            <button type="button" data-page="10">10</button>
            <button type="button" class="next-page-btn" data-page="2">&#8250;</button>
            <button type="button" data-page="10">&#187;</button>
          </div>
        </div>
      </div>
    </div>
    </body>
    </html>
    """

    private func chicagoDate(year: Int, month: Int, day: Int) -> Date {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = CcsoHtmlParser.chicagoTimeZone
        return cal.date(from: DateComponents(year: year, month: month, day: day, hour: 12))!
    }

    func testParsePageExtractsFourColumnsProgressWidthPagerMaxAndServerClock() {
        let parsed = parser.parsePage(html: realisticPage1Html, pageNumber: 1)

        XCTAssertEqual(parsed.pageNumber, 1)
        XCTAssertEqual(parsed.detectedMaxPage, 10)
        XCTAssertEqual(parsed.officialBoardTimestamp, "Monday, December 7, 2026 6:42 PM")
        XCTAssertEqual(parsed.rows.count, 4)

        XCTAssertEqual(parsed.rows[0].bookingNumber, "20261207095")
        XCTAssertEqual(parsed.rows[0].progressPercent, 100)
        XCTAssertEqual(parsed.rows[0].dischargeStatus, "Being Discharged")
        XCTAssertEqual(parsed.rows[0].rawDischargedFlag, "NO")

        // Must read style='width: 0%' rather than hardcoded aria-valuenow='75'
        XCTAssertEqual(parsed.rows[1].bookingNumber, "20261207058")
        XCTAssertEqual(parsed.rows[1].progressPercent, 0)
        XCTAssertEqual(parsed.rows[1].dischargeStatus, "Reviewing for Discharge")

        XCTAssertEqual(parsed.rows[2].bookingNumber, "20250604160")
        XCTAssertEqual(parsed.rows[2].dischargeStatus, "NO GO - Other Case")

        XCTAssertEqual(parsed.rows[3].bookingNumber, "20261207001")
        XCTAssertEqual(parsed.rows[3].progressPercent, 100)
        XCTAssertEqual(parsed.rows[3].rawDischargedFlag, "YES")
    }

    func testBuildRecordsClassifiesAllFourCategoriesAndPriorityAndCohorts() {
        let parsed = parser.parsePage(html: realisticPage1Html, pageNumber: 1)
        let today = chicagoDate(year: 2026, month: 12, day: 7)
        let records = parser.buildRecords(rawRows: parsed.rows, todayChicago: today)
        let byId = Dictionary(uniqueKeysWithValues: records.map { ($0.bookingNumber, $0) })

        let imminent = try! XCTUnwrap(byId["20261207095"])
        XCTAssertEqual(imminent.category, .imminent)
        XCTAssertEqual(imminent.priorityRank, 1)
        XCTAssertEqual(imminent.estimatedMinutesRemaining, WaitWindow(minMinutes: 5, maxMinutes: 30))
        XCTAssertEqual(imminent.intakeDateIso, "2026-12-07")
        XCTAssertEqual(imminent.intakeAgeDays, 0)

        let reviewing = try! XCTUnwrap(byId["20261207058"])
        XCTAssertEqual(reviewing.category, .activeProcessing)
        XCTAssertEqual(reviewing.priorityRank, 2)
        XCTAssertEqual(reviewing.estimatedMinutesRemaining, WaitWindow(minMinutes: 120, maxMinutes: 300))

        let noGo = try! XCTUnwrap(byId["20250604160"])
        XCTAssertEqual(noGo.category, .noGoHold)
        XCTAssertNil(noGo.priorityRank)
        XCTAssertEqual(noGo.estimatedMinutesRemaining, WaitWindow(minMinutes: 0, maxMinutes: 0))
        XCTAssertGreaterThan(noGo.intakeAgeDays ?? 0, 365)

        let discharged = try! XCTUnwrap(byId["20261207001"])
        XCTAssertEqual(discharged.category, .discharged)
        XCTAssertNil(discharged.priorityRank)
        XCTAssertEqual(discharged.estimatedMinutesRemaining, WaitWindow(minMinutes: 0, maxMinutes: 0))
    }

    func testParsePageSupportsLegacyThreeColumnFallback() {
        let threeColHtml = """
        <table>
          <thead><tr><th>Booking Number</th><th>Progress</th><th>Discharged</th></tr></thead>
          <tbody>
            <tr><td>20260610163</td><td>Final Property Release</td><td>NO</td></tr>
          </tbody>
        </table>
        """

        let parsed = parser.parsePage(html: threeColHtml, pageNumber: 1)
        XCTAssertEqual(parsed.rows.count, 1)
        let records = parser.buildRecords(
            rawRows: parsed.rows,
            todayChicago: chicagoDate(year: 2026, month: 12, day: 7)
        )
        XCTAssertEqual(records[0].category, .imminent)
        XCTAssertEqual(records[0].estimatedMinutesRemaining, WaitWindow(minMinutes: 15, maxMinutes: 60))
    }

    func testParseIntakeCohortHandlesInvalidAndFutureDatesSafely() {
        let today = chicagoDate(year: 2026, month: 12, day: 7)
        let invalid = parser.parseIntakeCohort(bookingNumber: "99999999999", todayChicago: today)
        XCTAssertNil(invalid.isoDate)
        XCTAssertNil(invalid.ageDays)

        let future = parser.parseIntakeCohort(bookingNumber: "20290101001", todayChicago: today)
        XCTAssertNil(future.isoDate)

        let valid = parser.parseIntakeCohort(bookingNumber: "20261204166", todayChicago: today)
        XCTAssertEqual(valid.isoDate, "2026-12-04")
        XCTAssertEqual(valid.ageDays, 3)
    }
}
