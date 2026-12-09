package org.chicago.cookjailrelease.data

import android.content.Context
import org.chicago.cookjailrelease.model.AppPreferences
import org.chicago.cookjailrelease.model.BreakWindowStatus
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.ObservationRecord
import org.chicago.cookjailrelease.model.QueueLengthStats
import org.chicago.cookjailrelease.model.QueueSample
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.QueueStatistics
import org.chicago.cookjailrelease.model.ThemePreference
import org.chicago.cookjailrelease.model.VolunteerBreakAdvisory
import org.chicago.cookjailrelease.model.WatchlistEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

private object AtomicJsonFile {
    fun readObject(file: File): JSONObject? {
        if (!file.exists()) return null
        return try {
            val content = file.readText(StandardCharsets.UTF_8)
            if (content.isBlank()) null else JSONObject(content)
        } catch (_: Exception) {
            null
        }
    }

    fun writeObject(file: File, json: JSONObject) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.toString(), StandardCharsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(json.toString(), StandardCharsets.UTF_8)
            tmp.delete()
        }
    }
}

class ObservationFileStore(private val baseDir: File) : ObservationPersistence {
    constructor(context: Context) : this(context.filesDir)

    private val observationsFile: File get() = File(baseDir, "observations.json")
    private val queueHistoryFile: File get() = File(baseDir, "queue_history.json")
    private val snapshotFile: File get() = File(baseDir, "last_snapshot.json")

    @Synchronized
    override fun loadObservations(): Map<String, ObservationRecord> {
        val root = AtomicJsonFile.readObject(observationsFile) ?: return emptyMap()
        val result = LinkedHashMap<String, ObservationRecord>(root.length())
        val keys = root.keys()
        while (keys.hasNext()) {
            val booking = keys.next()
            val obj = root.optJSONObject(booking) ?: continue
            val category = runCatching {
                DischargeCategory.valueOf(obj.optString("lastCategory", DischargeCategory.ACTIVE_PROCESSING.name))
            }.getOrDefault(DischargeCategory.ACTIVE_PROCESSING)

            val firstSeen = obj.optLong("firstSeenMs", 0L)
            result[booking] = ObservationRecord(
                bookingNumber = booking,
                firstSeenMs = firstSeen,
                firstImminentMs = if (obj.isNull("firstImminentMs")) null else obj.optLong("firstImminentMs"),
                dischargedAtMs = if (obj.isNull("dischargedAtMs")) null else obj.optLong("dischargedAtMs"),
                lastSeenMs = obj.optLong("lastSeenMs", firstSeen),
                lastStatus = obj.optString("lastStatus", ""),
                lastCategory = category,
                lastProgressPercent = obj.optInt("lastProgressPercent", 0),
                lastTransitionMs = obj.optLong("lastTransitionMs", firstSeen)
            )
        }
        return result
    }

    @Synchronized
    override fun saveObservations(records: Map<String, ObservationRecord>) {
        val root = JSONObject()
        for ((booking, rec) in records) {
            val obj = JSONObject().apply {
                put("firstSeenMs", rec.firstSeenMs)
                put("firstImminentMs", rec.firstImminentMs ?: JSONObject.NULL)
                put("dischargedAtMs", rec.dischargedAtMs ?: JSONObject.NULL)
                put("lastSeenMs", rec.lastSeenMs)
                put("lastStatus", rec.lastStatus)
                put("lastCategory", rec.lastCategory.name)
                put("lastProgressPercent", rec.lastProgressPercent)
                put("lastTransitionMs", rec.lastTransitionMs)
            }
            root.put(booking, obj)
        }
        AtomicJsonFile.writeObject(observationsFile, root)
    }

