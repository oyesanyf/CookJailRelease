package org.chicago.cookjailrelease.data

import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

data class ParsedPageResult(
    val pageNumber: Int,
    val rows: List<RawParsedRow>,
    val detectedMaxPage: Int,
    val officialBoardTimestamp: String?
)

data class RawParsedRow(
    val bookingNumber: String,
    val progressPercent: Int,
    val dischargeStatus: String,
    val rawDischargedFlag: String,
    val boardPage: Int,
    val boardRowOnPage: Int
)

class CcsoHtmlParser(
    private val chicagoZone: ZoneId = ZoneId.of("America/Chicago")
) {
    private val widthPercentRegex = Regex("""width\s*:\s*(\d{1,3})\s*%""", RegexOption.IGNORE_CASE)
    private val boardTimestampRegex = Regex(
        """(Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday),\s+[A-Za-z]+\s+\d{1,2},\s+\d{4}\s+\d{1,2}:\d{2}\s*(?:AM|PM)""",
        RegexOption.IGNORE_CASE
    )
    private val bookingDatePrefixRegex = Regex("""^(\d{4})(\d{2})(\d{2})""")

    fun hasDischargeTable(html: String): Boolean {
        val doc: Document = Jsoup.parse(html)
        return doc.selectFirst("table tbody") != null
    }

    fun extractEmbeddedDischargeIframeUrl(html: String, pageUrl: String): String? {
        val doc: Document = Jsoup.parse(html, pageUrl)
        val iframe = doc.selectFirst("#detainee-discharge-iframe iframe[src]")
            ?: doc.select("iframe[src]").firstOrNull { el ->
                val src = el.attr("src").lowercase(Locale.US)
                val title = el.attr("title").lowercase(Locale.US)
                src.contains("discharge") || title.contains("discharge")
            }
            ?: doc.selectFirst("iframe[src]")
            ?: return null

        val abs = iframe.absUrl("src").trim()
        if (abs.isNotEmpty()) return abs
        return iframe.attr("src").trim().takeIf { it.isNotEmpty() }
    }

    fun parsePage(html: String, pageNumber: Int): ParsedPageResult {
        val doc: Document = Jsoup.parse(html)

        val headers = doc.select("table thead th").map { it.text().trim().lowercase(Locale.US) }
        val columnLayout = resolveColumns(headers)

        val rawRows = mutableListOf<RawParsedRow>()
        val tableRows = doc.select("table tbody tr")
        tableRows.forEachIndexed { idx, row ->
            val cols = row.select("td")
            if (cols.size >= 3) {
                val booking = cols.getOrNull(columnLayout.bookingCol)?.text()?.trim().orEmpty()
                if (booking.isNotEmpty() && !booking.equals("No data found", ignoreCase = true)) {
                    val progressPct = if (columnLayout.progressCol != null && columnLayout.progressCol < cols.size) {
                        extractProgressPercent(cols[columnLayout.progressCol])
                    } else {
                        -1
                    }
                    val statusText = cols.getOrNull(columnLayout.statusCol)?.text()?.trim().orEmpty()
                    val dischargedFlag = cols.getOrNull(columnLayout.dischargedCol)?.text()?.trim().orEmpty()

                    val inferredProgress = if (progressPct >= 0) {
                        progressPct
                    } else {
                        inferProgressFromText(statusText, dischargedFlag)
                    }

                    rawRows.add(
                        RawParsedRow(
                            bookingNumber = booking,
                            progressPercent = inferredProgress.coerceIn(0, 100),
                            dischargeStatus = statusText.ifBlank { "Status Unspecified" },
                            rawDischargedFlag = dischargedFlag.ifBlank { "NO" },
                            boardPage = pageNumber,
                            boardRowOnPage = idx + 1
                        )
                    )
                }
            }
        }

        val maxPage = doc.select(".mvc-grid-pager button[data-page], .mvc-grid-pager a[data-page]")
            .mapNotNull { it.attr("data-page").trim().toIntOrNull() }
            .maxOrNull()
            ?.coerceAtLeast(pageNumber)
            ?: pageNumber

        val boardTimestamp = extractOfficialTimestamp(doc)

        return ParsedPageResult(
            pageNumber = pageNumber,
            rows = rawRows,
            detectedMaxPage = maxPage,
            officialBoardTimestamp = boardTimestamp
        )
    }

    fun buildRecords(
        rawRows: List<RawParsedRow>,
        todayChicago: LocalDate = LocalDate.now(chicagoZone)
    ): List<DetaineeRecord> {
        val prelim = rawRows.map { raw ->
            val category = classifyCategory(
                dischargeStatus = raw.dischargeStatus,
                rawDischargedFlag = raw.rawDischargedFlag,
                progressPercent = raw.progressPercent
            )
            val waitRange = estimateWaitWindow(
                category = category,
                dischargeStatus = raw.dischargeStatus,
                progressPercent = raw.progressPercent
            )
            val (intakeIso, ageDays) = parseIntakeCohort(raw.bookingNumber, todayChicago)

            DetaineeRecord(
                bookingNumber = raw.bookingNumber,
                progressPercent = raw.progressPercent,
                dischargeStatus = raw.dischargeStatus,
                rawDischargedFlag = raw.rawDischargedFlag,
                category = category,
                boardPage = raw.boardPage,
                boardRowOnPage = raw.boardRowOnPage,
                priorityRank = null,
                estimatedMinutesRemaining = waitRange,
                intakeDateIso = intakeIso,
                intakeAgeDays = ageDays
            )
        }

        // Compute priority rank strictly among actively releasing detainees:
        // 1) IMMINENT before ACTIVE_PROCESSING
        // 2) Higher progressPercent first
        // 3) Lower midpoint wait estimate first
        // 4) Original board order tie-breaker
        val rankedActiveBookings = prelim
            .filter { it.isActivelyReleasing }
            .sortedWith(
                compareBy<DetaineeRecord>(
                    { if (it.category == DischargeCategory.IMMINENT) 0 else 1 },
                    { -it.progressPercent },
                    { (it.estimatedMinutesRemaining.first + it.estimatedMinutesRemaining.last) / 2 },
                    { it.boardPage },
                    { it.boardRowOnPage }
                )
            )
            .mapIndexed { idx, rec -> rec.bookingNumber to (idx + 1) }
            .toMap()

        return prelim.map { rec ->
            rec.copy(priorityRank = rankedActiveBookings[rec.bookingNumber])
        }
    }

    fun classifyCategory(
        dischargeStatus: String,
        rawDischargedFlag: String,
        progressPercent: Int
    ): DischargeCategory {
        val flagUpper = rawDischargedFlag.trim().uppercase(Locale.US)
        val statusLower = dischargeStatus.trim().lowercase(Locale.US)

        // 1. Holds / NO GO must always be separated so volunteers are never misled
        if (statusLower.startsWith("no go") ||
            statusLower.contains("no-go") ||
            statusLower.contains("other case") ||
            statusLower.contains("warrant") ||
            statusLower.contains("hold") ||
            statusLower.contains("cancel") ||
            statusLower.contains("not eligible") ||
            statusLower.contains("detainer")
        ) {
            return DischargeCategory.NO_GO_HOLD
        }

        // 2. Explicitly discharged / completed
        val statusMeansCompleted = statusLower == "discharged" ||
            statusLower == "released" ||
            statusLower == "complete" ||
            statusLower == "completed" ||
            (statusLower.contains("discharged") &&
                !statusLower.contains("being") &&
                !statusLower.contains("review") &&
                !statusLower.contains("pending"))

        if (flagUpper == "YES" || flagUpper == "TRUE" || statusMeansCompleted) {
            return DischargeCategory.DISCHARGED
        }

        // 3. Imminent exit (live site displays "Being Discharged" + width: 100%, NO)
        if (statusLower.contains("being discharged") ||
            statusLower.contains("final") ||
            statusLower.contains("property") ||
            statusLower.contains("clothing") ||
            statusLower.contains("exit") ||
            statusLower.contains("ready for release") ||
            progressPercent >= 75
        ) {
            return DischargeCategory.IMMINENT
        }

        return DischargeCategory.ACTIVE_PROCESSING
    }

    fun estimateWaitWindow(
        category: DischargeCategory,
        dischargeStatus: String,
        progressPercent: Int
    ): IntRange {
        return when (category) {
            DischargeCategory.DISCHARGED -> 0..0
            DischargeCategory.NO_GO_HOLD -> 0..0
            DischargeCategory.IMMINENT -> {
                val statusLower = dischargeStatus.lowercase(Locale.US)
                if (statusLower.contains("being discharged") || progressPercent >= 95) {
                    5..30
                } else {
                    15..60
                }
            }
            DischargeCategory.ACTIVE_PROCESSING -> {
                val statusLower = dischargeStatus.lowercase(Locale.US)
                when {
                    progressPercent in 50..74 -> 45..120
                    progressPercent in 25..49 ||
                        statusLower.contains("processing") ||
                        statusLower.contains("clearing") -> 60..180
                    statusLower.contains("reviewing") -> 120..300
                    else -> 90..300
                }
            }
        }
    }

    fun parseIntakeCohort(
        bookingNumber: String,
        today: LocalDate = LocalDate.now(chicagoZone)
    ): Pair<String?, Int?> {
        val match = bookingDatePrefixRegex.find(bookingNumber.trim()) ?: return null to null
        val year = match.groupValues[1].toIntOrNull() ?: return null to null
        val month = match.groupValues[2].toIntOrNull() ?: return null to null
        val day = match.groupValues[3].toIntOrNull() ?: return null to null
        if (year !in 2000..(today.year + 1)) return null to null

        return try {
            val date = LocalDate.of(year, month, day)
            if (date.isAfter(today.plusDays(1))) {
                null to null
            } else {
                val age = ChronoUnit.DAYS.between(date, today).toInt().coerceAtLeast(0)
                date.format(DateTimeFormatter.ISO_LOCAL_DATE) to age
            }
        } catch (_: Exception) {
            null to null
        }
    }

    private fun extractProgressPercent(progressCell: org.jsoup.nodes.Element): Int {
        val bar = progressCell.selectFirst(".progress-bar")
        if (bar != null) {
            // Note: CCSO hardcodes aria-valuenow="75" in its Razor template while
            // setting the real progress percentage via inline style="width: 0%" or "width: 100%".
            val styleAttr = bar.attr("style")
            val widthMatch = widthPercentRegex.find(styleAttr)
            if (widthMatch != null) {
                widthMatch.groupValues[1].toIntOrNull()?.let { return it.coerceIn(0, 100) }
            }
        }
        val textMatch = Regex("""(\d{1,3})\s*%""").find(progressCell.text())
        if (textMatch != null) {
            textMatch.groupValues[1].toIntOrNull()?.let { return it.coerceIn(0, 100) }
        }
        return -1
    }

    private fun inferProgressFromText(statusText: String, dischargedFlag: String): Int {
        if (dischargedFlag.equals("YES", ignoreCase = true)) return 100
        val lower = statusText.lowercase(Locale.US)
        return when {
            lower.startsWith("no go") -> 0
            lower.contains("being discharged") -> 100
            lower.contains("final") || lower.contains("property") -> 80
            lower.contains("processing") || lower.contains("clearing") -> 50
            else -> 0
        }
    }

    private fun extractOfficialTimestamp(doc: Document): String? {
        val headerText = doc.select(".card-header").text()
        val match = boardTimestampRegex.find(headerText) ?: boardTimestampRegex.find(doc.text())
        return match?.value?.replace(Regex("""\s+"""), " ")?.trim()
    }

    private data class ColumnLayout(
        val bookingCol: Int,
        val progressCol: Int?,
        val statusCol: Int,
        val dischargedCol: Int
    )

    private fun resolveColumns(headers: List<String>): ColumnLayout {
        if (headers.size >= 4) {
            val bookingIdx = headers.indexOfFirst { it.contains("booking") }.takeIf { it >= 0 } ?: 0
            val progressIdx = headers.indexOfFirst { it.contains("progress") }.takeIf { it >= 0 } ?: 1
            val statusIdx = headers.indexOfFirst { it.contains("status") }.takeIf { it >= 0 } ?: 2
            val dischargedIdx = headers.indexOfLast { it.contains("discharged") && !it.contains("status") }
                .takeIf { it >= 0 } ?: 3
            return ColumnLayout(bookingIdx, progressIdx, statusIdx, dischargedIdx)
        }
        if (headers.size == 3) {
            return ColumnLayout(
                bookingCol = 0,
                progressCol = null,
                statusCol = 1,
                dischargedCol = 2
            )
        }
        // Default 4-column layout observed on CCSO Detainee Discharge Tracker
        return ColumnLayout(
            bookingCol = 0,
            progressCol = 1,
            statusCol = 2,
            dischargedCol = 3
        )
    }
}
