import Foundation

public enum DischargeCategory: String, Codable, CaseIterable, Sendable {
    case imminent = "IMMINENT"
    case activeProcessing = "ACTIVE_PROCESSING"
    case noGoHold = "NO_GO_HOLD"
    case discharged = "DISCHARGED"
}

public enum QueueSortOrder: String, CaseIterable, Sendable {
    case releasePriority = "Release Priority"
    case boardOrder = "Official Board Page"
    case bookingNumberDesc = "Newest Booking #"
}

public enum FilterCategory: String, CaseIterable, Sendable {
    case all = "All"
    case imminent = "Imminent"
    case activeProcessing = "Reviewing"
    case noGoHold = "No Go / Hold"
    case discharged = "Discharged"
    case watched = "Watched"
}

public enum ThemePreference: String, Codable, CaseIterable, Sendable {
    case system = "SYSTEM"
    case nightShift = "NIGHT_SHIFT"
    case daylight = "DAYLIGHT"

    public var displayName: String {
        switch self {
        case .system: return "System"
        case .nightShift: return "Night Shift"
        case .daylight: return "Daylight"
        }
    }
}

public struct WaitWindow: Codable, Equatable, Sendable {
    public let minMinutes: Int
    public let maxMinutes: Int

    public init(minMinutes: Int, maxMinutes: Int) {
        self.minMinutes = minMinutes
        self.maxMinutes = maxMinutes
    }

    public var midpoint: Double {
        Double(minMinutes + maxMinutes) / 2.0
    }
}

public struct DetaineeRecord: Codable, Identifiable, Equatable, Sendable {
    public var id: String { bookingNumber }

    public let bookingNumber: String
    public let progressPercent: Int
    public let dischargeStatus: String
    public let rawDischargedFlag: String
    public let category: DischargeCategory
    public let boardPage: Int
    public let boardRowOnPage: Int
    public let priorityRank: Int?
    public let estimatedMinutesRemaining: WaitWindow
    public let intakeDateIso: String?
    public let intakeAgeDays: Int?

    public init(
        bookingNumber: String,
        progressPercent: Int,
        dischargeStatus: String,
        rawDischargedFlag: String,
        category: DischargeCategory,
        boardPage: Int,
        boardRowOnPage: Int,
        priorityRank: Int?,
        estimatedMinutesRemaining: WaitWindow,
        intakeDateIso: String?,
        intakeAgeDays: Int?
    ) {
        self.bookingNumber = bookingNumber
        self.progressPercent = progressPercent
        self.dischargeStatus = dischargeStatus
        self.rawDischargedFlag = rawDischargedFlag
        self.category = category
        self.boardPage = boardPage
        self.boardRowOnPage = boardRowOnPage
        self.priorityRank = priorityRank
        self.estimatedMinutesRemaining = estimatedMinutesRemaining
        self.intakeDateIso = intakeDateIso
        self.intakeAgeDays = intakeAgeDays
    }

    public var isDischarged: Bool { category == .discharged }
    public var isNoGoHold: Bool { category == .noGoHold }
    public var isActivelyReleasing: Bool {
        category == .imminent || category == .activeProcessing
    }
}

public struct ObservationRecord: Codable, Equatable, Sendable {
    public let bookingNumber: String
    public let firstSeenMs: Int64
    public let firstImminentMs: Int64?
    public let dischargedAtMs: Int64?
    public let lastSeenMs: Int64
    public let lastStatus: String
    public let lastCategory: DischargeCategory
    public let lastProgressPercent: Int

    public init(
        bookingNumber: String,
        firstSeenMs: Int64,
        firstImminentMs: Int64?,
        dischargedAtMs: Int64?,
        lastSeenMs: Int64,
        lastStatus: String,
        lastCategory: DischargeCategory,
        lastProgressPercent: Int
    ) {
        self.bookingNumber = bookingNumber
        self.firstSeenMs = firstSeenMs
        self.firstImminentMs = firstImminentMs
        self.dischargedAtMs = dischargedAtMs
        self.lastSeenMs = lastSeenMs
        self.lastStatus = lastStatus
        self.lastCategory = lastCategory
        self.lastProgressPercent = lastProgressPercent
    }
}

public struct BookingTransition: Codable, Equatable, Sendable {
    public let bookingNumber: String
    public let previousCategory: DischargeCategory?
    public let newCategory: DischargeCategory
    public let previousStatus: String?
    public let newStatus: String
    public let progressPercent: Int

    public init(
        bookingNumber: String,
        previousCategory: DischargeCategory?,
        newCategory: DischargeCategory,
        previousStatus: String?,
        newStatus: String,
        progressPercent: Int
    ) {
        self.bookingNumber = bookingNumber
        self.previousCategory = previousCategory
        self.newCategory = newCategory
        self.previousStatus = previousStatus
        self.newStatus = newStatus
        self.progressPercent = progressPercent
    }
}

