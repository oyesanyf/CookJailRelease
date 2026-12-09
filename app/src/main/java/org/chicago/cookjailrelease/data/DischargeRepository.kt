package org.chicago.cookjailrelease.data

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.chicago.cookjailrelease.analytics.QueueAnalyticsEngine
import org.chicago.cookjailrelease.model.ObservationRecord
import org.chicago.cookjailrelease.model.QueueSample
import org.chicago.cookjailrelease.model.QueueSnapshot
import java.io.IOException
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.TimeUnit

interface ObservationPersistence {
    fun loadObservations(): Map<String, ObservationRecord>
    fun saveObservations(records: Map<String, ObservationRecord>)
    fun loadQueueHistory(): List<QueueSample>
    fun saveQueueHistory(samples: List<QueueSample>)
    fun loadCachedSnapshot(): QueueSnapshot?
    fun saveCachedSnapshot(snapshot: QueueSnapshot)
}

class InMemoryObservationPersistence : ObservationPersistence {
    @Volatile
    private var observations: Map<String, ObservationRecord> = emptyMap()

    @Volatile
    private var queueHistory: List<QueueSample> = emptyList()

    @Volatile
    private var cachedSnapshot: QueueSnapshot? = null

    override fun loadObservations(): Map<String, ObservationRecord> = observations

    override fun saveObservations(records: Map<String, ObservationRecord>) {
        observations = records
    }

    override fun loadQueueHistory(): List<QueueSample> = queueHistory

    override fun saveQueueHistory(samples: List<QueueSample>) {
        queueHistory = samples
    }

    override fun loadCachedSnapshot(): QueueSnapshot? = cachedSnapshot

    override fun saveCachedSnapshot(snapshot: QueueSnapshot) {
        cachedSnapshot = snapshot
    }
}

