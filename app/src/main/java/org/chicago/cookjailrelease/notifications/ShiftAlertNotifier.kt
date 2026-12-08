package org.chicago.cookjailrelease.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.chicago.cookjailrelease.R
import org.chicago.cookjailrelease.model.AppPreferences
import org.chicago.cookjailrelease.model.BookingTransition
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.WatchlistEntry
import org.chicago.cookjailrelease.ui.MainActivity

class ShiftAlertNotifier(private val context: Context) {

    companion object {
        const val CHANNEL_WATCHLIST = "watchlist_alerts"
        const val CHANNEL_SHIFT = "shift_queue_alerts"
        private const val NOTIF_ID_SHIFT_IMMINENT = 4001
        private const val NOTIF_ID_SHIFT_CLEAR = 4002
    }

    fun ensureChannels() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val watchlistChannel = NotificationChannel(
            CHANNEL_WATCHLIST,
            context.getString(R.string.channel_watchlist_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.channel_watchlist_desc)
            enableVibration(true)
        }

        val shiftChannel = NotificationChannel(
            CHANNEL_SHIFT,
            context.getString(R.string.channel_shift_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.channel_shift_desc)
        }

        manager.createNotificationChannel(watchlistChannel)
        manager.createNotificationChannel(shiftChannel)
    }

    fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun dispatchAlertsForSnapshot(
        previousSnapshot: QueueSnapshot?,
        currentSnapshot: QueueSnapshot,
        watchlist: List<WatchlistEntry>,
        prefs: AppPreferences
    ) {
        if (!canPostNotifications()) return
        ensureChannels()

        val watchedMap = watchlist.associateBy { it.bookingNumber.trim() }

        // 1. Pinned / watched booking status changes
        if (prefs.notifyWatchlistChanges && watchedMap.isNotEmpty()) {
            for (transition in currentSnapshot.transitions) {
                val entry = watchedMap[transition.bookingNumber] ?: continue
                notifyWatchlistTransition(transition, entry)
            }
        }

        // 2. Shift alert: someone just entered IMMINENT ("Being Discharged")
        if (prefs.notifyImminentReleases) {
            val newlyImminent = currentSnapshot.transitions.filter {
                it.newCategory == DischargeCategory.IMMINENT &&
                    it.previousCategory != DischargeCategory.IMMINENT
            }
            if (newlyImminent.isNotEmpty()) {
                val summary = if (newlyImminent.size == 1) {
                    "Booking #${newlyImminent.first().bookingNumber} is now ${newlyImminent.first().newStatus} (est. 5–30 min)."
                } else {
                    "${newlyImminent.size} detainees just entered final discharge stage (est. 5–30 min)."
                }
                postNotification(
                    channelId = CHANNEL_SHIFT,
                    notificationId = NOTIF_ID_SHIFT_IMMINENT,
                    title = "Imminent Release at Division 5",
                    body = summary
                )
            }
        }

        // 3. Shift alert: active release queue just dropped to 0
        if (prefs.notifyQueueCleared && previousSnapshot != null) {
            val prevActive = previousSnapshot.statistics.totalActivelyReleasingCount
            val currActive = currentSnapshot.statistics.totalActivelyReleasingCount
            if (prevActive > 0 && currActive == 0) {
                val holds = currentSnapshot.statistics.noGoHoldCount
                val suffix = if (holds > 0) " ($holds NO GO hold(s) remain on board.)" else ""
                postNotification(
                    channelId = CHANNEL_SHIFT,
                    notificationId = NOTIF_ID_SHIFT_CLEAR,
                    title = "Active Release Queue Clear",
                    body = "0 active releases pending on the Cook County discharge board.$suffix"
                )
            }
        }
    }

    private fun notifyWatchlistTransition(
        transition: BookingTransition,
        entry: WatchlistEntry
    ) {
        val headline = when (transition.newCategory) {
            DischargeCategory.IMMINENT -> "Being Discharged: #${transition.bookingNumber}"
            DischargeCategory.DISCHARGED -> "Discharged: #${transition.bookingNumber}"
            DischargeCategory.NO_GO_HOLD -> "NO GO / Hold: #${transition.bookingNumber}"
            DischargeCategory.ACTIVE_PROCESSING -> "Board Update: #${transition.bookingNumber}"
        }
        val detail = buildString {
            append(transition.newStatus)
            if (transition.progressPercent > 0) {
                append(" (${transition.progressPercent}%)")
            }
            if (transition.newCategory == DischargeCategory.IMMINENT) {
                append(" — expect exit within ~5–30 min")
            } else if (transition.newCategory == DischargeCategory.DISCHARGED) {
                append(" — check Division 5 exit area")
            }
            if (entry.note.isNotBlank()) {
                append(" • ${entry.note}")
            }
        }
        val notifId = 5000 + (transition.bookingNumber.hashCode() and 0x0FFF)
        postNotification(
            channelId = CHANNEL_WATCHLIST,
            notificationId = notifId,
            title = headline,
            body = detail
        )
    }

    private fun postNotification(
        channelId: String,
        notificationId: Int,
        title: String,
        body: String
    ) {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(
                if (channelId == CHANNEL_WATCHLIST) {
                    NotificationCompat.PRIORITY_HIGH
                } else {
                    NotificationCompat.PRIORITY_DEFAULT
                }
            )
            .build()

        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and notify
        }
    }
}