public struct QueueSample: Codable, Identifiable, Equatable, Sendable {
    public var id: Int64 { timestampMs }

    public let timestampMs: Int64
    public let activeQueueLength: Int
    public let imminentCount: Int
    public let noGoHoldCount: Int
    public let dischargedCount: Int
    public let meanEstimatedWaitMin: Double

    public init(
        timestampMs: Int64,
        activeQueueLength: Int,
        imminentCount: Int,
        noGoHoldCount: Int,
        dischargedCount: Int,
        meanEstimatedWaitMin: Double
    ) {
        self.timestampMs = timestampMs
        self.activeQueueLength = activeQueueLength
        self.imminentCount = imminentCount
        self.noGoHoldCount = noGoHoldCount
        self.dischargedCount = dischargedCount
        self.meanEstimatedWaitMin = meanEstimatedWaitMin
    }
}

public struct QueueLengthStats: Codable, Equatable, Sendable {
    public let sampleCount: Int
    public let currentLength: Int
    public let meanLength: Double
    public let medianLength: Double
    public let minLength: Int
    public let maxLength: Int
    public let stdDevLength: Double
    public let deltaFromPrevious: Int?
    public let trendPerHour: Double?
    public let recentSamples: [QueueSample]

    public init(
        sampleCount: Int,
        currentLength: Int,
        meanLength: Double,
        medianLength: Double,
        minLength: Int,
        maxLength: Int,
        stdDevLength: Double,
        deltaFromPrevious: Int?,
        trendPerHour: Double?,
        recentSamples: [QueueSample]
    ) {
        self.sampleCount = sampleCount
        self.currentLength = currentLength
        self.meanLength = meanLength
        self.medianLength = medianLength
        self.minLength = minLength
        self.maxLength = maxLength
        self.stdDevLength = stdDevLength
        self.deltaFromPrevious = deltaFromPrevious
        self.trendPerHour = trendPerHour
        self.recentSamples = recentSamples
    }
}

public struct StageCount: Codable, Identifiable, Equatable, Sendable {
    public var id: String { stage }
    public let stage: String
    public let count: Int

    public init(stage: String, count: Int) {
        self.stage = stage
        self.count = count
    }
}

public struct QueueStatistics: Codable, Equatable, Sendable {
    public let totalBoardCount: Int
    public let imminentCount: Int
    public let activeProcessingCount: Int
    public let totalActivelyReleasingCount: Int
    public let noGoHoldCount: Int
    public let dischargedOnBoardCount: Int

    public let queueLengthStats: QueueLengthStats

    // Cross-sectional wait estimates across actively releasing detainees (minutes)
    public let meanEstimatedWaitMin: Double
    public let medianEstimatedWaitMin: Double
    public let iqrLowMin: Int
    public let iqrHighMin: Int
    public let stdDevEstimatedWaitMin: Double

    // Empirical longitudinal turnaround metrics (minutes)
    public let observedCompletedCount: Int
    public let observedMeanDurationMin: Double?
    public let observedMedianDurationMin: Double?
    public let observedMinDurationMin: Int?
    public let observedMaxDurationMin: Int?
    public let observedCi95HalfWidthMin: Double?
    public let observedImminentToExitCount: Int
    public let observedImminentToExitMeanMin: Double?

    // Operational flow & hold rates
    public let releasesLastHour: Int
    public let releasesLast3Hours: Int
    public let estimatedClearanceHours: Double?
    public let noGoHoldRatePercent: Int

    // Intake cohort breakdown (actively releasing detainees)
    public let sameDayCount: Int
    public let sameDayPercent: Int
    public let recent1To7DaysCount: Int
    public let longTermOver7DaysCount: Int
    public let unknownIntakeDateCount: Int

    // Stage breakdowns sorted descending by count
    public let activeStageBreakdown: [StageCount]
    public let allStageBreakdown: [StageCount]

