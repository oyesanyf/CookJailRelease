package org.chicago.cookjailrelease.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.chicago.cookjailrelease.data.DischargeRepository
import org.chicago.cookjailrelease.data.ObservationFileStore
import org.chicago.cookjailrelease.data.PreferencesStore
import org.chicago.cookjailrelease.data.WatchlistStore
import org.chicago.cookjailrelease.notifications.ShiftAlertNotifier
import java.util.concurrent.TimeUnit

class BackgroundMonitorWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val prefs = PreferencesStore(applicationContext).load()
        if (!prefs.backgroundWatchEnabled) {
            return Result.success()
        }

        val observationStore = ObservationFileStore(applicationContext)
        val repository = DischargeRepository(persistence = observationStore)
        val previousSnapshot = repository.getLastCachedSnapshot()

        val fetchResult = repository.fetchFullQueueSnapshot()
        return fetchResult.fold(
            onSuccess = { snapshot ->
                val watchlist = WatchlistStore(applicationContext).load()
                ShiftAlertNotifier(applicationContext).dispatchAlertsForSnapshot(
                    previousSnapshot = previousSnapshot,
                    currentSnapshot = snapshot,
                    watchlist = watchlist,
                    prefs = prefs
                )
                Result.success()
            },
            onFailure = {
                Result.retry()
            }
        )
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "cook_county_discharge_background_monitor"

        fun schedule(context: Context, enabled: Boolean) {
            val workManager = WorkManager.getInstance(context)
            if (!enabled) {
                workManager.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            // Safe 15-minute minimum periodic interval so background watches stay gentle
            // on battery and Cook County's web server.
            val request = PeriodicWorkRequestBuilder<BackgroundMonitorWorker>(
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