    @Synchronized
    override fun loadQueueHistory(): List<QueueSample> {
        val root = AtomicJsonFile.readObject(queueHistoryFile) ?: return emptyList()
        val arr = root.optJSONArray("samples") ?: return emptyList()
        val result = ArrayList<QueueSample>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            result.add(
                QueueSample(
                    timestampMs = o.optLong("timestampMs", 0L),
                    activeQueueLength = o.optInt("activeQueueLength", 0),
                    imminentCount = o.optInt("imminentCount", 0),
                    noGoHoldCount = o.optInt("noGoHoldCount", 0),
                    dischargedCount = o.optInt("dischargedCount", 0),
                    meanEstimatedWaitMin = o.optDouble("meanEstimatedWaitMin", 0.0)
                )
            )
        }
        return result
    }

    @Synchronized
    override fun saveQueueHistory(samples: List<QueueSample>) {
        val arr = JSONArray()
        for (sample in samples) {
            arr.put(
                JSONObject().apply {
                    put("timestampMs", sample.timestampMs)
                    put("activeQueueLength", sample.activeQueueLength)
                    put("imminentCount", sample.imminentCount)
                    put("noGoHoldCount", sample.noGoHoldCount)
                    put("dischargedCount", sample.dischargedCount)
                    put("meanEstimatedWaitMin", sample.meanEstimatedWaitMin)
                }
            )
        }
        AtomicJsonFile.writeObject(queueHistoryFile, JSONObject().put("samples", arr))
    }

    @Synchronized
    override fun loadCachedSnapshot(): QueueSnapshot? {
        val root = AtomicJsonFile.readObject(snapshotFile) ?: return null
        return try {
            val recordsArr = root.getJSONArray("records")
            val records = ArrayList<DetaineeRecord>(recordsArr.length())
            for (i in 0 until recordsArr.length()) {
                val r = recordsArr.getJSONObject(i)
                records.add(
                    DetaineeRecord(
                        bookingNumber = r.getString("bookingNumber"),
                        progressPercent = r.optInt("progressPercent", 0),
                        dischargeStatus = r.optString("dischargeStatus", ""),
                        rawDischargedFlag = r.optString("rawDischargedFlag", "NO"),
                        category = runCatching {
                            DischargeCategory.valueOf(r.getString("category"))
                        }.getOrDefault(DischargeCategory.ACTIVE_PROCESSING),
                        boardPage = r.optInt("boardPage", 1),
                        boardRowOnPage = r.optInt("boardRowOnPage", i + 1),
                        priorityRank = if (r.isNull("priorityRank")) null else r.optInt("priorityRank"),
                        estimatedMinutesRemaining = r.optInt("estMin", 0)..r.optInt("estMax", 0),
                        intakeDateIso = if (r.isNull("intakeDateIso")) null else r.optString("intakeDateIso"),
                        intakeAgeDays = if (r.isNull("intakeAgeDays")) null else r.optInt("intakeAgeDays")
                    )
                )
            }
            val s = root.getJSONObject("statistics")
            val qlObj = s.optJSONObject("queueLengthStats")
            val activeCountFallback = s.optInt("totalActivelyReleasingCount", 0)
            val recentSamples = mutableListOf<QueueSample>()
            val recentArr = qlObj?.optJSONArray("recentSamples")
            if (recentArr != null) {
                for (i in 0 until recentArr.length()) {
                    val o = recentArr.optJSONObject(i) ?: continue
                    recentSamples.add(
                        QueueSample(
                            timestampMs = o.optLong("timestampMs", 0L),
                            activeQueueLength = o.optInt("activeQueueLength", 0),
                            imminentCount = o.optInt("imminentCount", 0),
                            noGoHoldCount = o.optInt("noGoHoldCount", 0),
                            dischargedCount = o.optInt("dischargedCount", 0),
                            meanEstimatedWaitMin = o.optDouble("meanEstimatedWaitMin", 0.0)
                        )
                    )
                }
            }
            val queueLengthStats = if (qlObj != null) {
                QueueLengthStats(
                    sampleCount = qlObj.optInt("sampleCount", recentSamples.size),
                    currentLength = qlObj.optInt("currentLength", activeCountFallback),
                    meanLength = qlObj.optDouble("meanLength", activeCountFallback.toDouble()),
                    medianLength = qlObj.optDouble("medianLength", activeCountFallback.toDouble()),
                    minLength = qlObj.optInt("minLength", activeCountFallback),
                    maxLength = qlObj.optInt("maxLength", activeCountFallback),
                    stdDevLength = qlObj.optDouble("stdDevLength", 0.0),
                    deltaFromPrevious = if (qlObj.isNull("deltaFromPrevious")) null else qlObj.optInt("deltaFromPrevious"),
                    trendPerHour = if (qlObj.isNull("trendPerHour")) null else qlObj.optDouble("trendPerHour"),
                    recentSamples = recentSamples
                )
            } else {
                QueueLengthStats(
                    sampleCount = 1,
                    currentLength = activeCountFallback,
                    meanLength = activeCountFallback.toDouble(),
                    medianLength = activeCountFallback.toDouble(),
                    minLength = activeCountFallback,
                    maxLength = activeCountFallback,
                    stdDevLength = 0.0,
                    deltaFromPrevious = null,
                    trendPerHour = null,
                    recentSamples = emptyList()
                )
            }
            val stats = QueueStatistics(
                totalBoardCount = s.optInt("totalBoardCount", records.size),
                imminentCount = s.optInt("imminentCount", 0),
                activeProcessingCount = s.optInt("activeProcessingCount", 0),
                totalActivelyReleasingCount = activeCountFallback,
                noGoHoldCount = s.optInt("noGoHoldCount", 0),
                dischargedOnBoardCount = s.optInt("dischargedOnBoardCount", 0),
                queueLengthStats = queueLengthStats,
                meanEstimatedWaitMin = s.optDouble("meanEstimatedWaitMin", 0.0),
                medianEstimatedWaitMin = s.optDouble("medianEstimatedWaitMin", 0.0),
                iqrWaitMin = s.optInt("iqrLow", 0) to s.optInt("iqrHigh", 0),
                stdDevEstimatedWaitMin = s.optDouble("stdDevEstimatedWaitMin", 0.0),
                observedCompletedCount = s.optInt("observedCompletedCount", 0),
                observedMeanDurationMin = if (s.isNull("observedMeanDurationMin")) null else s.optDouble("observedMeanDurationMin"),
                observedMedianDurationMin = if (s.isNull("observedMedianDurationMin")) null else s.optDouble("observedMedianDurationMin"),
                observedMinDurationMin = if (s.isNull("observedMinDurationMin")) null else s.optInt("observedMinDurationMin"),
                observedMaxDurationMin = if (s.isNull("observedMaxDurationMin")) null else s.optInt("observedMaxDurationMin"),
                observedCi95HalfWidthMin = if (s.isNull("observedCi95HalfWidthMin")) null else s.optDouble("observedCi95HalfWidthMin"),
                observedImminentToExitCount = s.optInt("observedImminentToExitCount", 0),
                observedImminentToExitMeanMin = if (s.isNull("observedImminentToExitMeanMin")) null else s.optDouble("observedImminentToExitMeanMin"),
                releasesLastHour = s.optInt("releasesLastHour", 0),
                releasesLast3Hours = s.optInt("releasesLast3Hours", 0),
                estimatedClearanceHours = if (s.isNull("estimatedClearanceHours")) null else s.optDouble("estimatedClearanceHours"),
                noGoHoldRatePercent = s.optInt("noGoHoldRatePercent", 0),
                sameDayCount = s.optInt("sameDayCount", 0),
                sameDayPercent = s.optInt("sameDayPercent", 0),
                recent1To7DaysCount = s.optInt("recent1To7DaysCount", 0),
                longTermOver7DaysCount = s.optInt("longTermOver7DaysCount", 0),
                unknownIntakeDateCount = s.optInt("unknownIntakeDateCount", 0),
                activeStageBreakdown = jsonToIntMap(s.optJSONObject("activeStageBreakdown")),
                allStageBreakdown = jsonToIntMap(s.optJSONObject("allStageBreakdown")),
                breakAdvisory = parseBreakAdvisory(
                    obj = s.optJSONObject("breakAdvisory"),
                    imminentFallback = s.optInt("imminentCount", 0),
                    activeFallback = activeCountFallback
                )
            )
            QueueSnapshot(
                records = records,
                statistics = stats,
                officialBoardTimestamp = if (root.isNull("officialBoardTimestamp")) null else root.optString("officialBoardTimestamp"),
                fetchedAtMs = root.optLong("fetchedAtMs", 0L),
                totalPagesFetched = root.optInt("totalPagesFetched", 1),
                syncDurationMs = root.optLong("syncDurationMs", 0L),
                isFromOfflineCache = true
            )
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun saveCachedSnapshot(snapshot: QueueSnapshot) {
        val recordsArr = JSONArray()
        for (rec in snapshot.records) {
            recordsArr.put(
                JSONObject().apply {
                    put("bookingNumber", rec.bookingNumber)
                    put("progressPercent", rec.progressPercent)
                    put("dischargeStatus", rec.dischargeStatus)
                    put("rawDischargedFlag", rec.rawDischargedFlag)
                    put("category", rec.category.name)
                    put("boardPage", rec.boardPage)
                    put("boardRowOnPage", rec.boardRowOnPage)
                    put("priorityRank", rec.priorityRank ?: JSONObject.NULL)
                    put("estMin", rec.estimatedMinutesRemaining.first)
                    put("estMax", rec.estimatedMinutesRemaining.last)
                    put("intakeDateIso", rec.intakeDateIso ?: JSONObject.NULL)
                    put("intakeAgeDays", rec.intakeAgeDays ?: JSONObject.NULL)
                }
            )
        }
        val st = snapshot.statistics
        val ql = st.queueLengthStats
        val recentArr = JSONArray()
        for (sample in ql.recentSamples) {
            recentArr.put(
                JSONObject().apply {
                    put("timestampMs", sample.timestampMs)
                    put("activeQueueLength", sample.activeQueueLength)
                    put("imminentCount", sample.imminentCount)
                    put("noGoHoldCount", sample.noGoHoldCount)
                    put("dischargedCount", sample.dischargedCount)
                    put("meanEstimatedWaitMin", sample.meanEstimatedWaitMin)
                }
            )
        }
        val qlObj = JSONObject().apply {
            put("sampleCount", ql.sampleCount)
            put("currentLength", ql.currentLength)
            put("meanLength", ql.meanLength)
            put("medianLength", ql.medianLength)
            put("minLength", ql.minLength)
            put("maxLength", ql.maxLength)
            put("stdDevLength", ql.stdDevLength)
            put("deltaFromPrevious", ql.deltaFromPrevious ?: JSONObject.NULL)
            put("trendPerHour", ql.trendPerHour ?: JSONObject.NULL)
            put("recentSamples", recentArr)
        }
        val statsObj = JSONObject().apply {
            put("totalBoardCount", st.totalBoardCount)
            put("imminentCount", st.imminentCount)
            put("activeProcessingCount", st.activeProcessingCount)
            put("totalActivelyReleasingCount", st.totalActivelyReleasingCount)
            put("noGoHoldCount", st.noGoHoldCount)
            put("dischargedOnBoardCount", st.dischargedOnBoardCount)
            put("queueLengthStats", qlObj)
            put("meanEstimatedWaitMin", st.meanEstimatedWaitMin)
            put("medianEstimatedWaitMin", st.medianEstimatedWaitMin)
            put("iqrLow", st.iqrWaitMin.first)
            put("iqrHigh", st.iqrWaitMin.second)
            put("stdDevEstimatedWaitMin", st.stdDevEstimatedWaitMin)
            put("observedCompletedCount", st.observedCompletedCount)
            put("observedMeanDurationMin", st.observedMeanDurationMin ?: JSONObject.NULL)
            put("observedMedianDurationMin", st.observedMedianDurationMin ?: JSONObject.NULL)
            put("observedMinDurationMin", st.observedMinDurationMin ?: JSONObject.NULL)
            put("observedMaxDurationMin", st.observedMaxDurationMin ?: JSONObject.NULL)
            put("observedCi95HalfWidthMin", st.observedCi95HalfWidthMin ?: JSONObject.NULL)
            put("observedImminentToExitCount", st.observedImminentToExitCount)
            put("observedImminentToExitMeanMin", st.observedImminentToExitMeanMin ?: JSONObject.NULL)
            put("releasesLastHour", st.releasesLastHour)
            put("releasesLast3Hours", st.releasesLast3Hours)
            put("estimatedClearanceHours", st.estimatedClearanceHours ?: JSONObject.NULL)
            put("noGoHoldRatePercent", st.noGoHoldRatePercent)
            put("sameDayCount", st.sameDayCount)
            put("sameDayPercent", st.sameDayPercent)
            put("recent1To7DaysCount", st.recent1To7DaysCount)
            put("longTermOver7DaysCount", st.longTermOver7DaysCount)
            put("unknownIntakeDateCount", st.unknownIntakeDateCount)
            put("activeStageBreakdown", intMapToJson(st.activeStageBreakdown))
            put("allStageBreakdown", intMapToJson(st.allStageBreakdown))
            put("breakAdvisory", breakAdvisoryToJson(st.breakAdvisory))
        }
        val root = JSONObject().apply {
            put("records", recordsArr)
            put("statistics", statsObj)
            put("officialBoardTimestamp", snapshot.officialBoardTimestamp ?: JSONObject.NULL)
            put("fetchedAtMs", snapshot.fetchedAtMs)
            put("totalPagesFetched", snapshot.totalPagesFetched)
            put("syncDurationMs", snapshot.syncDurationMs)
        }
        AtomicJsonFile.writeObject(snapshotFile, root)
    }

    private fun intMapToJson(map: Map<String, Int>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        return obj
    }

    private fun jsonToIntMap(obj: JSONObject?): Map<String, Int> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, Int>(obj.length())
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            result[k] = obj.optInt(k, 0)
        }
        return result
    }

    private fun breakAdvisoryToJson(ba: VolunteerBreakAdvisory): JSONObject {
        return JSONObject().apply {
            put("status", ba.status.name)
            put("isPauseDetected", ba.isPauseDetected)
            put("isVerifiedByShiftHistory", ba.isVerifiedByShiftHistory)
            put("recommendedBreakMinMinutes", ba.recommendedBreakMinMinutes)
            put("recommendedBreakMaxMinutes", ba.recommendedBreakMaxMinutes)
            put("monitoringSpanMinutes", ba.monitoringSpanMinutes)
            put("minutesSinceLastDischarge", ba.minutesSinceLastDischarge ?: JSONObject.NULL)
            put("minutesSinceLastBoardActivity", ba.minutesSinceLastBoardActivity ?: JSONObject.NULL)
            put("nearestExpectedExitMinutes", ba.nearestExpectedExitMinutes ?: JSONObject.NULL)
            put("highestActiveProgressPercent", ba.highestActiveProgressPercent)
            put("longestActiveWaitObservedMinutes", ba.longestActiveWaitObservedMinutes)
            put("headline", ba.headline)
            put("guidance", ba.guidance)
            put("evidenceSummary", ba.evidenceSummary)
        }
    }

    private fun parseBreakAdvisory(
        obj: JSONObject?,
        imminentFallback: Int,
        activeFallback: Int
    ): VolunteerBreakAdvisory {
        if (obj == null) {
            return VolunteerBreakAdvisory.fallback(imminentFallback, activeFallback)
        }
        val status = runCatching {
            BreakWindowStatus.valueOf(obj.optString("status", BreakWindowStatus.SHORT_ROTATION_ONLY.name))
        }.getOrDefault(BreakWindowStatus.SHORT_ROTATION_ONLY)
        return VolunteerBreakAdvisory(
            status = status,
            isPauseDetected = obj.optBoolean("isPauseDetected", false),
            isVerifiedByShiftHistory = obj.optBoolean("isVerifiedByShiftHistory", false),
            recommendedBreakMinMinutes = obj.optInt("recommendedBreakMinMinutes", 0),
            recommendedBreakMaxMinutes = obj.optInt("recommendedBreakMaxMinutes", 0),
            monitoringSpanMinutes = obj.optInt("monitoringSpanMinutes", 0),
            minutesSinceLastDischarge = if (obj.isNull("minutesSinceLastDischarge")) null else obj.optInt("minutesSinceLastDischarge"),
            minutesSinceLastBoardActivity = if (obj.isNull("minutesSinceLastBoardActivity")) null else obj.optInt("minutesSinceLastBoardActivity"),
            nearestExpectedExitMinutes = if (obj.isNull("nearestExpectedExitMinutes")) null else obj.optInt("nearestExpectedExitMinutes"),
            highestActiveProgressPercent = obj.optInt("highestActiveProgressPercent", 0),
            longestActiveWaitObservedMinutes = obj.optInt("longestActiveWaitObservedMinutes", 0),
            headline = obj.optString("headline", ""),
            guidance = obj.optString("guidance", ""),
            evidenceSummary = obj.optString("evidenceSummary", "")
        )
    }
}

