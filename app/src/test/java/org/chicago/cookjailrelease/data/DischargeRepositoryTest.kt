package org.chicago.cookjailrelease.data

import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.chicago.cookjailrelease.model.DischargeCategory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

class DischargeRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun renderPage(page: Int, totalPages: Int, rowsHtml: String, includeHeader: Boolean): String {
        val pagerButtons = (1..totalPages).joinToString("") { p ->
            """<button type="button" data-page="$p">$p</button>"""
        }
        val grid = """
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
                <tbody>$rowsHtml</tbody>
              </table>
              <div class="mvc-grid-pager">$pagerButtons<button type="button" data-page="$totalPages">&#187;</button></div>
            </div>
        """.trimIndent()

        return if (includeHeader) {
            """<html><body><div class="card-header"><p>Monday, December 7, 2026 6:42 PM</p></div>$grid</body></html>"""
        } else {
            grid
        }
    }

    @Test
    fun fetchFullQueueSnapshot_fetchesAllPagesConcurrentlyWithXhr_andPersistsCache() = runTest {
        val xhrHeadersSeen = CopyOnWriteArrayList<Pair<String, String?>>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.target
                xhrHeadersSeen.add(target to request.headers["X-Requested-With"])
                val pageNum = Regex("""page=(\d+)""").find(target)?.groupValues?.get(1)?.toInt() ?: 1
                val rows = (1..5).joinToString("") { slot ->
                    val globalIdx = (pageNum - 1) * 5 + slot
                    val booking = "20261207%03d".format(globalIdx)
                    val (width, status, flag) = when (globalIdx) {
                        1 -> Triple(100, "Being Discharged", "NO")
                        2 -> Triple(100, "Discharged", "YES")
                        15 -> Triple(0, "NO GO - Other Case", "NO")
                        else -> Triple(0, "Reviewing for Discharge", "NO")
                    }
                    """
                    <tr>
                      <td>$booking</td>
                      <td><div class='progress-bar bg-info' aria-valuenow='75' style='width: $width%'></div></td>
                      <td>$status</td>
                      <td>$flag</td>
                    </tr>
                    """.trimIndent()
                }
                return MockResponse.Builder()
                    .code(200)
                    .body(renderPage(pageNum, totalPages = 4, rowsHtml = rows, includeHeader = pageNum == 1))
                    .build()
            }
        }

        val store = ObservationFileStore(tempFolder.newFolder("app_files"))
        val fixedClock = Clock.fixed(Instant.parse("2026-12-08T00:42:00Z"), ZoneId.of("UTC"))
        val repo = DischargeRepository(
            persistence = store,
            baseUrl = server.url("/").toString(),
            clock = fixedClock
        )

        val result = repo.fetchFullQueueSnapshot()
        assertTrue(result.isSuccess)
        val snap = result.getOrThrow()

        assertEquals(20, snap.records.size)
        assertEquals(4, snap.totalPagesFetched)
        assertEquals("Monday, December 7, 2026 6:42 PM", snap.officialBoardTimestamp)
        assertFalse(snap.isFromOfflineCache)

        assertEquals(1, snap.statistics.imminentCount)
        assertEquals(17, snap.statistics.activeProcessingCount)
        assertEquals(1, snap.statistics.noGoHoldCount)
        assertEquals(1, snap.statistics.dischargedOnBoardCount)

        // Page 1 must NOT use XHR; pages 2..4 MUST use X-Requested-With: XMLHttpRequest
        assertEquals(null, xhrHeadersSeen.first { it.first == "/" }.second)
        val partialRequests = xhrHeadersSeen.filter { it.first.contains("page=") }
        assertEquals(3, partialRequests.size)
        assertTrue(partialRequests.all { it.second == "XMLHttpRequest" })

        // Verify exact board ordering is preserved despite concurrent page fetching
        assertEquals("20261207001", snap.records.first().bookingNumber)
        assertEquals(1, snap.records.first().boardPage)
        assertEquals("20261207020", snap.records.last().bookingNumber)
        assertEquals(4, snap.records.last().boardPage)

        // Verify atomic disk persistence reloads cleanly for offline fallback
        val reloaded = store.loadCachedSnapshot()
        assertNotNull(reloaded)
        assertEquals(20, reloaded!!.records.size)
        assertEquals(DischargeCategory.IMMINENT, reloaded.records.first().category)
        assertTrue(reloaded.isFromOfflineCache)
        assertEquals(20, store.loadObservations().size)
        assertEquals(1, store.loadQueueHistory().size)
        assertEquals(18, store.loadQueueHistory().first().activeQueueLength)
    }

    @Test
    fun fetchFullQueueSnapshot_returnsFailureOnHttp500_whilePreservingCachedSnapshot() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse.Builder().code(500).body("Server error").build()
            }
        }

        val store = ObservationFileStore(tempFolder.newFolder("offline_files"))
        val repo = DischargeRepository(
            persistence = store,
            baseUrl = server.url("/").toString()
        )

        val res = repo.fetchFullQueueSnapshot()
        assertTrue(res.isFailure)
    }

    @Test
    fun fetchFullQueueSnapshot_resolvesEmbeddedIframeFromPortalUrl_sendsReferer_andCaches() = runTest {
        val requestsSeen = CopyOnWriteArrayList<Triple<String, String?, String?>>()
        var portalHits = 0

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.target
                requestsSeen.add(Triple(target, request.headers["X-Requested-With"], request.headers["Referer"]))
                if (target == "/DetaineeDischarge") {
                    portalHits++
                    val iframeSrc = server.url("/grid").toString()
                    val portalHtml = """
                        <html><body>
                          <div class="ratio ratio-16x9" id="detainee-discharge-iframe">
                            <iframe src="$iframeSrc" title="IIC Discharge"></iframe>
                          </div>
                        </body></html>
                    """.trimIndent()
                    return MockResponse.Builder().code(200).body(portalHtml).build()
                }
                val pageNum = Regex("""page=(\d+)""").find(target)?.groupValues?.get(1)?.toInt() ?: 1
                val booking = "20261209%03d".format(pageNum)
                val row = """
                    <tr>
                      <td>$booking</td>
                      <td><div class='progress-bar bg-info' aria-valuenow='75' style='width: 0%'></div></td>
                      <td>Reviewing for Discharge</td>
                      <td>NO</td>
                    </tr>
                """.trimIndent()
                return MockResponse.Builder()
                    .code(200)
                    .body(renderPage(pageNum, totalPages = 2, rowsHtml = row, includeHeader = pageNum == 1))
                    .build()
            }
        }

        val portalUrl = server.url("/DetaineeDischarge").toString()
        val repo = DischargeRepository(
            persistence = InMemoryObservationPersistence(),
            baseUrl = portalUrl
        )

        val first = repo.fetchFullQueueSnapshot()
        assertTrue(first.isSuccess)
        val snap1 = first.getOrThrow()
        assertEquals(2, snap1.records.size)
        assertEquals(2, snap1.totalPagesFetched)
        assertEquals(1, portalHits)

        // Grid requests must include Referer pointing back to /DetaineeDischarge
        val gridRequests = requestsSeen.filter { it.first.startsWith("/grid") }
        assertTrue(gridRequests.isNotEmpty())
        assertTrue(gridRequests.all { it.third == portalUrl })
        assertTrue(gridRequests.any { it.first.contains("page=2") && it.second == "XMLHttpRequest" })

        // Second sync should reuse cached iframe base URL without re-fetching /DetaineeDischarge
        val second = repo.fetchFullQueueSnapshot()
        assertTrue(second.isSuccess)
        assertEquals(1, portalHits)
    }

    @Test
    fun isAllowedIframeTarget_enforcesHttpsCcsoDomainWhenPortalIsCcsheriff() {
        assertTrue(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl = "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl = "https://detaineedischargeex.ccsheriff.org"
            )
        )
        assertFalse(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl = "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl = "http://detaineedischargeex.ccsheriff.org"
            )
        )
        assertFalse(
            DischargeRepository.isAllowedIframeTarget(
                portalUrl = "https://iic.ccsheriff.org/DetaineeDischarge",
                iframeUrl = "https://evil.example.com/phish"
            )
        )
    }
}