    public init(
        totalBoardCount: Int,
        imminentCount: Int,
        activeProcessingCount: Int,
        totalActivelyReleasingCount: Int,
        noGoHoldCount: Int,
        dischargedOnBoardCount: Int,
        queueLengthStats: QueueLengthStats,
        meanEstimatedWaitMin: Double,
        medianEstimatedWaitMin: Double,
        iqrLowMin: Int,
        iqrHighMin: Int,
        stdDevEstimatedWaitMin: Double,
        observedCompletedCount: Int,
        observedMeanDurationMin: Double?,
        observedMedianDurationMin: Double?,
        observedMinDurationMin: Int?,
        observedMaxDurationMin: Int?,
        observedCi95HalfWidthMin: Double?,
        observedImminentToExitCount: Int,
        observedImminentToExitMeanMin: Double?,
        releasesLastHour: Int,
        releasesLast3Hours: Int,
        estimatedClearanceHours: Double?,
        noGoHoldRatePercent: Int,
        sameDayCount: Int,
        sameDayPercent: Int,
        recent1To7DaysCount: Int,
        longTermOver7DaysCount: Int,
        unknownIntakeDateCount: Int,
        activeStageBreakdown: [StageCount],
        allStageBreakdown: [StageCount]
    ) {
        self.totalBoardCount = totalBoardCount
        self.imminentCount = imminentCount
        self.activeProcessingCount = activeProcessingCount
        self.totalActivelyReleasingCount = totalActivelyReleasingCount
        self.noGoHoldCount = noGoHoldCount
        self.dischargedOnBoardCount = dischargedOnBoardCount
        self.queueLengthStats = queueLengthStats
        self.meanEstimatedWaitMin = meanEstimatedWaitMin
        self.medianEstimatedWaitMin = medianEstimatedWaitMin
        self.iqrLowMin = iqrLowMin
        self.iqrHighMin = iqrHighMin
        self.stdDevEstimatedWaitMin = stdDevEstimatedWaitMin
        self.observedCompletedCount = observedCompletedCount
        self.observedMeanDurationMin = observedMeanDurationMin
        self.observedMedianDurationMin = observedMedianDurationMin
        self.observedMinDurationMin = observedMinDurationMin
        self.observedMaxDurationMin = observedMaxDurationMin
        self.observedCi95HalfWidthMin = observedCi95HalfWidthMin
        self.observedImminentToExitCount = observedImminentToExitCount
        self.observedImminentToExitMeanMin = observedImminentToExitMeanMin
        self.releasesLastHour = releasesLastHour
        self.releasesLast3Hours = releasesLast3Hours
        self.estimatedClearanceHours = estimatedClearanceHours
        self.noGoHoldRatePercent = noGoHoldRatePercent
        self.sameDayCount = sameDayCount
        self.sameDayPercent = sameDayPercent
        self.recent1To7DaysCount = recent1To7DaysCount
        self.longTermOver7DaysCount = longTermOver7DaysCount
        self.unknownIntakeDateCount = unknownIntakeDateCount
        self.activeStageBreakdown = activeStageBreakdown
        self.allStageBreakdown = allStageBreakdown
    }
}

public struct QueueSnapshot: Codable, Equatable, Sendable {
    public let records: [DetaineeRecord]
    public let statistics: QueueStatistics
    public let officialBoardTimestamp: String?
    public let fetchedAtMs: Int64
    public let totalPagesFetched: Int
    public let syncDurationMs: Int64
    public var isFromOfflineCache: Bool
    public let transitions: [BookingTransition]

    public init(
        records: [DetaineeRecord],
        statistics: QueueStatistics,
        officialBoardTimestamp: String?,
        fetchedAtMs: Int64,
        totalPagesFetched: Int,
        syncDurationMs: Int64,
        isFromOfflineCache: Bool = false,
        transitions: [BookingTransition] = []
    ) {
        self.records = records
        self.statistics = statistics
        self.officialBoardTimestamp = officialBoardTimestamp
        self.fetchedAtMs = fetchedAtMs
        self.totalPagesFetched = totalPagesFetched
        self.syncDurationMs = syncDurationMs
        self.isFromOfflineCache = isFromOfflineCache
        self.transitions = transitions
    }
}

public struct WatchlistEntry: Codable, Identifiable, Equatable, Sendable {
    public var id: String { bookingNumber }

    public let bookingNumber: String
    public let note: String
    public let addedAtMs: Int64

    public init(
        bookingNumber: String,
        note: String = "",
        addedAtMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.bookingNumber = bookingNumber
        self.note = note
        self.addedAtMs = addedAtMs
    }
}

public struct AppPreferences: Codable, Equatable, Sendable {
    public var autoRefreshEnabled: Bool
    public var keepScreenAwake: Bool
    public var themePreference: ThemePreference
    public var notifyWatchlistChanges: Bool
    public var notifyImminentReleases: Bool
    public var notifyQueueCleared: Bool

    public init(
        autoRefreshEnabled: Bool = false,
        keepScreenAwake: Bool = false,
        themePreference: ThemePreference = .system,
        notifyWatchlistChanges: Bool = true,
        notifyImminentReleases: Bool = false,
        notifyQueueCleared: Bool = false
    ) {
        self.autoRefreshEnabled = autoRefreshEnabled
        self.keepScreenAwake = keepScreenAwake
        self.themePreference = themePreference
        self.notifyWatchlistChanges = notifyWatchlistChanges
        self.notifyImminentReleases = notifyImminentReleases
        self.notifyQueueCleared = notifyQueueCleared
    }
}
