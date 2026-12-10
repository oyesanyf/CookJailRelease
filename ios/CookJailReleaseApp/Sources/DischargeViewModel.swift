import Foundation
import SwiftUI
import UserNotifications
import CookJailReleaseCore

@MainActor
final class DischargeViewModel: ObservableObject {
    static let autoRefreshIntervalSeconds = 180

    @Published var isLoading = false
    @Published var snapshot: QueueSnapshot?
    @Published var searchQuery = ""
    @Published var filterCategory: FilterCategory = .all
    @Published var sortOrder: QueueSortOrder = .releasePriority
    @Published var watchlist: [WatchlistEntry] = []
    @Published var preferences: AppPreferences = AppPreferences()
    @Published var errorMessage: String?
    @Published var nextAutoRefreshInSec: Int?
    @Published var trackedObservationsCount = 0
    @Published var notificationsAuthorized = false
    @Published var activeBreakRemainingSec: Int?
    @Published var activeBreakTotalMin: Int?
    @Published var activeBreakReturnTimeLabel: String?
    @Published var breakPostedToMesh = false
    @Published var breakInterruptedByImminent = false
    @Published var meshState: MeshUiSnapshot
    @Published var isSnapshotFromMeshRelay = false

    private let store: LocalFileStore
    private let repository: DischargeRepository
    private let notifier = ShiftAlertNotifier()
    private let meshManager = BleMeshManager()
    private var autoRefreshTask: Task<Void, Never>?
    private var breakTimerTask: Task<Void, Never>?

    init() {
        let fileStore = LocalFileStore(baseDir: LocalFileStore.defaultAppDirectory())
        self.store = fileStore
        self.repository = DischargeRepository(persistence: fileStore)
        self.meshState = meshManager.initialSnapshot

        self.snapshot = repository.getLastCachedSnapshot()
        self.watchlist = fileStore.loadWatchlist()
        self.preferences = fileStore.loadPreferences()
        self.trackedObservationsCount = fileStore.loadObservations().count

        meshManager.onStateChange = { [weak self] meshSnap in
            Task { @MainActor [weak self] in
                self?.handleMeshStateUpdate(meshSnap)
            }
        }

        if preferences.autoRefreshEnabled {
            startAutoRefreshLoop()
        }

        Task {
            await refreshNotificationStatus()
            await refreshQueue()
        }
    }

    deinit {
        autoRefreshTask?.cancel()
        breakTimerTask?.cancel()
        meshManager.stopMesh()
    }

    var watchedBookingNumbers: Set<String> {
        Set(watchlist.map { $0.bookingNumber })
    }

    var normalizedBookingQuery: String {
        let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let stripped = trimmed.hasPrefix("#") ? String(trimmed.dropFirst()) : trimmed
        return stripped
            .replacingOccurrences(of: "-", with: "")
            .replacingOccurrences(of: " ", with: "")
    }

    var isNumericSearch: Bool {
        !normalizedBookingQuery.isEmpty && normalizedBookingQuery.allSatisfy { $0.isNumber }
    }

