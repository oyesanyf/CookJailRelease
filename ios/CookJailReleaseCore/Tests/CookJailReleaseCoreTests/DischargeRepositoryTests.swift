import XCTest
@testable import CookJailReleaseCore

private final class StubCcsoURLProtocol: URLProtocol {
    static let lock = NSLock()
    static var handlersByHost: [String: (URLRequest) throws -> (HTTPURLResponse, Data)] = [:]

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let host = request.url?.host ?? ""
        let currentHandler = Self.lock.withLock { Self.handlersByHost[host] }
        guard let handler = currentHandler else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        do {
            let (response, data) = try handler(request)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}
}

final class DischargeRepositoryTests: XCTestCase {
    private func makeStubSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [StubCcsoURLProtocol.self]
        return URLSession(configuration: config)
    }

    private func renderPage(page: Int, totalPages: Int, rowsHtml: String, includeHeader: Bool) -> String {
        let buttons = (1...totalPages).map { p in
            "<button type=\"button\" data-page=\"\(p)\">\(p)</button>"
        }.joined()
        let grid = """
        <div class="mvc-grid" data-source-url="/">
          <table>
            <thead>
              <tr>
                <th>Booking Number</th>
                <th>Progress</th>
                <th>Discharge Status</th>
                <th>Discharged</th>
              </tr>
            </thead>
            <tbody>\(rowsHtml)</tbody>
          </table>
          <div class="mvc-grid-pager">\(buttons)<button type="button" data-page="\(totalPages)">&#187;</button></div>
        </div>
        """
        if includeHeader {
            return "<html><body><div class=\"card-header\"><p>Monday, December 7, 2026 6:42 PM</p></div>\(grid)</body></html>"
        }
        return grid
    }

    func testFetchFullQueueSnapshotConcurrentlyWithXhrAndPersistsFiles() async throws {
        let recordedLock = NSLock()
        var recordedRequests: [(String, String?)] = []

        let host = "mock-ok-\(UUID().uuidString.lowercased()).ccsheriff.local"
        StubCcsoURLProtocol.lock.withLock {
            StubCcsoURLProtocol.handlersByHost[host] = { request in
                let url = request.url!
                let pathWithQuery = url.query.map { "\(url.path)?\($0)" } ?? url.path
                let xhr = request.value(forHTTPHeaderField: "X-Requested-With")
                recordedLock.withLock {
                    recordedRequests.append((pathWithQuery, xhr))
                }

                let pageNum: Int
                if let q = url.query, let range = q.range(of: "page="), let n = Int(q[range.upperBound...]) {
                    pageNum = n
                } else {
                    pageNum = 1
                }

                let rows = (1...5).map { slot -> String in
                    let idx = (pageNum - 1) * 5 + slot
                    let booking = String(format: "20261207%03d", idx)
                    let width: Int
                    let status: String
                    let flag: String
                    switch idx {
                    case 1: (width, status, flag) = (100, "Being Discharged", "NO")
                    case 2: (width, status, flag) = (100, "Discharged", "YES")
                    case 15: (width, status, flag) = (0, "NO GO - Other Case", "NO")
                    default: (width, status, flag) = (0, "Reviewing for Discharge", "NO")
                    }
                    return """
                    <tr>
                      <td>\(booking)</td>
                      <td><div class='progress-bar bg-info' aria-valuenow='75' style='width: \(width)%'></div></td>
                      <td>\(status)</td>
                      <td>\(flag)</td>
                    </tr>
                    """
                }.joined()

                let html = self.renderPage(page: pageNum, totalPages: 4, rowsHtml: rows, includeHeader: pageNum == 1)
                let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!
                return (response, Data(html.utf8))
            }
        }
        defer {
            StubCcsoURLProtocol.lock.withLock {
                _ = StubCcsoURLProtocol.handlersByHost.removeValue(forKey: host)
            }
        }

        let tempDir = FileManager.default.temporaryDirectory.appendingPathComponent("cookjail-ios-test-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let store = LocalFileStore(baseDir: tempDir)
        let fixedDate = ISO8601DateFormatter().date(from: "2026-12-08T00:42:00Z")!
        let repo = DischargeRepository(
            persistence: store,
            baseUrl: "https://\(host)",
            session: makeStubSession(),
            nowProvider: { fixedDate }
        )

        let snap = try await repo.fetchFullQueueSnapshot()
        XCTAssertEqual(snap.records.count, 20)
        XCTAssertEqual(snap.totalPagesFetched, 4)
        XCTAssertEqual(snap.officialBoardTimestamp, "Monday, December 7, 2026 6:42 PM")
        XCTAssertFalse(snap.isFromOfflineCache)

        XCTAssertEqual(snap.statistics.imminentCount, 1)
        XCTAssertEqual(snap.statistics.activeProcessingCount, 17)
        XCTAssertEqual(snap.statistics.noGoHoldCount, 1)
        XCTAssertEqual(snap.statistics.dischargedOnBoardCount, 1)

        // Verify XHR partial header only on pages 2..4
        let captured = recordedLock.withLock { recordedRequests }
        XCTAssertNil(captured.first(where: { $0.0 == "/" })?.1)
        let partials = captured.filter { $0.0.contains("page=") }
        XCTAssertEqual(partials.count, 3)
        XCTAssertTrue(partials.allSatisfy { $0.1 == "XMLHttpRequest" })

        // Verify exact board page order preserved despite concurrent fetching
        XCTAssertEqual(snap.records.first?.bookingNumber, "20261207001")
        XCTAssertEqual(snap.records.last?.bookingNumber, "20261207020")

        // Verify atomic disk persistence reloads cleanly
        let reloaded = store.loadCachedSnapshot()
        XCTAssertNotNil(reloaded)
        XCTAssertEqual(reloaded?.records.count, 20)
        XCTAssertTrue(reloaded?.isFromOfflineCache ?? false)
        XCTAssertEqual(store.loadObservations().count, 20)
        XCTAssertEqual(store.loadQueueHistory().count, 1)
        XCTAssertEqual(store.loadQueueHistory().first?.activeQueueLength, 18)
    }

    func testFetchFullQueueSnapshotThrowsOnHttp500() async {
        let host = "mock-err-\(UUID().uuidString.lowercased()).ccsheriff.local"
        StubCcsoURLProtocol.lock.withLock {
            StubCcsoURLProtocol.handlersByHost[host] = { request in
                let response = HTTPURLResponse(url: request.url!, statusCode: 500, httpVersion: nil, headerFields: nil)!
                return (response, Data("Server error".utf8))
            }
        }
        defer {
            StubCcsoURLProtocol.lock.withLock {
                _ = StubCcsoURLProtocol.handlersByHost.removeValue(forKey: host)
            }
        }

        let repo = DischargeRepository(
            persistence: InMemoryObservationPersistence(),
            baseUrl: "https://\(host)",
            session: makeStubSession()
        )

        do {
            _ = try await repo.fetchFullQueueSnapshot()
            XCTFail("Expected HTTP 500 error")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("500"))
        }
    }

    func testFetchFullQueueSnapshotResolvesIframeFromPortalUrlSendsRefererAndCaches() async throws {
        let host = "mock-portal-\(UUID().uuidString.lowercased()).ccsheriff.local"
        let portalUrl = "https://\(host)/DetaineeDischarge"
        let iframeBase = "https://\(host)/grid"

        let stateLock = NSLock()
        var portalHits = 0
        var seenGridHeaders: [(String, String?, String?)] = []

        StubCcsoURLProtocol.lock.withLock {
            StubCcsoURLProtocol.handlersByHost[host] = { request in
                let url = request.url!
                if url.path == "/DetaineeDischarge" {
                    stateLock.withLock { portalHits += 1 }
                    let portalHtml = """
                    <html><body>
                      <div class="ratio ratio-16x9" id="detainee-discharge-iframe">
                        <iframe src="\(iframeBase)" title="IIC Discharge"></iframe>
                      </div>
                    </body></html>
                    """
                    let resp = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!
                    return (resp, Data(portalHtml.utf8))
                }
                let pathWithQuery = url.query.map { "\(url.path)?\($0)" } ?? url.path
                stateLock.withLock {
                    seenGridHeaders.append((
                        pathWithQuery,
                        request.value(forHTTPHeaderField: "X-Requested-With"),
                        request.value(forHTTPHeaderField: "Referer")
                    ))
                }
                let pageNum: Int
                if let q = url.query, let range = q.range(of: "page="), let n = Int(q[range.upperBound...]) {
                    pageNum = n
                } else {
                    pageNum = 1
                }
                let row = """
                <tr>
                  <td>\(String(format: "20261209%03d", pageNum))</td>
                  <td><div class='progress-bar bg-info' aria-valuenow='75' style='width: 0%'></div></td>
                  <td>Reviewing for Discharge</td>
                  <td>NO</td>
                </tr>
                """
                let html = self.renderPage(page: pageNum, totalPages: 2, rowsHtml: row, includeHeader: pageNum == 1)
                let resp = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!
                return (resp, Data(html.utf8))
            }
        }
        defer {
            StubCcsoURLProtocol.lock.withLock {
                _ = StubCcsoURLProtocol.handlersByHost.removeValue(forKey: host)
            }
        }

        let repo = DischargeRepository(
            persistence: InMemoryObservationPersistence(),
            baseUrl: portalUrl,
            session: makeStubSession()
        )

        let snap1 = try await repo.fetchFullQueueSnapshot()
        XCTAssertEqual(snap1.records.count, 2)
        XCTAssertEqual(snap1.totalPagesFetched, 2)
        XCTAssertEqual(stateLock.withLock { portalHits }, 1)

        let captured = stateLock.withLock { seenGridHeaders }
        XCTAssertFalse(captured.isEmpty)
        XCTAssertTrue(captured.allSatisfy { $0.2 == portalUrl })
        XCTAssertTrue(captured.contains { $0.0.contains("page=2") && $0.1 == "XMLHttpRequest" })

        // Second refresh reuses cached iframe base URL without re-fetching /DetaineeDischarge
        _ = try await repo.fetchFullQueueSnapshot()
        XCTAssertEqual(stateLock.withLock { portalHits }, 1)
    }

    func testIsAllowedIframeTargetEnforcesHttpsCcsoDomain() {
        XCTAssertTrue(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl: "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl: "https://detaineedischargeex.ccsheriff.org"
            )
        )
        XCTAssertFalse(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl: "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl: "http://detaineedischargeex.ccsheriff.org"
            )
        )
        XCTAssertFalse(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl: "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl: "https://evil.example.com/phish"
            )
        )
    }
}
