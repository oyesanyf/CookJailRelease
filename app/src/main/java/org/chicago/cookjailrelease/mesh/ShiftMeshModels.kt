package org.chicago.cookjailrelease.mesh

import org.chicago.cookjailrelease.model.BreakWindowStatus
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.QueueLengthStats
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.QueueStatistics
import org.chicago.cookjailrelease.model.VolunteerBreakAdvisory
import org.json.JSONArray
import org.json.JSONObject

enum class MeshTransportState {
    OFF,
    PERMISSION_REQUIRED,
    BLUETOOTH_DISABLED,
    UNSUPPORTED,
    ACTIVE
}

enum class VolunteerShiftBeacon(val label: String, val wireText: String) {
    COVERING_DOOR("Covering Div 5 Door", "[Div5] Covering Division 5 exit door right now."),
    NEED_BREAK_COVER("Taking Break — Need Cover", "[Div5] Stepping away for a short break — can someone cover Div 5?"),
    HAVE_SUPPLIES("Have Coats / CTA Cards", "[Div5] Supplies ready outside Division 5 (warm gear / CTA cards / water)."),
    IMMINENT_OUTSIDE("Watching Imminent Exits", "[Div5] Active exits coming out now — volunteers standing by at the door.")
}

/**
 * Automated Division 5 break announcements posted to Nearby Bluetooth Chat when a volunteer
 * starts, finishes, cancels, or is called back early from a guarded break.
 * Strictly public shift coordination text; never contains private watchlists or notes.
 */
object MeshBreakAnnouncement {
    fun started(durationMin: Int, returnTimeLabel: String? = null): String {
        val safeMin = durationMin.coerceIn(5, 60)
        val cleanReturn = returnTimeLabel?.trim().orEmpty()
        return if (cleanReturn.isNotEmpty()) {
            "[Div5] Taking a ${safeMin}-min break (back ~$cleanReturn). Guarded exit alerts ON — can someone cover Div 5?"
        } else {
            "[Div5] Taking a ${safeMin}-min break. Guarded exit alerts ON — can someone cover Div 5?"
        }
    }

    fun returned(): String = "[Div5] Back at Division 5 from break."

    fun completed(durationMin: Int): String {
        val safeMin = durationMin.coerceIn(5, 60)
        return "[Div5] ${safeMin}-min break finished — heading back to Division 5."
    }

    fun interrupted(imminentCount: Int): String {
        val count = imminentCount.coerceAtLeast(1)
        val suffix = if (count == 1) "" else "s"
        return "[Div5] Break cut short — $count imminent release$suffix posted! Heading back to Division 5."
    }
}

data class MeshPeer(
    val peerIdHex: String,
    val handle: String,
    val rssi: Int,
    val lastSeenMs: Long
)

data class MeshShiftMessage(
    val id: String,
    val senderIdHex: String,
    val senderHandle: String,
    val text: String,
    val timestampMs: Long,
    val hopCount: Int,
    val isFromSelf: Boolean
)

/**
 * Strictly public Cook County board summary relayed over BLE mesh to nearby offline phones.
 * Privacy invariant: NEVER contains private watchlists, user notes, or search queries.
 */
