import Foundation

public enum DischargeFetchError: LocalizedError, Sendable {
    case invalidUrl(String)
    case httpError(Int, String)
    case emptyResponse(String)

    public var errorDescription: String? {
        switch self {
        case .invalidUrl(let url):
            return "Invalid Cook County URL: \(url)"
        case .httpError(let code, let url):
            return "Cook County server returned HTTP \(code) for \(url)"
        case .emptyResponse(let url):
            return "Empty response received from \(url)"
        }
    }
}

public final class DischargeRepository: @unchecked Sendable {
    public static let officialPortalUrl = "https://iic.ccsheriff.org/DetaineeDischarge"
    public static let officialLocatorUrl = "https://iic.ccsheriff.org/IndividualInCustodyLocator"
    public static let officialPrivacyUrl = "https://cookcountysheriffil.gov/privacy-policy/"
    public static let projectPrivacyPolicyUrl = "https://github.com/oyesanyf/CookJailRelease/blob/main/PRIVACY_POLICY.md"
    public static let projectGitHubUrl = "https://github.com/oyesanyf/CookJailRelease"

    private static let userAgent = "CookCountyReleaseMonitor/1.1 (iOS; Independent Community Support Tool)"

    private let persistence: ObservationPersistence
    private let baseUrl: String
    private let session: URLSession
    private let parser: CcsoHtmlParser
    private let analyticsEngine: QueueAnalyticsEngine
    private let maxConcurrentPages: Int
    private let maxPagesCap: Int
    private let nowProvider: @Sendable () -> Date
    private let cacheLock = NSLock()
    private var cachedGridBaseUrl: String?

    public init(
        persistence: ObservationPersistence,
        baseUrl: String = DischargeRepository.officialPortalUrl,
        session: URLSession = DischargeRepository.defaultSession(),
        parser: CcsoHtmlParser = CcsoHtmlParser(),
        analyticsEngine: QueueAnalyticsEngine = QueueAnalyticsEngine(),
        maxConcurrentPages: Int = 4,
        maxPagesCap: Int = 50,
        nowProvider: @escaping @Sendable () -> Date = { Date() }
    ) {
        self.persistence = persistence
        self.baseUrl = baseUrl
        self.session = session
        self.parser = parser
        self.analyticsEngine = analyticsEngine
        self.maxConcurrentPages = min(max(maxConcurrentPages, 1), 8)
        self.maxPagesCap = max(maxPagesCap, 1)
        self.nowProvider = nowProvider
    }

    public static func isAllowedIframeTarget(portalUrl: String, iframeUrl: String) -> Bool {
        guard let portal = URL(string: portalUrl),
              let iframe = URL(string: iframeUrl),
              let portalHost = portal.host?.lowercased(),
              let iframeHost = iframe.host?.lowercased(),
              let iframeScheme = iframe.scheme?.lowercased() else {
            return false
        }

        let isCcsoPortal = portalHost == "ccsheriff.org" || portalHost.hasSuffix(".ccsheriff.org")
        if isCcsoPortal {
            return iframeScheme == "https" &&
                (iframeHost == "ccsheriff.org" || iframeHost.hasSuffix(".ccsheriff.org"))
        }

        guard iframeScheme == "http" || iframeScheme == "https" else { return false }
        if iframeHost == portalHost { return true }
        let loopback: Set<String> = ["localhost", "127.0.0.1", "::1"]
        if loopback.contains(portalHost) && loopback.contains(iframeHost) { return true }
        if portalHost.hasSuffix(".ccsheriff.local") && iframeHost.hasSuffix(".ccsheriff.local") { return true }
        return false
    }

    private struct ResolvedBoardEntry {
        let gridBaseUrl: String
        let page1Html: String
        let refererUrl: String?
    }

    public static func defaultSession() -> URLSession {
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 12
        config.timeoutIntervalForResource = 25
        config.httpMaximumConnectionsPerHost = 4
        config.waitsForConnectivity = false
        return URLSession(configuration: config)
    }

    public func getLastCachedSnapshot() -> QueueSnapshot? {
        persistence.loadCachedSnapshot()
    }

