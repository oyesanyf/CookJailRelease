package org.chicago.cookjailrelease.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.chicago.cookjailrelease.data.DischargeRepository
import org.chicago.cookjailrelease.data.ObservationFileStore
import org.chicago.cookjailrelease.data.PreferencesStore
import org.chicago.cookjailrelease.data.WatchlistStore
import org.chicago.cookjailrelease.mesh.BleMeshService
import org.chicago.cookjailrelease.mesh.MeshBreakAnnouncement
import org.chicago.cookjailrelease.mesh.MeshUiSnapshot
import org.chicago.cookjailrelease.mesh.VolunteerShiftBeacon
import org.chicago.cookjailrelease.model.AppPreferences
import org.chicago.cookjailrelease.model.FilterCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.SortOrder
import org.chicago.cookjailrelease.model.ThemePreference
import org.chicago.cookjailrelease.model.WatchlistEntry
import org.chicago.cookjailrelease.notifications.ShiftAlertNotifier
import org.chicago.cookjailrelease.worker.BackgroundMonitorWorker

data class DischargeUiState(
    val isLoading: Boolean = false,
    val snapshot: QueueSnapshot? = null,
    val searchQuery: String = "",
    val filterCategory: FilterCategory = FilterCategory.ALL,
    val sortOrder: SortOrder = SortOrder.RELEASE_PRIORITY,
    val watchlist: List<WatchlistEntry> = emptyList(),
    val preferences: AppPreferences = AppPreferences(),
    val errorMessage: String? = null,
    val nextAutoRefreshInSec: Int? = null,
    val trackedObservationsCount: Int = 0,
    val activeBreakRemainingSec: Int? = null,
    val activeBreakTotalMin: Int? = null,
    val activeBreakReturnTimeLabel: String? = null,
    val breakPostedToMesh: Boolean = false,
    val breakInterruptedByImminent: Boolean = false,
    val mesh: MeshUiSnapshot = MeshUiSnapshot(),
    val isSnapshotFromMeshRelay: Boolean = false
)

class DischargeViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        const val AUTO_REFRESH_INTERVAL_SECONDS = 180 // Safe 3-minute interval
    }

    private val observationStore = ObservationFileStore(application)
    private val watchlistStore = WatchlistStore(application)
    private val preferencesStore = PreferencesStore(application)
    private val repository = DischargeRepository(persistence = observationStore)
    private val notifier = ShiftAlertNotifier(application)
    private val meshService = BleMeshService(application)

    private val _uiState = MutableStateFlow(
        DischargeUiState(
            snapshot = repository.getLastCachedSnapshot(),
            watchlist = watchlistStore.load(),
            preferences = preferencesStore.load(),
            trackedObservationsCount = observationStore.loadObservations().size
        )
    )
    val uiState: StateFlow<DischargeUiState> = _uiState.asStateFlow()

    private var autoRefreshJob: Job? = null
    private var breakTimerJob: Job? = null

    init {
        notifier.ensureChannels()
        if (_uiState.value.preferences.autoRefreshEnabled) {
            startAutoRefreshLoop()
        }
        viewModelScope.launch {
            meshService.state.collect { meshSnap ->
                _uiState.update { cur ->
                    val relayed = meshSnap.latestRelayedSummary
                    val shouldAdoptRelay = relayed != null &&
                        (cur.snapshot == null ||
                            (cur.snapshot.isFromOfflineCache && relayed.fetchedAtMs > cur.snapshot.fetchedAtMs))
                    cur.copy(
                        mesh = meshSnap,
                        snapshot = if (shouldAdoptRelay) relayed.toRelayedQueueSnapshot() else cur.snapshot,
                        isSnapshotFromMeshRelay = if (shouldAdoptRelay) true else cur.isSnapshotFromMeshRelay
                    )
                }
            }
        }
        refreshQueue()
    }

    override fun onCleared() {
        meshService.stopMesh()
        super.onCleared()
    }

    fun refreshQueue() {
        if (_uiState.value.isLoading) return
        viewModelScope.launch {
            val previousSnapshot = _uiState.value.snapshot
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            val result = repository.fetchFullQueueSnapshot()
            result.onSuccess { freshSnapshot ->
                val currentState = _uiState.value
                val onActiveBreak = currentState.activeBreakRemainingSec != null
                val interrupted = onActiveBreak && freshSnapshot.statistics.imminentCount > 0
                if (interrupted) {
                    breakTimerJob?.cancel()
                    breakTimerJob = null
                    notifier.notifyBreakInterrupted(freshSnapshot.statistics.imminentCount)
                    meshService.sendShiftMessage(
                        MeshBreakAnnouncement.interrupted(freshSnapshot.statistics.imminentCount)
                    )
                }
                notifier.dispatchAlertsForSnapshot(
                    previousSnapshot = previousSnapshot,
                    currentSnapshot = freshSnapshot,
                    watchlist = currentState.watchlist,
                    prefs = currentState.preferences
                )
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        snapshot = freshSnapshot,
                        errorMessage = null,
                        trackedObservationsCount = observationStore.loadObservations().size,
                        activeBreakRemainingSec = if (interrupted) null else it.activeBreakRemainingSec,
                        breakInterruptedByImminent = if (interrupted) true else it.breakInterruptedByImminent,
                        isSnapshotFromMeshRelay = false
                    )
                }
                // Automatically relay compact public board summary to nearby offline volunteers if Mesh is active
                meshService.broadcastPublicBoardSnapshot(freshSnapshot, force = false)
            }.onFailure { error ->
                val cached = _uiState.value.snapshot ?: repository.getLastCachedSnapshot()
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        snapshot = cached?.copy(isFromOfflineCache = true),
                        errorMessage = buildFriendlyError(error)
                    )
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun selectFilter(category: FilterCategory) {
        _uiState.update { it.copy(filterCategory = category) }
    }

    fun selectSortOrder(order: SortOrder) {
        _uiState.update { it.copy(sortOrder = order) }
    }

    fun toggleWatchBooking(bookingNumber: String, note: String = "") {
        val clean = bookingNumber.trim()
        if (clean.isEmpty()) return

        val existing = _uiState.value.watchlist
        val updated = if (existing.any { it.bookingNumber == clean }) {
            existing.filterNot { it.bookingNumber == clean }
        } else {
            listOf(WatchlistEntry(bookingNumber = clean, note = note.trim())) + existing
        }
        watchlistStore.save(updated)
        _uiState.update { it.copy(watchlist = updated) }
    }

    fun addOrUpdateWatchBooking(bookingNumber: String, note: String) {
        val clean = bookingNumber.trim()
        if (clean.isEmpty()) return
        val existing = _uiState.value.watchlist.filterNot { it.bookingNumber == clean }
        val updated = listOf(WatchlistEntry(bookingNumber = clean, note = note.trim())) + existing
        watchlistStore.save(updated)
        _uiState.update { it.copy(watchlist = updated) }
    }

    fun removeWatchBooking(bookingNumber: String) {
        val updated = _uiState.value.watchlist.filterNot { it.bookingNumber == bookingNumber.trim() }
        watchlistStore.save(updated)
        _uiState.update { it.copy(watchlist = updated) }
    }

    fun toggleAutoRefresh(enabled: Boolean) {
        updatePreferences { it.copy(autoRefreshEnabled = enabled) }
        if (enabled) {
            startAutoRefreshLoop()
        } else {
            autoRefreshJob?.cancel()
            autoRefreshJob = null
            _uiState.update { it.copy(nextAutoRefreshInSec = null) }
        }
    }

    fun toggleKeepScreenAwake(enabled: Boolean) {
        updatePreferences { it.copy(keepScreenAwake = enabled) }
    }

    fun setThemePreference(preference: ThemePreference) {
        updatePreferences { it.copy(themePreference = preference) }
    }

    fun cycleThemePreference() {
        val next = when (_uiState.value.preferences.themePreference) {
            ThemePreference.SYSTEM -> ThemePreference.NIGHT_SHIFT
            ThemePreference.NIGHT_SHIFT -> ThemePreference.DAYLIGHT
            ThemePreference.DAYLIGHT -> ThemePreference.SYSTEM
        }
        setThemePreference(next)
    }

    fun setNotifyWatchlistChanges(enabled: Boolean) {
        updatePreferences { it.copy(notifyWatchlistChanges = enabled) }
    }

    fun setNotifyImminentReleases(enabled: Boolean) {
        updatePreferences { it.copy(notifyImminentReleases = enabled) }
    }

    fun setNotifyQueueCleared(enabled: Boolean) {
        updatePreferences { it.copy(notifyQueueCleared = enabled) }
    }

    fun toggleBackgroundWatch(enabled: Boolean) {
        updatePreferences { it.copy(backgroundWatchEnabled = enabled) }
        BackgroundMonitorWorker.schedule(getApplication(), enabled)
    }

    fun canPostNotifications(): Boolean = notifier.canPostNotifications()

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun startVolunteerBreak(minutes: Int) {
        val safeMinutes = minutes.coerceIn(5, 60)
        // Automatically guard the volunteer by enabling 3-min Shift Mode & Imminent Release alerts
        if (!_uiState.value.preferences.autoRefreshEnabled) {
            toggleAutoRefresh(true)
        }
        if (!_uiState.value.preferences.notifyImminentReleases) {
            setNotifyImminentReleases(true)
        }

        val returnTimeLabel = ShiftReportFormatter.formatShortClockTime(
            System.currentTimeMillis() + safeMinutes * 60_000L
        )
        val postedToMesh = meshService.sendShiftMessage(
            MeshBreakAnnouncement.started(
                durationMin = safeMinutes,
                returnTimeLabel = returnTimeLabel
            )
        )

        breakTimerJob?.cancel()
        _uiState.update {
            it.copy(
                activeBreakTotalMin = safeMinutes,
                activeBreakRemainingSec = safeMinutes * 60,
                activeBreakReturnTimeLabel = returnTimeLabel,
                breakPostedToMesh = postedToMesh,
                breakInterruptedByImminent = false
            )
        }
        breakTimerJob = viewModelScope.launch {
            for (sec in (safeMinutes * 60) downTo 1) {
                _uiState.update { it.copy(activeBreakRemainingSec = sec) }
                delay(1_000L)
            }
            _uiState.update {
                it.copy(
                    activeBreakRemainingSec = null,
                    activeBreakTotalMin = null,
                    activeBreakReturnTimeLabel = null,
                    breakPostedToMesh = false
                )
            }
            meshService.sendShiftMessage(MeshBreakAnnouncement.completed(safeMinutes))
            notifier.notifyBreakCompleted(safeMinutes)
            refreshQueue()
        }
    }

    fun endVolunteerBreak() {
        val cur = _uiState.value
        val wasOnBreakOrInterrupted = cur.activeBreakRemainingSec != null || cur.breakInterruptedByImminent
        breakTimerJob?.cancel()
        breakTimerJob = null
        _uiState.update {
            it.copy(
                activeBreakRemainingSec = null,
                activeBreakTotalMin = null,
                activeBreakReturnTimeLabel = null,
                breakPostedToMesh = false,
                breakInterruptedByImminent = false
            )
        }
        if (wasOnBreakOrInterrupted) {
            meshService.sendShiftMessage(MeshBreakAnnouncement.returned())
        }
    }

    fun hasMeshPermissions(): Boolean = meshService.hasRequiredPermissions()

    fun setMeshEnabled(enabled: Boolean) {
        if (enabled) {
            meshService.startMesh()
            val cur = _uiState.value
            cur.snapshot?.let { snap ->
                if (!snap.isFromOfflineCache) {
                    meshService.broadcastPublicBoardSnapshot(snap, force = true)
                }
            }
            val remainingSec = cur.activeBreakRemainingSec
            if (remainingSec != null && !cur.breakPostedToMesh) {
                val minsLeft = ((remainingSec + 59) / 60).coerceIn(5, 60)
                val posted = meshService.sendShiftMessage(
                    MeshBreakAnnouncement.started(
                        durationMin = minsLeft,
                        returnTimeLabel = cur.activeBreakReturnTimeLabel
                    )
                )
                if (posted) {
                    _uiState.update { it.copy(breakPostedToMesh = true) }
                }
            }
        } else {
            meshService.stopMesh()
        }
    }

    fun sendMeshBeacon(beacon: VolunteerShiftBeacon) {
        meshService.sendShiftMessage(beacon.wireText)
    }

    fun sendMeshMessage(text: String) {
        meshService.sendShiftMessage(text)
    }

    fun shareCurrentBoardToMesh() {
        val snap = _uiState.value.snapshot ?: return
        if (!snap.isFromOfflineCache) {
            meshService.broadcastPublicBoardSnapshot(snap, force = true)
        }
    }

    fun applyLatestRelayedBoard() {
        val relayed = _uiState.value.mesh.latestRelayedSummary ?: return
        _uiState.update {
            it.copy(
                snapshot = relayed.toRelayedQueueSnapshot(),
                isSnapshotFromMeshRelay = true
            )
        }
    }

    fun toggleMuteMeshPeer(peerIdHex: String) {
        meshService.toggleMutePeer(peerIdHex)
    }

    fun clearMeshHistory() {
        meshService.clearLocalHistory()
    }

    fun buildShiftReportText(): String? {
        val snap = _uiState.value.snapshot ?: return null
        return ShiftReportFormatter.formatShiftHandoffReport(snap, _uiState.value.watchlist)
    }

    private fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        val updated = transform(_uiState.value.preferences)
        preferencesStore.save(updated)
        _uiState.update { it.copy(preferences = updated) }
    }

    private fun startAutoRefreshLoop() {
        autoRefreshJob?.cancel()
        autoRefreshJob = viewModelScope.launch {
            while (true) {
                for (sec in AUTO_REFRESH_INTERVAL_SECONDS downTo 1) {
                    _uiState.update { it.copy(nextAutoRefreshInSec = sec) }
                    delay(1_000L)
                }
                _uiState.update { it.copy(nextAutoRefreshInSec = 0) }
                refreshQueue()
            }
        }
    }

    private fun buildFriendlyError(error: Throwable): String {
        val detail = error.localizedMessage?.take(140) ?: error.javaClass.simpleName
        return "Could not reach Cook County discharge board ($detail). Showing last saved data if available."
    }
}
