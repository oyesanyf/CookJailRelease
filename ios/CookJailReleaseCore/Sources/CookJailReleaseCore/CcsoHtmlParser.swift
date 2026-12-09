import Foundation

public struct RawParsedRow: Equatable, Sendable {
    public let bookingNumber: String
    public let progressPercent: Int
    public let dischargeStatus: String
    public let rawDischargedFlag: String
    public let boardPage: Int
    public let boardRowOnPage: Int

    public init(
        bookingNumber: String,
        progressPercent: Int,
        dischargeStatus: String,
        rawDischargedFlag: String,
        boardPage: Int,
        boardRowOnPage: Int
    ) {
        self.bookingNumber = bookingNumber
        self.progressPercent = progressPercent
        self.dischargeStatus = dischargeStatus
        self.rawDischargedFlag = rawDischargedFlag
        self.boardPage = boardPage
        self.boardRowOnPage = boardRowOnPage
    }
}

public struct ParsedPageResult: Equatable, Sendable {
    public let pageNumber: Int
    public let rows: [RawParsedRow]
    public let detectedMaxPage: Int
    public let officialBoardTimestamp: String?

    public init(
        pageNumber: Int,
        rows: [RawParsedRow],
        detectedMaxPage: Int,
        officialBoardTimestamp: String?
    ) {
        self.pageNumber = pageNumber
        self.rows = rows
        self.detectedMaxPage = detectedMaxPage
        self.officialBoardTimestamp = officialBoardTimestamp
    }
}

public struct CcsoHtmlParser: Sendable {
    public static let chicagoTimeZone = TimeZone(identifier: "America/Chicago") ?? .current

    public init() {}

    public func hasDischargeTable(html: String) -> Bool {
        extractFirstTagBody(named: "tbody", in: html) != nil
    }