    public func fetchFullQueueSnapshot() async throws -> QueueSnapshot {
        let startedMs = Int64(nowProvider().timeIntervalSince1970 * 1000)

        // 1. Resolve official portal URL (direct board or validated embedded iframe) + Page 1 HTML
        let entry = try await resolveBoardEntry()
        let page1Parsed = parser.parsePage(html: entry.page1Html, pageNumber: 1)

        var pagesMap: [Int: ParsedPageResult] = [1: page1Parsed]
        var targetMaxPage = min(max(page1Parsed.detectedMaxPage, 1), maxPagesCap)
        var nextPageToFetch = 2

        // 2. Fetch pages 2..targetMaxPage concurrently with bounded concurrency (max 4 in flight)
        while nextPageToFetch <= targetMaxPage {
            let batchPages = Array(nextPageToFetch...targetMaxPage)
            let batchResults = try await fetchPagesConcurrently(
                gridBaseUrl: entry.gridBaseUrl,
                refererUrl: entry.refererUrl,
                pageNumbers: batchPages
            )

            var newlyDiscoveredMax = targetMaxPage
            for result in batchResults {
                pagesMap[result.pageNumber] = result
                if result.detectedMaxPage > newlyDiscoveredMax {
                    newlyDiscoveredMax = min(result.detectedMaxPage, maxPagesCap)
                }
            }

            nextPageToFetch = targetMaxPage + 1
            targetMaxPage = newlyDiscoveredMax
        }

        // 3. Deduplicate rows while preserving exact official board page/row ordering
        let orderedPages = pagesMap.keys.sorted().compactMap { pagesMap[$0] }
        var seenBookings = Set<String>()
        var dedupedRows: [RawParsedRow] = []
        dedupedRows.reserveCapacity(orderedPages.count * 5)

        for pageResult in orderedPages {
            for row in pageResult.rows {
                if seenBookings.insert(row.bookingNumber).inserted {
                    dedupedRows.append(row)
                }
            }
        }

        let nowDate = nowProvider()
        let nowMs = Int64(nowDate.timeIntervalSince1970 * 1000)
        let records = parser.buildRecords(rawRows: dedupedRows, todayChicago: nowDate)

        let priorObservations = persistence.loadObservations()
        let priorHistory = persistence.loadQueueHistory()
        let analyticsResult = analyticsEngine.recordAndCompute(
            currentRecords: records,
            existingObservations: priorObservations,
            nowMs: nowMs,
            existingQueueHistory: priorHistory
        )

        persistence.saveObservations(analyticsResult.updatedObservations)
        persistence.saveQueueHistory(analyticsResult.updatedQueueHistory)

        let snapshot = QueueSnapshot(
            records: records,
            statistics: analyticsResult.statistics,
            officialBoardTimestamp: page1Parsed.officialBoardTimestamp,
            fetchedAtMs: nowMs,
            totalPagesFetched: orderedPages.count,
            syncDurationMs: max(1, nowMs - startedMs),
            isFromOfflineCache: false,
            transitions: analyticsResult.transitions
        )
        persistence.saveCachedSnapshot(snapshot)
        return snapshot
    }

