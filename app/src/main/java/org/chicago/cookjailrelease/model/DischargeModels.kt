package org.chicago.cookjailrelease.model

enum class DischargeCategory {
    IMMINENT,
    ACTIVE_PROCESSING,
    NO_GO_HOLD,
    DISCHARGED
}

enum class SortOrder {
    RELEASE_PRIORITY,
    BOARD_ORDER,
    BOOKING_NUMBER_DESC
}

enum class FilterCategory {
    ALL,
    IMMINENT,
    ACTIVE_PROCESSING,
    NO_GO_HOLD,
    DISCHARGED,
    WATCHED
}

enum class ThemePreference {
    SYSTEM,
    NIGHT_SHIFT,
    DAYLIGHT
}

data class DetaineeRecord(
    val bookingNumber: String,
    val progressPercent: Int,
    val dischargeStatus: String,
    val rawDischargedFlag: String,
    val category: DischargeCategory,
    val boardPage: Int,
    val boardRowOnPage: Int,
    val priorityRank: Int?,
    val estimatedMinutesRemaining: IntRange,
    val intakeDateIso: String?,
    val intakeAgeDays: Int?
) {
    val isDischarged: Boolean
        get() = category == DischargeCategory.DISCHARGED

    val isNoGoHold: Boolean
        get() = category == DischargeCategory.NO_GO_HOLD

    val isActivelyReleasing: Boolean
        get() = category == DischargeCategory.IMMINENT || category == DischargeCategory.ACTIVE_PROCESSING
}

data class ObservationRecord(
    val bookingNumber: String,
    val firstSeenMs: Long,
    val firstImminentMs: Long?,
    val dischargedAtMs: Long?,
    val lastSeenMs: Long,
    val lastStatus: String,
    val lastCategory: DischargeCategory,
    val lastProgressPercent: Int,
    val lastTransitionMs: Long = firstSeenMs
)

enum class BreakWindowStatus {
    EXTENDED_BREAK_QUEUE_CLEAR,
    PAUSE_RECOMMENDED_BREAK,
    SHORT_ROTATION_ONLY,
    STAY_POSTED_ACTIVE_EXITS
}

data class VolunteerBreakAdvisory(
    val status: BreakWindowStatus,
    val isPauseDetected: Boolean,
    val isVerifiedByShiftHistory: Boolean,
    val recommendedBreakMinMinutes: Int,
    val recommendedBreakMaxMinutes: Int,
    val monitoringSpanMinutes: Int,
    val minutesSinceLastDischarge: Int?,
    val minutesSinceLastBoardActivity: Int?,
    val nearestExpectedExitMinutes: Int?,
    val highestActiveProgressPercent: Int,
    val longestActiveWaitObservedMinutes: Int,
    val headline: String,
    val guidance: String,
    val evidenceSummary: String
) {
    companion object {
        fun fallback(imminentCount: Int, activeCount: Int): VolunteerBreakAdvisory {
            return when {
                activeCount == 0 -> VolunteerBreakAdvisory(
                    status = BreakWindowStatus.EXTENDED_BREAK_QUEUE_CLEAR,
                    isPauseDetected = true,
                    isVerifiedByShiftHistory = true,
                    recommendedBreakMinMinutes = 30,
                    recommendedBreakMaxMinutes = 60,
                    monitoringSpanMinutes = 0,
                    minutesSinceLastDischarge = null,
                    minutesSinceLastBoardActivity = null,
                    nearestExpectedExitMinutes = null,
                    highestActiveProgressPercent = 0,
                    longestActiveWaitObservedMinutes = 0,
                    headline = "Queue Clear — Good Time for a Break",
                    guidance = "0 active releases pending. Safe for a 30–60 min break; keep Shift Mode on to alert if new paperwork starts.",
                    evidenceSummary = "0 active releases pending"
                )
                imminentCount > 0 -> VolunteerBreakAdvisory(
                    status = BreakWindowStatus.STAY_POSTED_ACTIVE_EXITS,
                    isPauseDetected = false,
                    isVerifiedByShiftHistory = true,
                    recommendedBreakMinMinutes = 0,
                    recommendedBreakMaxMinutes = 0,
                    monitoringSpanMinutes = 0,
                    minutesSinceLastDischarge = null,
                    minutesSinceLastBoardActivity = null,
                    nearestExpectedExitMinutes = 5,
                    highestActiveProgressPercent = 100,
                    longestActiveWaitObservedMinutes = 0,
                    headline = "Stay Posted — Active Exits Soon",
                    guidance = "$imminentCount detainee(s) in Being Discharged / final stage (est. 5–30 min exit). Hold off on breaks.",
                    evidenceSummary = "$imminentCount imminent exit(s) active"
                )
                else -> VolunteerBreakAdvisory(
                    status = BreakWindowStatus.SHORT_ROTATION_ONLY,
                    isPauseDetected = false,
                    isVerifiedByShiftHistory = false,
                    recommendedBreakMinMinutes = 10,
                    recommendedBreakMaxMinutes = 15,
                    monitoringSpanMinutes = 0,
                    minutesSinceLastDischarge = null,
                    minutesSinceLastBoardActivity = null,
                    nearestExpectedExitMinutes = 45,
                    highestActiveProgressPercent = 0,
                    longestActiveWaitObservedMinutes = 0,
                    headline = "Short Tag-Team Rotation Only (10–15 Min)",
                    guidance = "Refresh to gather live shift activity before taking a longer break.",
                    evidenceSummary = "$activeCount actively reviewing"
                )
            }
        }
    }
}

