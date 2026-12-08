package org.chicago.cookjailrelease.data

import org.chicago.cookjailrelease.model.DischargeCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class CcsoHtmlParserTest {

    private val parser = CcsoHtmlParser()

    private val realisticPage1Html = """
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
    """.trimIndent()

    @Test
    fun parsePage_extractsFourColumns_progressWidth_pagerMax_andServerClock() {
        val parsed = parser.parsePage(realisticPage1Html, pageNumber = 1)

        assertEquals(1, parsed.pageNumber)
        assertEquals(10, parsed.detectedMaxPage)
        assertEquals("Monday, December 7, 2026 6:42 PM", parsed.officialBoardTimestamp)
        assertEquals(4, parsed.rows.size)

        // Verify width style is read (NOT hardcoded aria-valuenow="75")
        assertEquals("20261207095", parsed.rows[0].bookingNumber)
        assertEquals(100, parsed.rows[0].progressPercent)
        assertEquals("Being Discharged", parsed.rows[0].dischargeStatus)
        assertEquals("NO", parsed.rows[0].rawDischargedFlag)

        assertEquals("20261207058", parsed.rows[1].bookingNumber)
        assertEquals(0, parsed.rows[1].progressPercent)
        assertEquals("Reviewing for Discharge", parsed.rows[1].dischargeStatus)

        assertEquals("20250604160", parsed.rows[2].bookingNumber)
        assertEquals("NO GO - Other Case", parsed.rows[2].dischargeStatus)

        assertEquals("20261207001", parsed.rows[3].bookingNumber)
        assertEquals(100, parsed.rows[3].progressPercent)
        assertEquals("YES", parsed.rows[3].rawDischargedFlag)
    }

    @Test
    fun buildRecords_classifiesAllFourCategories_andComputesPriorityAndCohorts() {
        val parsed = parser.parsePage(realisticPage1Html, pageNumber = 1)
        val records = parser.buildRecords(parsed.rows, todayChicago = LocalDate.of(2026, 12, 7))

        val byId = records.associateBy { it.bookingNumber }

        val imminent = byId.getValue("20261207095")
        assertEquals(DischargeCategory.IMMINENT, imminent.category)
        assertEquals(1, imminent.priorityRank)
        assertEquals(5..30, imminent.estimatedMinutesRemaining)
        assertEquals("2026-12-07", imminent.intakeDateIso)
        assertEquals(0, imminent.intakeAgeDays)

        val reviewing = byId.getValue("20261207058")
        assertEquals(DischargeCategory.ACTIVE_PROCESSING, reviewing.category)
        assertEquals(2, reviewing.priorityRank)
        assertEquals(120..300, reviewing.estimatedMinutesRemaining)
        assertEquals(0, reviewing.intakeAgeDays)

        val noGo = byId.getValue("20250604160")
        assertEquals(DischargeCategory.NO_GO_HOLD, noGo.category)
        assertNull(noGo.priorityRank)
        assertEquals(0..0, noGo.estimatedMinutesRemaining)
        assertTrue((noGo.intakeAgeDays ?: 0) > 365)

        val discharged = byId.getValue("20261207001")
        assertEquals(DischargeCategory.DISCHARGED, discharged.category)
        assertNull(discharged.priorityRank)
        assertEquals(0..0, discharged.estimatedMinutesRemaining)
    }

    @Test
    fun parsePage_supportsLegacyThreeColumnFallback() {
        val threeColHtml = """
            <table>
              <thead><tr><th>Booking Number</th><th>Progress</th><th>Discharged</th></tr></thead>
              <tbody>
                <tr><td>20260610163</td><td>Final Property Release</td><td>NO</td></tr>
              </tbody>
            </table>
        """.trimIndent()

        val parsed = parser.parsePage(threeColHtml, pageNumber = 1)
        assertEquals(1, parsed.rows.size)
        val records = parser.buildRecords(parsed.rows, todayChicago = LocalDate.of(2026, 12, 7))
        assertEquals(DischargeCategory.IMMINENT, records[0].category)
        assertEquals(15..60, records[0].estimatedMinutesRemaining)
    }

    @Test
    fun parseIntakeCohort_handlesInvalidOrFutureDatesSafely() {
        val today = LocalDate.of(2026, 12, 7)
        assertEquals(null to null, parser.parseIntakeCohort("99999999999", today))
        assertEquals(null to null, parser.parseIntakeCohort("20290101001", today))
        assertEquals("2026-12-04" to 3, parser.parseIntakeCohort("20261204166", today))
    }
}