    private func resolveBoardEntry() async throws -> ResolvedBoardEntry {
        let cached = cacheLock.withLock { cachedGridBaseUrl }
        if let cached {
            if let cachedHtml = try? await fetchHtml(
                urlString: buildGridPageUrl(gridBase: cached, pageNum: 1),
                isXhrPartial: false,
                referer: baseUrl
            ), parser.hasDischargeTable(html: cachedHtml) {
                return ResolvedBoardEntry(gridBaseUrl: cached, page1Html: cachedHtml, refererUrl: baseUrl)
            }
            cacheLock.withLock { cachedGridBaseUrl = nil }
        }

        let initialUrl = buildGridPageUrl(gridBase: baseUrl, pageNum: 1)
        let portalHtml = try await fetchHtml(urlString: initialUrl, isXhrPartial: false, referer: nil)
        if parser.hasDischargeTable(html: portalHtml) {
            let trimmed = baseUrl.hasSuffix("/") ? String(baseUrl.dropLast()) : baseUrl
            return ResolvedBoardEntry(gridBaseUrl: trimmed, page1Html: portalHtml, refererUrl: nil)
        }

        guard let iframeUrl = parser.extractEmbeddedDischargeIframeUrl(html: portalHtml, pageUrl: baseUrl) else {
            throw DischargeFetchError.emptyResponse(baseUrl)
        }
        guard Self.isAllowedIframeTarget(portalUrl: baseUrl, iframeUrl: iframeUrl) else {
            throw DischargeFetchError.invalidUrl(iframeUrl)
        }

        let resolvedBase = iframeUrl.hasSuffix("/") ? String(iframeUrl.dropLast()) : iframeUrl
        let page1Html = try await fetchHtml(
            urlString: buildGridPageUrl(gridBase: resolvedBase, pageNum: 1),
            isXhrPartial: false,
            referer: baseUrl
        )
        guard parser.hasDischargeTable(html: page1Html) else {
            throw DischargeFetchError.emptyResponse(resolvedBase)
        }

        cacheLock.withLock { cachedGridBaseUrl = resolvedBase }
        return ResolvedBoardEntry(gridBaseUrl: resolvedBase, page1Html: page1Html, refererUrl: baseUrl)
    }

    private func buildGridPageUrl(gridBase: String, pageNum: Int) -> String {
        let trimmed = gridBase.hasSuffix("/") ? String(gridBase.dropLast()) : gridBase
        let hasPath = (URL(string: trimmed)?.path ?? "").isEmpty == false
        if pageNum <= 1 {
            return hasPath ? trimmed : "\(trimmed)/"
        }
        if trimmed.contains("?") {
            return "\(trimmed)&page=\(pageNum)"
        }
        return hasPath ? "\(trimmed)?page=\(pageNum)" : "\(trimmed)/?page=\(pageNum)"
    }

    private func fetchPagesConcurrently(
        gridBaseUrl: String,
        refererUrl: String?,
        pageNumbers: [Int]
    ) async throws -> [ParsedPageResult] {
        try await withThrowingTaskGroup(of: ParsedPageResult.self) { group in
            var results: [ParsedPageResult] = []
            results.reserveCapacity(pageNumbers.count)

            var iterator = pageNumbers.makeIterator()
            var inFlight = 0

            while inFlight < maxConcurrentPages, let pageNum = iterator.next() {
                inFlight += 1
                group.addTask {
                    let html = try await self.fetchHtml(
                        urlString: self.buildGridPageUrl(gridBase: gridBaseUrl, pageNum: pageNum),
                        isXhrPartial: true,
                        referer: refererUrl
                    )
                    return self.parser.parsePage(html: html, pageNumber: pageNum)
                }
            }

            while let completed = try await group.next() {
                results.append(completed)
                if let nextPage = iterator.next() {
                    group.addTask {
                        let html = try await self.fetchHtml(
                            urlString: self.buildGridPageUrl(gridBase: gridBaseUrl, pageNum: nextPage),
                            isXhrPartial: true,
                            referer: refererUrl
                        )
                        return self.parser.parsePage(html: html, pageNumber: nextPage)
                    }
                }
            }

            return results
        }
    }

    private func fetchHtml(urlString: String, isXhrPartial: Bool, referer: String?) async throws -> String {
        guard let url = URL(string: urlString) else {
            throw DischargeFetchError.invalidUrl(urlString)
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("text/html,application/xhtml+xml;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        request.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        if let referer, !referer.isEmpty {
            request.setValue(referer, forHTTPHeaderField: "Referer")
        }
        if isXhrPartial {
            // NonFactors.Mvc.Grid returns a ~4.8 KB partial grid instead of the 13 KB full page
            request.setValue("XMLHttpRequest", forHTTPHeaderField: "X-Requested-With")
        }

        let (data, response) = try await session.data(for: request)
        if let httpResponse = response as? HTTPURLResponse,
           !(200...299).contains(httpResponse.statusCode) {
            throw DischargeFetchError.httpError(httpResponse.statusCode, urlString)
        }
        guard let html = String(data: data, encoding: .utf8) ?? String(data: data, encoding: .isoLatin1),
              !html.isEmpty else {
            throw DischargeFetchError.emptyResponse(urlString)
        }
        return html
    }
}