data class MeshQueueSummary(
    val officialBoardTimestamp: String?,
    val fetchedAtMs: Long,
    val totalPagesFetched: Int,
    val totalBoardCount: Int,
    val imminentCount: Int,
    val activeProcessingCount: Int,
    val noGoHoldCount: Int,
    val dischargedOnBoardCount: Int,
    val meanEstimatedWaitMin: Int,
    val medianEstimatedWaitMin: Int,
    val iqrLowMin: Int,
    val iqrHighMin: Int,
    val releasesLastHour: Int,
    val breakStatus: BreakWindowStatus,
    val breakMinMinutes: Int,
    val breakMaxMinutes: Int,
    val breakHeadline: String,
    val imminentBookings: List<String>,
    val relayedByHandle: String = "",
    val hopCount: Int = 0
) {
    companion object {
        const val WIRE_PREFIX = "[CCRM-SNAP-v1]"

        fun fromPublicSnapshot(snapshot: QueueSnapshot): MeshQueueSummary {
            val st = snapshot.statistics
            val ba = st.breakAdvisory
            val imminentIds = snapshot.records
                .asSequence()
                .filter { it.category == DischargeCategory.IMMINENT }
                .map { it.bookingNumber }
                .take(8)
                .toList()

            return MeshQueueSummary(
                officialBoardTimestamp = snapshot.officialBoardTimestamp,
                fetchedAtMs = snapshot.fetchedAtMs,
                totalPagesFetched = snapshot.totalPagesFetched,
                totalBoardCount = st.totalBoardCount,
                imminentCount = st.imminentCount,
                activeProcessingCount = st.activeProcessingCount,
                noGoHoldCount = st.noGoHoldCount,
                dischargedOnBoardCount = st.dischargedOnBoardCount,
                meanEstimatedWaitMin = st.meanEstimatedWaitMin.toInt(),
                medianEstimatedWaitMin = st.medianEstimatedWaitMin.toInt(),
                iqrLowMin = st.iqrWaitMin.first,
                iqrHighMin = st.iqrWaitMin.second,
                releasesLastHour = st.releasesLastHour,
                breakStatus = ba.status,
                breakMinMinutes = ba.recommendedBreakMinMinutes,
                breakMaxMinutes = ba.recommendedBreakMaxMinutes,
                breakHeadline = ba.headline.take(72),
                imminentBookings = imminentIds
            )
        }

        fun decodeWireMessage(
            wireText: String,
            senderHandle: String,
            hopCount: Int
        ): MeshQueueSummary? {
            if (!wireText.startsWith(WIRE_PREFIX)) return null
            val jsonPart = wireText.removePrefix(WIRE_PREFIX).trim()
            return try {
                val obj = JSONObject(jsonPart)
                val iqrArr = obj.optJSONArray("iqr")
                val iqrLow = iqrArr?.optInt(0, 0) ?: 0
                val iqrHigh = iqrArr?.optInt(1, 0) ?: 0
                val ibArr = obj.optJSONArray("ib")
                val ib = mutableListOf<String>()
                if (ibArr != null) {
                    for (i in 0 until ibArr.length().coerceAtMost(8)) {
                        val v = ibArr.optString(i, "").trim()
                        if (v.isNotEmpty() && v.all { it.isDigit() }) {
                            ib.add(v)
                        }
                    }
                }
                val brk = runCatching {
                    BreakWindowStatus.valueOf(obj.optString("brk", BreakWindowStatus.SHORT_ROTATION_ONLY.name))
                }.getOrDefault(BreakWindowStatus.SHORT_ROTATION_ONLY)

                MeshQueueSummary(
                    officialBoardTimestamp = if (obj.isNull("t")) null else obj.optString("t").takeIf { it.isNotBlank() },
                    fetchedAtMs = obj.optLong("f", 0L),
                    totalPagesFetched = obj.optInt("p", 1).coerceAtLeast(1),
                    totalBoardCount = obj.optInt("tot", 0).coerceAtLeast(0),
                    imminentCount = obj.optInt("imm", 0).coerceAtLeast(0),
                    activeProcessingCount = obj.optInt("rev", 0).coerceAtLeast(0),
                    noGoHoldCount = obj.optInt("nogo", 0).coerceAtLeast(0),
                    dischargedOnBoardCount = obj.optInt("dis", 0).coerceAtLeast(0),
                    meanEstimatedWaitMin = obj.optInt("mw", 0).coerceAtLeast(0),
                    medianEstimatedWaitMin = obj.optInt("mdw", 0).coerceAtLeast(0),
                    iqrLowMin = iqrLow.coerceAtLeast(0),
                    iqrHighMin = iqrHigh.coerceAtLeast(0),
                    releasesLastHour = obj.optInt("rlh", 0).coerceAtLeast(0),
                    breakStatus = brk,
                    breakMinMinutes = obj.optInt("bmin", 0).coerceAtLeast(0),
                    breakMaxMinutes = obj.optInt("bmax", 0).coerceAtLeast(0),
                    breakHeadline = obj.optString("bhead", ""),
                    imminentBookings = ib,
                    relayedByHandle = senderHandle,
                    hopCount = hopCount
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun toWireMessage(): String {
        val obj = JSONObject().apply {
            put("t", officialBoardTimestamp ?: JSONObject.NULL)
            put("f", fetchedAtMs)
            put("p", totalPagesFetched)
            put("tot", totalBoardCount)
            put("imm", imminentCount)
            put("rev", activeProcessingCount)
            put("nogo", noGoHoldCount)
            put("dis", dischargedOnBoardCount)
            put("mw", meanEstimatedWaitMin)
            put("mdw", medianEstimatedWaitMin)
            put("iqr", JSONArray().put(iqrLowMin).put(iqrHighMin))
            put("rlh", releasesLastHour)
            put("brk", breakStatus.name)
            put("bmin", breakMinMinutes)
            put("bmax", breakMaxMinutes)
            put("bhead", breakHeadline.take(72))
            val ibArr = JSONArray()
            imminentBookings.take(8).forEach { ibArr.put(it) }
            put("ib", ibArr)
        }
        return WIRE_PREFIX + obj.toString()
    }

    fun toRelayedQueueSnapshot(): QueueSnapshot {
        val activeTotal = imminentCount + activeProcessingCount
        val imminentRecords = imminentBookings.mapIndexed { idx, booking ->
            DetaineeRecord(
                bookingNumber = booking,
                progressPercent = 100,
                dischargeStatus = "Being Discharged (via Local Mesh)",
                rawDischargedFlag = "NO",
                category = DischargeCategory.IMMINENT,
                boardPage = 1,
                boardRowOnPage = idx + 1,
                priorityRank = idx + 1,
                estimatedMinutesRemaining = 5..30,
                intakeDateIso = null,
                intakeAgeDays = null
            )
        }
        val isPause = breakStatus == BreakWindowStatus.EXTENDED_BREAK_QUEUE_CLEAR ||
            breakStatus == BreakWindowStatus.PAUSE_RECOMMENDED_BREAK
        val advisory = VolunteerBreakAdvisory(
            status = breakStatus,
            isPauseDetected = isPause,
            isVerifiedByShiftHistory = false,
            recommendedBreakMinMinutes = breakMinMinutes,
            recommendedBreakMaxMinutes = breakMaxMinutes,
            monitoringSpanMinutes = 0,
            minutesSinceLastDischarge = null,
            minutesSinceLastBoardActivity = null,
            nearestExpectedExitMinutes = if (imminentCount > 0) 5 else if (activeTotal == 0) null else meanEstimatedWaitMin,
            highestActiveProgressPercent = if (imminentCount > 0) 100 else 0,
            longestActiveWaitObservedMinutes = 0,
            headline = breakHeadline.ifBlank { VolunteerBreakAdvisory.fallback(imminentCount, activeTotal).headline },
            guidance = "Relayed over local Bluetooth mesh from ${relayedByHandle.ifBlank { "nearby volunteer" }} ($hopCount hop${if (hopCount == 1) "" else "s"}). Reconnect to cellular when available for full row details.",
            evidenceSummary = "$imminentCount imminent • $activeProcessingCount reviewing • $noGoHoldCount NO GO • Via Local Mesh"
        )
        val nonDischarged = activeTotal + noGoHoldCount
        val holdRate = if (nonDischarged == 0) 0 else ((noGoHoldCount.toDouble() / nonDischarged) * 100.0).toInt()
        val stats = QueueStatistics(
            totalBoardCount = totalBoardCount,
            imminentCount = imminentCount,
            activeProcessingCount = activeProcessingCount,
            totalActivelyReleasingCount = activeTotal,
            noGoHoldCount = noGoHoldCount,
            dischargedOnBoardCount = dischargedOnBoardCount,
            queueLengthStats = QueueLengthStats(
                sampleCount = 1,
                currentLength = activeTotal,
                meanLength = activeTotal.toDouble(),
                medianLength = activeTotal.toDouble(),
                minLength = activeTotal,
                maxLength = activeTotal,
                stdDevLength = 0.0,
                deltaFromPrevious = null,
                trendPerHour = null,
                recentSamples = emptyList()
            ),
            meanEstimatedWaitMin = meanEstimatedWaitMin.toDouble(),
            medianEstimatedWaitMin = medianEstimatedWaitMin.toDouble(),
            iqrWaitMin = iqrLowMin to iqrHighMin,
            stdDevEstimatedWaitMin = 0.0,
            observedCompletedCount = 0,
            observedMeanDurationMin = null,
            observedMedianDurationMin = null,
            observedMinDurationMin = null,
            observedMaxDurationMin = null,
            observedCi95HalfWidthMin = null,
            observedImminentToExitCount = 0,
            observedImminentToExitMeanMin = null,
            releasesLastHour = releasesLastHour,
            releasesLast3Hours = releasesLastHour,
            estimatedClearanceHours = if (activeTotal == 0) 0.0 else if (releasesLastHour > 0) activeTotal.toDouble() / releasesLastHour else null,
            noGoHoldRatePercent = holdRate,
            sameDayCount = 0,
            sameDayPercent = 0,
            recent1To7DaysCount = 0,
            longTermOver7DaysCount = 0,
            unknownIntakeDateCount = activeTotal,
            activeStageBreakdown = buildMap {
                if (imminentCount > 0) put("Being Discharged", imminentCount)
                if (activeProcessingCount > 0) put("Reviewing for Discharge", activeProcessingCount)
            },
            allStageBreakdown = buildMap {
                if (imminentCount > 0) put("Being Discharged", imminentCount)
                if (activeProcessingCount > 0) put("Reviewing for Discharge", activeProcessingCount)
                if (noGoHoldCount > 0) put("NO GO / Hold", noGoHoldCount)
                if (dischargedOnBoardCount > 0) put("Discharged", dischargedOnBoardCount)
            },
            breakAdvisory = advisory
        )
        return QueueSnapshot(
            records = imminentRecords,
            statistics = stats,
            officialBoardTimestamp = officialBoardTimestamp,
            fetchedAtMs = fetchedAtMs,
            totalPagesFetched = totalPagesFetched,
            syncDurationMs = 1L,
            isFromOfflineCache = true,
            transitions = emptyList()
        )
    }
}