data class BookingTransition(
    val bookingNumber: String,
    val previousCategory: DischargeCategory?,
    val newCategory: DischargeCategory,
    val previousStatus: String?,
    val newStatus: String,
    val progressPercent: Int
)

data class QueueSample(
    val timestampMs: Long,
    val activeQueueLength: Int,
    val imminentCount: Int,
    val noGoHoldCount: Int,
    val dischargedCount: Int,
    val meanEstimatedWaitMin: Double
)

data class QueueLengthStats(
    val sampleCount: Int,
    val currentLength: Int,
    val meanLength: Double,
    val medianLength: Double,
    val minLength: Int,
    val maxLength: Int,
    val stdDevLength: Double,
    val deltaFromPrevious: Int?,
    val trendPerHour: Double?,
    val recentSamples: List<QueueSample>
)

data class QueueStatistics(
    val totalBoardCount: Int,
    val imminentCount: Int,
    val activeProcessingCount: Int,
    val totalActivelyReleasingCount: Int,
    val noGoHoldCount: Int,
    val dischargedOnBoardCount: Int,

    // Longitudinal queue length statistics (mean/avg queue length, peak, trend, sparkline)
    val queueLengthStats: QueueLengthStats,

    // Cross-sectional wait estimates across actively releasing detainees only (minutes)
    val meanEstimatedWaitMin: Double,
    val medianEstimatedWaitMin: Double,
    val iqrWaitMin: Pair<Int, Int>,
    val stdDevEstimatedWaitMin: Double,

    // Longitudinal empirical turnaround metrics from local shift tracking (minutes)
    val observedCompletedCount: Int,
    val observedMeanDurationMin: Double?,
    val observedMedianDurationMin: Double?,
    val observedMinDurationMin: Int?,
    val observedMaxDurationMin: Int?,
    val observedCi95HalfWidthMin: Double?,
    val observedImminentToExitCount: Int,
    val observedImminentToExitMeanMin: Double?,

    // Operational flow & hold rates
    val releasesLastHour: Int,
    val releasesLast3Hours: Int,
    val estimatedClearanceHours: Double?,
    val noGoHoldRatePercent: Int,

    // Intake cohort breakdown (actively releasing detainees)
    val sameDayCount: Int,
    val sameDayPercent: Int,
    val recent1To7DaysCount: Int,
    val longTermOver7DaysCount: Int,
    val unknownIntakeDateCount: Int,

    // Stage breakdowns sorted by count descending
    val activeStageBreakdown: Map<String, Int>,
    val allStageBreakdown: Map<String, Int>,

    // Activity-based volunteer break window advisor
    val breakAdvisory: VolunteerBreakAdvisory = VolunteerBreakAdvisory.fallback(
        imminentCount = imminentCount,
        activeCount = totalActivelyReleasingCount
    )
)

data class QueueSnapshot(
    val records: List<DetaineeRecord>,
    val statistics: QueueStatistics,
    val officialBoardTimestamp: String?,
    val fetchedAtMs: Long,
    val totalPagesFetched: Int,
    val syncDurationMs: Long,
    val isFromOfflineCache: Boolean = false,
    val transitions: List<BookingTransition> = emptyList()
)

data class WatchlistEntry(
    val bookingNumber: String,
    val note: String = "",
    val addedAtMs: Long = System.currentTimeMillis()
)

data class AppPreferences(
    val autoRefreshEnabled: Boolean = false,
    val keepScreenAwake: Boolean = false,
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val notifyWatchlistChanges: Boolean = true,
    val notifyImminentReleases: Boolean = false,
    val notifyQueueCleared: Boolean = false,
    val backgroundWatchEnabled: Boolean = false
)
