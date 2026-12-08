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

public final class DischargeRepository: Sendable {
    public static let defaultBaseUrl = "https://detaineedischargeex.ccsheriff.org"
    public static let officialPortalUrl = "https://iic.ccsheriff.org/DetaineeDischarge"
    public static let officialLocatorUrl = "https://iic.ccsheriff.org/IndividualInCustodyLocator"
    public static let officialPrivacyUrl = "https://cookcountysheriffil.gov/privacy-policy/"
    public static let projectPrivacyPolicyUrl = "https://github.com/oyesanyf/CookJailRelease/blob/main/PRIVACY_POLICY.md"
    public static let projectGitHubUrl = "https://github.com/oyesanyf/CookJailRelease"

    private static let userAgent = "CookCountyReleaseMonitor/1.0 (iOS; Independent Community Support Tool)"

    private let persistence: ObservationPersistence
    private let baseUrl: String
    private let session: URLSession
    private let parser: CcsoHtmlParser
    private let analyticsEngine: QueueAnalyticsEngine
    private let maxConcurrentPages: Int
    private let maxPagesCap: Int
    private let nowProvider: @Sendable () -> Date

    public init(
        persistence: ObservationPersistence,
        baseUrl: String = DischargeRepository.defaultBaseUrl,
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
        let normalizedBase = baseUrl.hasSuffix("/") ? String(baseUrl.dropLast()) : baseUrl

        // 1. Fetch Page 1 (full page to read official CCSO server clock + total page count)
        let page1Html = try await fetchHtml(urlString: "\(normalizedBase)/", isXhrPartial: false)
        let page1Parsed = parser.parsePage(html: page1Html, pageNumber: 1)

        var pagesMap: [Int: ParsedPageResult] = [1: page1Parsed]
        var targetMaxPage = min(max(page1Parsed.detectedMaxPage, 1), maxPagesCap)
        var nextPageToFetch = 2

        // 2. Fetch pages 2..targetMaxPage concurrently with bounded concurrency (max 4 in flight)
        while nextPageToFetch <= targetMaxPage {
            let batchPages = Array(nextPageToFetch...targetMaxPage)
            let batchResults = try await fetchPagesConcurrently(
                normalizedBase: normalizedBase,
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

    private func fetchPagesConcurrently(
        normalizedBase: String,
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
                        urlString: "\(normalizedBase)/?page=\(pageNum)",
                        isXhrPartial: true
                    )
                    return self.parser.parsePage(html: html, pageNumber: pageNum)
                }
            }

            while let completed = try await group.next() {
                results.append(completed)
                if let nextPage = iterator.next() {
                    group.addTask {
                        let html = try await self.fetchHtml(
                            urlString: "\(normalizedBase)/?page=\(nextPage)",
                            isXhrPartial: true
                        )
                        return self.parser.parsePage(html: html, pageNumber: nextPage)
                    }
                }
            }

            return results
        }
    }

    private func fetchHtml(urlString: String, isXhrPartial: Bool) async throws -> String {
        guard let url = URL(string: urlString) else {
            throw DischargeFetchError.invalidUrl(urlString)
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue(Self.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("text/html,application/xhtml+xml;q=0.9,*/*;q=0.8", forHTTPHeaderField: "Accept")
        request.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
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