class DischargeRepository(
    private val persistence: ObservationPersistence,
    private val baseUrl: String = OFFICIAL_PORTAL_URL,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val parser: CcsoHtmlParser = CcsoHtmlParser(),
    private val analyticsEngine: QueueAnalyticsEngine = QueueAnalyticsEngine(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: Clock = Clock.systemUTC(),
    private val chicagoZone: ZoneId = ZoneId.of("America/Chicago"),
    private val maxConcurrentPages: Int = 4,
    private val maxPagesCap: Int = 50
) {
    companion object {
        const val OFFICIAL_PORTAL_URL = "https://iic.ccsheriff.org/DetaineeDischarge"
        const val OFFICIAL_LOCATOR_URL = "https://iic.ccsheriff.org/IndividualInCustodyLocator"
        const val OFFICIAL_PRIVACY_URL = "https://cookcountysheriffil.gov/privacy-policy/"
        private const val USER_AGENT =
            "CookCountyReleaseMonitor/1.1 (Android; Independent Community Support Tool)"

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .build()
        }

        internal fun isAllowedIframeTarget(portalUrl: String, iframeUrl: String): Boolean {
            val portalUri = runCatching { URI(portalUrl) }.getOrNull() ?: return false
            val iframeUri = runCatching { URI(iframeUrl) }.getOrNull() ?: return false
            val portalHost = portalUri.host?.lowercase(Locale.US) ?: return false
            val iframeHost = iframeUri.host?.lowercase(Locale.US) ?: return false
            val iframeScheme = iframeUri.scheme?.lowercase(Locale.US) ?: return false

            val isCcsoPortal = portalHost == "ccsheriff.org" || portalHost.endsWith(".ccsheriff.org")
            if (isCcsoPortal) {
                return iframeScheme == "https" &&
                    (iframeHost == "ccsheriff.org" || iframeHost.endsWith(".ccsheriff.org"))
            }

            if (iframeScheme != "http" && iframeScheme != "https") return false
            if (iframeHost == portalHost) return true
            val loopbackHosts = setOf("localhost", "127.0.0.1", "::1")
            if (portalHost in loopbackHosts && iframeHost in loopbackHosts) return true
            if (portalHost.endsWith(".ccsheriff.local") && iframeHost.endsWith(".ccsheriff.local")) return true
            return false
        }
    }

    @Volatile
    private var cachedGridBaseUrl: String? = null

    private data class ResolvedBoardEntry(
        val gridBaseUrl: String,
        val page1Html: String,
        val refererUrl: String?
    )

    fun getLastCachedSnapshot(): QueueSnapshot? {
        return persistence.loadCachedSnapshot()?.copy(isFromOfflineCache = true)
    }

    suspend fun fetchFullQueueSnapshot(): Result<QueueSnapshot> {
        val startedMs = clock.millis()
        return try {
            // 1. Resolve official portal URL (direct board or validated embedded iframe) + Page 1 HTML
            val entry = resolveBoardEntry()
            val page1Parsed = withContext(computeDispatcher) {
                parser.parsePage(entry.page1Html, pageNumber = 1)
            }

            val pagesMap = linkedMapOf<Int, ParsedPageResult>()
            pagesMap[1] = page1Parsed

            // 2. Fetch remaining pages concurrently using bounded Semaphore(4) + XHR partial HTML
            var targetMaxPage = page1Parsed.detectedMaxPage.coerceIn(1, maxPagesCap)
            var nextPageToFetch = 2
            val semaphore = Semaphore(maxConcurrentPages.coerceIn(1, 8))

            while (nextPageToFetch <= targetMaxPage) {
                val batchRange = nextPageToFetch..targetMaxPage
                val fetchedBatch = coroutineScope {
                    batchRange.map { pageNum ->
                        async(ioDispatcher) {
                            semaphore.withPermit {
                                val pageUrl = buildGridPageUrl(entry.gridBaseUrl, pageNum)
                                val html = fetchHtml(
                                    url = pageUrl,
                                    isXhrPartial = true,
                                    referer = entry.refererUrl
                                )
                                withContext(computeDispatcher) {
                                    parser.parsePage(html, pageNumber = pageNum)
                                }
                            }
                        }
                    }.awaitAll()
                }

                var newlyDiscoveredMax = targetMaxPage
                for (result in fetchedBatch) {
                    pagesMap[result.pageNumber] = result
                    if (result.detectedMaxPage > newlyDiscoveredMax) {
                        newlyDiscoveredMax = result.detectedMaxPage.coerceAtMost(maxPagesCap)
                    }
                }

                nextPageToFetch = targetMaxPage + 1
                targetMaxPage = newlyDiscoveredMax
            }

            // 3. Deduplicate rows while preserving exact official board page/row ordering
            val snapshot = withContext(computeDispatcher) {
                val orderedPages = pagesMap.keys.sorted().mapNotNull { pagesMap[it] }
                val seenBookings = HashSet<String>(orderedPages.size * 6)
                val dedupedRows = ArrayList<RawParsedRow>(orderedPages.size * 5)

                for (pageResult in orderedPages) {
                    for (row in pageResult.rows) {
                        if (seenBookings.add(row.bookingNumber)) {
                            dedupedRows.add(row)
                        }
                    }
                }

                val nowMs = clock.millis()
                val todayChicago = Instant.ofEpochMilli(nowMs).atZone(chicagoZone).toLocalDate()
                val records = parser.buildRecords(dedupedRows, todayChicago = todayChicago)

                val priorObservations = persistence.loadObservations()
                val priorHistory = persistence.loadQueueHistory()
                val analyticsResult = analyticsEngine.recordAndCompute(
                    currentRecords = records,
                    existingObservations = priorObservations,
                    nowMs = nowMs,
                    existingQueueHistory = priorHistory
                )
                persistence.saveObservations(analyticsResult.updatedObservations)
                persistence.saveQueueHistory(analyticsResult.updatedQueueHistory)

                val built = QueueSnapshot(
                    records = records,
                    statistics = analyticsResult.statistics,
                    officialBoardTimestamp = page1Parsed.officialBoardTimestamp,
                    fetchedAtMs = nowMs,
                    totalPagesFetched = orderedPages.size,
                    syncDurationMs = (nowMs - startedMs).coerceAtLeast(1L),
                    isFromOfflineCache = false,
                    transitions = analyticsResult.transitions
                )
                persistence.saveCachedSnapshot(built)
                built
            }

            Result.success(snapshot)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun resolveBoardEntry(): ResolvedBoardEntry {
        val cached = cachedGridBaseUrl
        if (cached != null) {
            try {
                val cachedHtml = fetchHtml(
                    url = buildGridPageUrl(cached, pageNum = 1),
                    isXhrPartial = false,
                    referer = baseUrl
                )
                if (parser.hasDischargeTable(cachedHtml)) {
                    return ResolvedBoardEntry(
                        gridBaseUrl = cached,
                        page1Html = cachedHtml,
                        refererUrl = baseUrl
                    )
                }
            } catch (_: Exception) {
                // Fall through and re-discover from the official portal page
            }
            cachedGridBaseUrl = null
        }

        val portalHtml = fetchHtml(url = baseUrl, isXhrPartial = false, referer = null)
        if (parser.hasDischargeTable(portalHtml)) {
            return ResolvedBoardEntry(
                gridBaseUrl = baseUrl.trimEnd('/'),
                page1Html = portalHtml,
                refererUrl = null
            )
        }

        val iframeUrl = parser.extractEmbeddedDischargeIframeUrl(portalHtml, pageUrl = baseUrl)
            ?: throw IOException("No discharge table or embedded board iframe found at $baseUrl")

        if (!isAllowedIframeTarget(portalUrl = baseUrl, iframeUrl = iframeUrl)) {
            throw IOException("Blocked untrusted discharge iframe URL: $iframeUrl")
        }

        val resolvedBase = iframeUrl.trimEnd('/')
        val page1Html = fetchHtml(
            url = buildGridPageUrl(resolvedBase, pageNum = 1),
            isXhrPartial = false,
            referer = baseUrl
        )
        if (!parser.hasDischargeTable(page1Html)) {
            throw IOException("Embedded discharge board at $resolvedBase did not return a discharge table")
        }

        cachedGridBaseUrl = resolvedBase
        return ResolvedBoardEntry(
            gridBaseUrl = resolvedBase,
            page1Html = page1Html,
            refererUrl = baseUrl
        )
    }

    private fun buildGridPageUrl(gridBase: String, pageNum: Int): String {
        val trimmed = gridBase.trimEnd('/')
        val hasPath = runCatching { !URI(trimmed).rawPath.isNullOrEmpty() }.getOrDefault(false)
        if (pageNum <= 1) {
            return if (hasPath) trimmed else "$trimmed/"
        }
        return when {
            trimmed.contains("?") -> "$trimmed&page=$pageNum"
            hasPath -> "$trimmed?page=$pageNum"
            else -> "$trimmed/?page=$pageNum"
        }
    }

    private suspend fun fetchHtml(
        url: String,
        isXhrPartial: Boolean,
        referer: String?
    ): String =
        withContext(ioDispatcher) {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")

            if (!referer.isNullOrBlank()) {
                builder.header("Referer", referer)
            }

            if (isXhrPartial) {
                // NonFactors.Mvc.Grid returns a ~4.8 KB partial grid instead of the ~13 KB full layout
                builder.header("X-Requested-With", "XMLHttpRequest")
            }

            httpClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Cook County server returned HTTP ${response.code} for $url")
                }
                response.body.string()
            }
        }
}