    public func extractEmbeddedDischargeIframeUrl(html: String, pageUrl: String) -> String? {
        guard let regex = try? NSRegularExpression(
            pattern: #"<iframe\b([^>]*)>"#,
            options: [.caseInsensitive, .dotMatchesLineSeparators]
        ) else {
            return nil
        }
        let ns = html as NSString
        let matches = regex.matches(in: html, range: NSRange(location: 0, length: ns.length))
        var firstCandidate: String?
        var dischargeCandidate: String?

        for match in matches where match.numberOfRanges >= 2 {
            let attrs = ns.substring(with: match.range(at: 1))
            guard let rawSrc = firstCapture(pattern: #"src\s*=\s*["']([^"']+)["']"#, in: attrs)?
                .trimmingCharacters(in: .whitespacesAndNewlines),
                !rawSrc.isEmpty else {
                continue
            }
            if firstCandidate == nil {
                firstCandidate = rawSrc
            }
            if attrs.lowercased().contains("discharge") || rawSrc.lowercased().contains("discharge") {
                dischargeCandidate = rawSrc
                break
            }
        }

        guard let chosen = dischargeCandidate ?? firstCandidate else { return nil }
        if let base = URL(string: pageUrl), let resolved = URL(string: chosen, relativeTo: base)?.absoluteString {
            return resolved
        }
        return chosen
    }

    public func parsePage(html: String, pageNumber: Int) -> ParsedPageResult {
        let headers = extractTableHeaders(from: html)
        let layout = resolveColumns(headers: headers)

        let tbody = extractFirstTagBody(named: "tbody", in: html) ?? html
        let rowBlocks = extractTagBodies(named: "tr", in: tbody)

        var parsedRows: [RawParsedRow] = []
        parsedRows.reserveCapacity(rowBlocks.count)

        for (idx, rowHtml) in rowBlocks.enumerated() {
            let cells = extractTagBodies(named: "td", in: rowHtml)
            guard cells.count >= 3 else { continue }

            let booking = stripTagsAndDecode(cells[safe: layout.bookingCol] ?? "")
            guard !booking.isEmpty,
                  booking.caseInsensitiveCompare("No data found") != .orderedSame else {
                continue
            }

            let progressPct: Int
            if let pCol = layout.progressCol, let cellHtml = cells[safe: pCol] {
                progressPct = extractProgressPercent(from: cellHtml)
            } else {
                progressPct = -1
            }

            let statusText = stripTagsAndDecode(cells[safe: layout.statusCol] ?? "")
            let dischargedFlag = stripTagsAndDecode(cells[safe: layout.dischargedCol] ?? "")

            let resolvedProgress = progressPct >= 0
                ? min(max(progressPct, 0), 100)
                : inferProgressFromText(statusText: statusText, dischargedFlag: dischargedFlag)

            parsedRows.append(
                RawParsedRow(
                    bookingNumber: booking,
                    progressPercent: resolvedProgress,
                    dischargeStatus: statusText.isEmpty ? "Status Unspecified" : statusText,
                    rawDischargedFlag: dischargedFlag.isEmpty ? "NO" : dischargedFlag,
                    boardPage: pageNumber,
                    boardRowOnPage: idx + 1
                )
            )
        }

        let detectedMaxPage = extractMaxPage(from: html, currentPage: pageNumber)
        let boardTimestamp = extractOfficialTimestamp(from: html)

        return ParsedPageResult(
            pageNumber: pageNumber,
            rows: parsedRows,
            detectedMaxPage: detectedMaxPage,
            officialBoardTimestamp: boardTimestamp
        )
    }

    public func buildRecords(
        rawRows: [RawParsedRow],
        todayChicago: Date = Date()
    ) -> [DetaineeRecord] {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = Self.chicagoTimeZone
        let todayStart = calendar.startOfDay(for: todayChicago)

        let prelim: [DetaineeRecord] = rawRows.map { raw in
            let category = classifyCategory(
                dischargeStatus: raw.dischargeStatus,
                rawDischargedFlag: raw.rawDischargedFlag,
                progressPercent: raw.progressPercent
            )
            let waitRange = estimateWaitWindow(
                category: category,
                dischargeStatus: raw.dischargeStatus,
                progressPercent: raw.progressPercent
            )
            let cohort = parseIntakeCohort(
                bookingNumber: raw.bookingNumber,
                todayStart: todayStart,
                calendar: calendar
            )

            return DetaineeRecord(
                bookingNumber: raw.bookingNumber,
                progressPercent: raw.progressPercent,
                dischargeStatus: raw.dischargeStatus,
                rawDischargedFlag: raw.rawDischargedFlag,
                category: category,
                boardPage: raw.boardPage,
                boardRowOnPage: raw.boardRowOnPage,
                priorityRank: nil,
                estimatedMinutesRemaining: waitRange,
                intakeDateIso: cohort.isoDate,
                intakeAgeDays: cohort.ageDays
            )
        }

        let rankedActive = prelim
            .filter { $0.isActivelyReleasing }
            .sorted { lhs, rhs in
                let lw = lhs.category == .imminent ? 0 : 1
                let rw = rhs.category == .imminent ? 0 : 1
                if lw != rw { return lw < rw }
                if lhs.progressPercent != rhs.progressPercent {
                    return lhs.progressPercent > rhs.progressPercent
                }
                let lm = lhs.estimatedMinutesRemaining.midpoint
                let rm = rhs.estimatedMinutesRemaining.midpoint
                if lm != rm { return lm < rm }
                if lhs.boardPage != rhs.boardPage { return lhs.boardPage < rhs.boardPage }
                return lhs.boardRowOnPage < rhs.boardRowOnPage
            }

        var rankByBooking: [String: Int] = Dictionary(minimumCapacity: rankedActive.count)
        for (idx, rec) in rankedActive.enumerated() {
            rankByBooking[rec.bookingNumber] = idx + 1
        }

        return prelim.map { rec in
            DetaineeRecord(
                bookingNumber: rec.bookingNumber,
                progressPercent: rec.progressPercent,
                dischargeStatus: rec.dischargeStatus,
                rawDischargedFlag: rec.rawDischargedFlag,
                category: rec.category,
                boardPage: rec.boardPage,
                boardRowOnPage: rec.boardRowOnPage,
                priorityRank: rankByBooking[rec.bookingNumber],
                estimatedMinutesRemaining: rec.estimatedMinutesRemaining,
                intakeDateIso: rec.intakeDateIso,
                intakeAgeDays: rec.intakeAgeDays
            )
        }
    }

    public func classifyCategory(
        dischargeStatus: String,
        rawDischargedFlag: String,
        progressPercent: Int
    ) -> DischargeCategory {
        let flagUpper = rawDischargedFlag.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let statusLower = dischargeStatus.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        // 1. Holds / NO GO must always be separated from active releases
        if statusLower.hasPrefix("no go") ||
            statusLower.contains("no-go") ||
            statusLower.contains("other case") ||
            statusLower.contains("warrant") ||
            statusLower.contains("hold") ||
            statusLower.contains("cancel") ||
            statusLower.contains("not eligible") ||
            statusLower.contains("detainer") {
            return .noGoHold
        }

        // 2. Explicitly discharged
        let statusMeansCompleted = statusLower == "discharged" ||
            statusLower == "released" ||
            statusLower == "complete" ||
            statusLower == "completed" ||
            (statusLower.contains("discharged") &&
                !statusLower.contains("being") &&
                !statusLower.contains("review") &&
                !statusLower.contains("pending"))

        if flagUpper == "YES" || flagUpper == "TRUE" || statusMeansCompleted {
            return .discharged
        }

        // 3. Imminent exit ("Being Discharged", width: 100%, NO)
        if statusLower.contains("being discharged") ||
            statusLower.contains("final") ||
            statusLower.contains("property") ||
            statusLower.contains("clothing") ||
            statusLower.contains("exit") ||
            statusLower.contains("ready for release") ||
            progressPercent >= 75 {
            return .imminent
        }

        return .activeProcessing
    }

    public func estimateWaitWindow(
        category: DischargeCategory,
        dischargeStatus: String,
        progressPercent: Int
    ) -> WaitWindow {
        switch category {
        case .discharged, .noGoHold:
            return WaitWindow(minMinutes: 0, maxMinutes: 0)
        case .imminent:
            let lower = dischargeStatus.lowercased()
            if lower.contains("being discharged") || progressPercent >= 95 {
                return WaitWindow(minMinutes: 5, maxMinutes: 30)
            }
            return WaitWindow(minMinutes: 15, maxMinutes: 60)
        case .activeProcessing:
            let lower = dischargeStatus.lowercased()
            if (50...74).contains(progressPercent) {
                return WaitWindow(minMinutes: 45, maxMinutes: 120)
            }
            if (25...49).contains(progressPercent) ||
                lower.contains("processing") ||
                lower.contains("clearing") {
                return WaitWindow(minMinutes: 60, maxMinutes: 180)
            }
            if lower.contains("reviewing") {
                return WaitWindow(minMinutes: 120, maxMinutes: 300)
            }
            return WaitWindow(minMinutes: 90, maxMinutes: 300)
        }
    }

    public func parseIntakeCohort(
        bookingNumber: String,
        todayChicago: Date = Date()
    ) -> (isoDate: String?, ageDays: Int?) {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = Self.chicagoTimeZone
        return parseIntakeCohort(
            bookingNumber: bookingNumber,
            todayStart: calendar.startOfDay(for: todayChicago),
            calendar: calendar
        )
    }

    private func parseIntakeCohort(
        bookingNumber: String,
        todayStart: Date,
        calendar: Calendar
    ) -> (isoDate: String?, ageDays: Int?) {
        let trimmed = bookingNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 8 else { return (nil, nil) }
        let prefix = String(trimmed.prefix(8))
        guard prefix.allSatisfy({ $0.isNumber }) else { return (nil, nil) }

        let yIdx = prefix.index(prefix.startIndex, offsetBy: 4)
        let mIdx = prefix.index(yIdx, offsetBy: 2)
        guard let year = Int(prefix[..<yIdx]),
              let month = Int(prefix[yIdx..<mIdx]),
              let day = Int(prefix[mIdx...]) else {
            return (nil, nil)
        }

        let currentYear = calendar.component(.year, from: todayStart)
        guard (2000...(currentYear + 1)).contains(year),
              (1...12).contains(month),
              (1...31).contains(day) else {
            return (nil, nil)
        }

        var comps = DateComponents()
        comps.calendar = calendar
        comps.timeZone = calendar.timeZone
        comps.year = year
        comps.month = month
        comps.day = day

        guard let intakeDate = calendar.date(from: comps),
              calendar.component(.year, from: intakeDate) == year,
              calendar.component(.month, from: intakeDate) == month,
              calendar.component(.day, from: intakeDate) == day else {
            return (nil, nil)
        }

        guard let tomorrow = calendar.date(byAdding: .day, value: 1, to: todayStart),
              intakeDate <= tomorrow else {
            return (nil, nil)
        }

        let age = max(0, calendar.dateComponents([.day], from: intakeDate, to: todayStart).day ?? 0)
        let iso = String(format: "%04d-%02d-%02d", year, month, day)
        return (iso, age)
    }

    // MARK: - Lightweight HTML extraction helpers

    private struct ColumnLayout {
        let bookingCol: Int
        let progressCol: Int?
        let statusCol: Int
        let dischargedCol: Int
    }

    private func resolveColumns(headers: [String]) -> ColumnLayout {
        if headers.count >= 4 {
            let bookingIdx = headers.firstIndex(where: { $0.contains("booking") }) ?? 0
            let progressIdx = headers.firstIndex(where: { $0.contains("progress") }) ?? 1
            let statusIdx = headers.firstIndex(where: { $0.contains("status") }) ?? 2
            let dischargedIdx = headers.lastIndex(where: { $0.contains("discharged") && !$0.contains("status") }) ?? 3
            return ColumnLayout(
                bookingCol: bookingIdx,
                progressCol: progressIdx,
                statusCol: statusIdx,
                dischargedCol: dischargedIdx
            )
        }
        if headers.count == 3 {
            return ColumnLayout(bookingCol: 0, progressCol: nil, statusCol: 1, dischargedCol: 2)
        }
        return ColumnLayout(bookingCol: 0, progressCol: 1, statusCol: 2, dischargedCol: 3)
    }

    private func extractTableHeaders(from html: String) -> [String] {
        guard let thead = extractFirstTagBody(named: "thead", in: html) else { return [] }
        return extractTagBodies(named: "th", in: thead).map {
            stripTagsAndDecode($0).lowercased()
        }
    }

    private func extractProgressPercent(from cellHtml: String) -> Int {
        // Live CCSO board hardcodes aria-valuenow='75' while placing the real progress in style='width: X%'
        if let widthStr = firstCapture(pattern: #"width\s*:\s*(\d{1,3})\s*%"#, in: cellHtml),
           let widthVal = Int(widthStr) {
            return min(max(widthVal, 0), 100)
        }
        let plain = stripTagsAndDecode(cellHtml)
        if let pctStr = firstCapture(pattern: #"(\d{1,3})\s*%"#, in: plain),
           let pctVal = Int(pctStr) {
            return min(max(pctVal, 0), 100)
        }
        return -1
    }

    private func inferProgressFromText(statusText: String, dischargedFlag: String) -> Int {
        if dischargedFlag.caseInsensitiveCompare("YES") == .orderedSame { return 100 }
        let lower = statusText.lowercased()
        if lower.hasPrefix("no go") { return 0 }
        if lower.contains("being discharged") { return 100 }
        if lower.contains("final") || lower.contains("property") { return 80 }
        if lower.contains("processing") || lower.contains("clearing") { return 50 }
        return 0
    }

    private func extractMaxPage(from html: String, currentPage: Int) -> Int {
        let captures = allCaptures(pattern: #"data-page\s*=\s*["'](\d+)["']"#, in: html)
        let maxFound = captures.compactMap { Int($0) }.max() ?? currentPage
        return max(maxFound, currentPage)
    }

    private func extractOfficialTimestamp(from html: String) -> String? {
        let cleaned = stripTagsAndDecode(html)
        let pattern = #"(Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday),\s+[A-Za-z]+\s+\d{1,2},\s+\d{4}\s+\d{1,2}:\d{2}\s*(?:AM|PM)"#
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return nil
        }
        let ns = cleaned as NSString
        guard let match = regex.firstMatch(in: cleaned, range: NSRange(location: 0, length: ns.length)) else {
            return nil
        }
        let raw = ns.substring(with: match.range)
        return collapseWhitespace(raw)
    }

    private func extractFirstTagBody(named tag: String, in html: String) -> String? {
        extractTagBodies(named: tag, in: html).first
    }

    private func extractTagBodies(named tag: String, in html: String) -> [String] {
        let pattern = "<\(tag)(?:\\s[^>]*)?>(.*?)</\(tag)>"
        guard let regex = try? NSRegularExpression(
            pattern: pattern,
            options: [.caseInsensitive, .dotMatchesLineSeparators]
        ) else {
            return []
        }
        let ns = html as NSString
        let matches = regex.matches(in: html, range: NSRange(location: 0, length: ns.length))
        return matches.compactMap { m in
            guard m.numberOfRanges >= 2 else { return nil }
            return ns.substring(with: m.range(at: 1))
        }
    }

    private func stripTagsAndDecode(_ html: String) -> String {
        let noTags: String
        if let regex = try? NSRegularExpression(pattern: #"<[^>]+>"#, options: []) {
            let range = NSRange(location: 0, length: (html as NSString).length)
            noTags = regex.stringByReplacingMatches(in: html, range: range, withTemplate: " ")
        } else {
            noTags = html
        }
        let decoded = noTags
            .replacingOccurrences(of: "&nbsp;", with: " ")
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&#x27;", with: "'")
        return collapseWhitespace(decoded)
    }

    private func collapseWhitespace(_ text: String) -> String {
        text.components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }
            .joined(separator: " ")
    }

    private func firstCapture(pattern: String, in text: String) -> String? {
        allCaptures(pattern: pattern, in: text).first
    }

    private func allCaptures(pattern: String, in text: String) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else {
            return []
        }
        let ns = text as NSString
        return regex.matches(in: text, range: NSRange(location: 0, length: ns.length)).compactMap { m in
            guard m.numberOfRanges >= 2 else { return nil }
            return ns.substring(with: m.range(at: 1))
        }
    }
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}