    var filteredRecords: [DetaineeRecord] {
        let base = snapshot?.records ?? []
        let query = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let watched = watchedBookingNumbers

        let afterQuery: [DetaineeRecord]
        if query.isEmpty {
            afterQuery = base
        } else if isNumericSearch {
            afterQuery = base.filter {
                $0.bookingNumber.localizedCaseInsensitiveContains(normalizedBookingQuery)
            }
        } else {
            afterQuery = base.filter {
                $0.bookingNumber.localizedCaseInsensitiveContains(query) ||
                    $0.dischargeStatus.localizedCaseInsensitiveContains(query)
            }
        }

        // Numeric booking lookup searches across ALL categories so a selected chip never hides a real hit
        let afterFilter: [DetaineeRecord]
        if isNumericSearch {
            afterFilter = afterQuery
        } else {
            switch filterCategory {
            case .all:
                afterFilter = afterQuery
            case .imminent:
                afterFilter = afterQuery.filter { $0.category == .imminent }
            case .activeProcessing:
                afterFilter = afterQuery.filter { $0.category == .activeProcessing }
            case .noGoHold:
                afterFilter = afterQuery.filter { $0.category == .noGoHold }
            case .discharged:
                afterFilter = afterQuery.filter { $0.category == .discharged }
            case .watched:
                afterFilter = afterQuery.filter { watched.contains($0.bookingNumber) }
            }
        }

        switch sortOrder {
        case .releasePriority:
            return afterFilter.sorted { lhs, rhs in
                let lw = categorySortWeight(lhs.category)
                let rw = categorySortWeight(rhs.category)
                if lw != rw { return lw < rw }
                let lp = lhs.priorityRank ?? Int.max
                let rp = rhs.priorityRank ?? Int.max
                if lp != rp { return lp < rp }
                if lhs.progressPercent != rhs.progressPercent { return lhs.progressPercent > rhs.progressPercent }
                if lhs.boardPage != rhs.boardPage { return lhs.boardPage < rhs.boardPage }
                return lhs.boardRowOnPage < rhs.boardRowOnPage
            }
        case .boardOrder:
            return afterFilter.sorted { lhs, rhs in
                if lhs.boardPage != rhs.boardPage { return lhs.boardPage < rhs.boardPage }
                return lhs.boardRowOnPage < rhs.boardRowOnPage
            }
        case .bookingNumberDesc:
            return afterFilter.sorted { $0.bookingNumber > $1.bookingNumber }
        }
    }

    func refreshQueue() async {
        guard !isLoading else { return }
        let previousSnapshot = snapshot
        isLoading = true
        errorMessage = nil

        do {
            let fresh = try await repository.fetchFullQueueSnapshot()
            let wasOnBreak = activeBreakRemainingSec != nil
            let interrupted = wasOnBreak && fresh.statistics.imminentCount > 0
            if interrupted {
                breakTimerTask?.cancel()
                breakTimerTask = nil
                activeBreakRemainingSec = nil
                activeBreakReturnTimeLabel = nil
                breakPostedToMesh = false
                breakInterruptedByImminent = true
                meshManager.sendShiftMessage(
                    MeshBreakAnnouncement.interrupted(imminentCount: fresh.statistics.imminentCount)
                )
                await notifier.postBreakInterrupted(imminentCount: fresh.statistics.imminentCount)
            }
            snapshot = fresh
            isSnapshotFromMeshRelay = false
            trackedObservationsCount = store.loadObservations().count
            isLoading = false
            meshManager.broadcastPublicBoardSnapshot(fresh, force: false)
            await notifier.dispatchAlerts(
                previousSnapshot: previousSnapshot,
                currentSnapshot: fresh,
                watchlist: watchlist,
                prefs: preferences
            )
        } catch {
            isLoading = false
            if var cached = snapshot ?? repository.getLastCachedSnapshot() {
                cached.isFromOfflineCache = true
                snapshot = cached
            }
            errorMessage = "Could not reach Cook County discharge board (\(error.localizedDescription)). Showing last saved data if available."
        }
    }

    func toggleWatchBooking(_ bookingNumber: String, note: String = "") {
        let clean = bookingNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }

        if watchlist.contains(where: { $0.bookingNumber == clean }) {
            watchlist.removeAll { $0.bookingNumber == clean }
        } else {
            let entry = WatchlistEntry(bookingNumber: clean, note: note.trimmingCharacters(in: .whitespacesAndNewlines))
            watchlist.insert(entry, at: 0)
        }
        store.saveWatchlist(watchlist)
    }

    func addOrUpdateWatchBooking(_ bookingNumber: String, note: String) {
        let clean = bookingNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        watchlist.removeAll { $0.bookingNumber == clean }
        let entry = WatchlistEntry(bookingNumber: clean, note: note.trimmingCharacters(in: .whitespacesAndNewlines))
        watchlist.insert(entry, at: 0)
        store.saveWatchlist(watchlist)
    }

    func removeWatchBooking(_ bookingNumber: String) {
        let clean = bookingNumber.trimmingCharacters(in: .whitespacesAndNewlines)
        watchlist.removeAll { $0.bookingNumber == clean }
        store.saveWatchlist(watchlist)
    }

    func setAutoRefresh(_ enabled: Bool) {
        preferences.autoRefreshEnabled = enabled
        store.savePreferences(preferences)
        if enabled {
            startAutoRefreshLoop()
        } else {
            autoRefreshTask?.cancel()
            autoRefreshTask = nil
            nextAutoRefreshInSec = nil
        }
    }

    func setKeepScreenAwake(_ enabled: Bool) {
        preferences.keepScreenAwake = enabled
        store.savePreferences(preferences)
    }

    func setThemePreference(_ pref: ThemePreference) {
        preferences.themePreference = pref
        store.savePreferences(preferences)
    }

    func cycleThemePreference() {
        switch preferences.themePreference {
        case .system: setThemePreference(.nightShift)
        case .nightShift: setThemePreference(.daylight)
        case .daylight: setThemePreference(.system)
        }
    }

    func setNotifyWatchlistChanges(_ enabled: Bool) {
        preferences.notifyWatchlistChanges = enabled
        store.savePreferences(preferences)
    }

    func setNotifyImminentReleases(_ enabled: Bool) {
        preferences.notifyImminentReleases = enabled
        store.savePreferences(preferences)
    }

    func setNotifyQueueCleared(_ enabled: Bool) {
        preferences.notifyQueueCleared = enabled
        store.savePreferences(preferences)
    }

    func requestNotificationPermission() async {
        let granted = await notifier.requestAuthorization()
        notificationsAuthorized = granted
    }

    func refreshNotificationStatus() async {
        let status = await notifier.authorizationStatus()
        notificationsAuthorized = (status == .authorized || status == .provisional)
    }

    func buildShiftReportText() -> String {
        guard let snap = snapshot else {
            return "Cook County Release Monitor — no live snapshot synced yet."
        }
        return ShiftReportFormatter.formatShiftHandoffReport(snapshot: snap, watchlist: watchlist)
    }

    func startVolunteerBreak(minutes: Int) {
        let safeMinutes = min(max(minutes, 5), 60)
        if !preferences.autoRefreshEnabled {
            setAutoRefresh(true)
        }
        if !preferences.notifyImminentReleases {
            setNotifyImminentReleases(true)
        }
        if !notificationsAuthorized {
            Task { await requestNotificationPermission() }
        }

        let returnEpochMs = Int64(Date().timeIntervalSince1970 * 1000.0) + Int64(safeMinutes) * 60_000
        let returnTimeLabel = ShiftReportFormatter.formatShortClockTime(epochMs: returnEpochMs)

        breakTimerTask?.cancel()
        activeBreakTotalMin = safeMinutes
        activeBreakRemainingSec = safeMinutes * 60
        activeBreakReturnTimeLabel = returnTimeLabel
        breakPostedToMesh = false
        breakInterruptedByImminent = false

        meshManager.sendShiftMessage(
            MeshBreakAnnouncement.started(durationMin: safeMinutes, returnTimeLabel: returnTimeLabel)
        ) { [weak self] in
            Task { @MainActor [weak self] in
                if self?.activeBreakRemainingSec != nil {
                    self?.breakPostedToMesh = true
                }
            }
        }

        breakTimerTask = Task { [weak self] in
            for sec in stride(from: safeMinutes * 60, through: 1, by: -1) {
                guard !Task.isCancelled else { return }
                self?.activeBreakRemainingSec = sec
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
            guard !Task.isCancelled else { return }
            self?.activeBreakRemainingSec = nil
            self?.activeBreakTotalMin = nil
            self?.activeBreakReturnTimeLabel = nil
            self?.breakPostedToMesh = false
            self?.meshManager.sendShiftMessage(MeshBreakAnnouncement.completed(durationMin: safeMinutes))
            await self?.notifier.postBreakCompleted(durationMin: safeMinutes)
            await self?.refreshQueue()
        }
    }

    func endVolunteerBreak() {
        let wasOnBreakOrInterrupted = activeBreakRemainingSec != nil || breakInterruptedByImminent
        breakTimerTask?.cancel()
        breakTimerTask = nil
        activeBreakRemainingSec = nil
        activeBreakTotalMin = nil
        activeBreakReturnTimeLabel = nil
        breakPostedToMesh = false
        breakInterruptedByImminent = false
        if wasOnBreakOrInterrupted {
            meshManager.sendShiftMessage(MeshBreakAnnouncement.returned())
        }
    }

    func setMeshEnabled(_ enabled: Bool) {
        if enabled {
            meshManager.startMesh()
            if let snap = snapshot, !snap.isFromOfflineCache {
                meshManager.broadcastPublicBoardSnapshot(snap, force: true)
            }
            if let remainingSec = activeBreakRemainingSec, !breakPostedToMesh {
                let minsLeft = min(max((remainingSec + 59) / 60, 5), 60)
                let label = activeBreakReturnTimeLabel
                meshManager.sendShiftMessage(
                    MeshBreakAnnouncement.started(durationMin: minsLeft, returnTimeLabel: label)
                ) { [weak self] in
                    Task { @MainActor [weak self] in
                        if self?.activeBreakRemainingSec != nil {
                            self?.breakPostedToMesh = true
                        }
                    }
                }
            }
        } else {
            meshManager.stopMesh()
        }
    }

    func sendMeshBeacon(_ beacon: VolunteerShiftBeacon) {
        meshManager.sendShiftMessage(beacon.wireText)
    }

    func sendMeshMessage(_ text: String) {
        meshManager.sendShiftMessage(text)
    }

    func shareCurrentBoardToMesh() {
        guard let snap = snapshot, !snap.isFromOfflineCache else { return }
        meshManager.broadcastPublicBoardSnapshot(snap, force: true)
    }

    func applyLatestRelayedBoard() {
        guard let relayed = meshState.latestRelayedSummary else { return }
        snapshot = relayed.toRelayedQueueSnapshot()
        isSnapshotFromMeshRelay = true
    }

    func toggleMuteMeshPeer(_ peerIdHex: String) {
        meshManager.toggleMutePeer(peerIdHex)
    }

    func clearMeshHistory() {
        meshManager.clearLocalHistory()
    }

    private func handleMeshStateUpdate(_ meshSnap: MeshUiSnapshot) {
        meshState = meshSnap
        if let relayed = meshSnap.latestRelayedSummary {
            let shouldAdopt = snapshot == nil ||
                (snapshot?.isFromOfflineCache == true && relayed.fetchedAtMs > (snapshot?.fetchedAtMs ?? 0))
            if shouldAdopt {
                snapshot = relayed.toRelayedQueueSnapshot()
                isSnapshotFromMeshRelay = true
            }
        }
    }

    private func startAutoRefreshLoop() {
        autoRefreshTask?.cancel()
        autoRefreshTask = Task { [weak self] in
            while !Task.isCancelled {
                for sec in stride(from: Self.autoRefreshIntervalSeconds, through: 1, by: -1) {
                    guard !Task.isCancelled else { return }
                    self?.nextAutoRefreshInSec = sec
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                }
                guard !Task.isCancelled else { return }
                self?.nextAutoRefreshInSec = 0
                await self?.refreshQueue()
            }
        }
    }

    private func categorySortWeight(_ category: DischargeCategory) -> Int {
        switch category {
        case .imminent: return 0
        case .activeProcessing: return 1
        case .noGoHold: return 2
        case .discharged: return 3
        }
    }
}