class WatchlistStore(private val baseDir: File) {
    constructor(context: Context) : this(context.filesDir)

    private val file: File get() = File(baseDir, "watchlist.json")

    @Synchronized
    fun load(): List<WatchlistEntry> {
        val root = AtomicJsonFile.readObject(file) ?: return emptyList()
        val arr = root.optJSONArray("entries") ?: return emptyList()
        val list = ArrayList<WatchlistEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val b = o.optString("bookingNumber", "").trim()
            if (b.isNotEmpty()) {
                list.add(
                    WatchlistEntry(
                        bookingNumber = b,
                        note = o.optString("note", ""),
                        addedAtMs = o.optLong("addedAtMs", 0L)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun save(entries: List<WatchlistEntry>) {
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject().apply {
                    put("bookingNumber", entry.bookingNumber)
                    put("note", entry.note)
                    put("addedAtMs", entry.addedAtMs)
                }
            )
        }
        AtomicJsonFile.writeObject(file, JSONObject().put("entries", arr))
    }
}

class PreferencesStore(private val baseDir: File) {
    constructor(context: Context) : this(context.filesDir)

    private val file: File get() = File(baseDir, "preferences.json")

    @Synchronized
    fun load(): AppPreferences {
        val obj = AtomicJsonFile.readObject(file) ?: return AppPreferences()
        val theme = runCatching {
            ThemePreference.valueOf(obj.optString("themePreference", ThemePreference.SYSTEM.name))
        }.getOrDefault(ThemePreference.SYSTEM)
        return AppPreferences(
            autoRefreshEnabled = obj.optBoolean("autoRefreshEnabled", false),
            keepScreenAwake = obj.optBoolean("keepScreenAwake", false),
            themePreference = theme,
            notifyWatchlistChanges = obj.optBoolean("notifyWatchlistChanges", true),
            notifyImminentReleases = obj.optBoolean("notifyImminentReleases", false),
            notifyQueueCleared = obj.optBoolean("notifyQueueCleared", false),
            backgroundWatchEnabled = obj.optBoolean("backgroundWatchEnabled", false)
        )
    }

    @Synchronized
    fun save(prefs: AppPreferences) {
        val obj = JSONObject().apply {
            put("autoRefreshEnabled", prefs.autoRefreshEnabled)
            put("keepScreenAwake", prefs.keepScreenAwake)
            put("themePreference", prefs.themePreference.name)
            put("notifyWatchlistChanges", prefs.notifyWatchlistChanges)
            put("notifyImminentReleases", prefs.notifyImminentReleases)
            put("notifyQueueCleared", prefs.notifyQueueCleared)
            put("backgroundWatchEnabled", prefs.backgroundWatchEnabled)
        }
        AtomicJsonFile.writeObject(file, obj)
    }
}
