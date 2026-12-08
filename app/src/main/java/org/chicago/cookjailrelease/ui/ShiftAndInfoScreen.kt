package org.chicago.cookjailrelease.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.chicago.cookjailrelease.data.DischargeRepository
import org.chicago.cookjailrelease.model.ThemePreference

@Composable
fun ShiftAndInfoScreen(
    state: DischargeUiState,
    notificationsGranted: Boolean,
    onRequestNotificationPermission: () -> Unit,
    onToggleAutoRefresh: (Boolean) -> Unit,
    onToggleKeepScreenAwake: (Boolean) -> Unit,
    onSelectTheme: (ThemePreference) -> Unit,
    onSetNotifyWatchlist: (Boolean) -> Unit,
    onSetNotifyImminent: (Boolean) -> Unit,
    onSetNotifyQueueCleared: (Boolean) -> Unit,
    onToggleBackgroundWatch: (Boolean) -> Unit,
    onAddWatchlist: (String, String) -> Unit,
    onRemoveWatchlist: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var newBooking by remember { mutableStateOf("") }
    var newNote by remember { mutableStateOf("") }
    val recordsByBooking = remember(state.snapshot) {
        state.snapshot?.records?.associateBy { it.bookingNumber }.orEmpty()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "shift_controls") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Overnight Shift Controls",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    HorizontalDivider()
                    ToggleRow(
                        title = "Shift Mode (Auto-Refresh Every 3 Min)",
                        subtitle = "Safe polling cadence that stays gentle on Cook County servers.",
                        checked = state.preferences.autoRefreshEnabled,
                        onCheckedChange = onToggleAutoRefresh
                    )
                    ToggleRow(
                        title = "Keep Screen Awake",
                        subtitle = "Prevents screen timeout while monitoring on a dashboard stand.",
                        checked = state.preferences.keepScreenAwake,
                        onCheckedChange = onToggleKeepScreenAwake
                    )
                    ToggleRow(
                        title = "Background Check (Every 15 Min)",
                        subtitle = "Uses Android WorkManager to check watched bookings while app is closed.",
                        checked = state.preferences.backgroundWatchEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && !notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                onRequestNotificationPermission()
                            }
                            onToggleBackgroundWatch(enabled)
                        }
                    )
                    HorizontalDivider()
                    Text(
                        text = "Display Theme",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ThemePreference.SYSTEM to "System",
                            ThemePreference.NIGHT_SHIFT to "Night Shift",
                            ThemePreference.DAYLIGHT to "Daylight"
                        ).forEach { (pref, label) ->
                            FilterChip(
                                selected = state.preferences.themePreference == pref,
                                onClick = { onSelectTheme(pref) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        item(key = "alerts_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Local Notification Alerts",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        OutlinedButton(
                            onClick = onRequestNotificationPermission,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Notifications,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Enable Android Notifications")
                        }
                    }
                    HorizontalDivider()
                    ToggleRow(
                        title = "Pinned Booking Status Changes",
                        subtitle = "Alerts when a watched booking appears, enters Being Discharged, flips to Discharged, or hits NO GO.",
                        checked = state.preferences.notifyWatchlistChanges,
                        onCheckedChange = onSetNotifyWatchlist
                    )
                    ToggleRow(
                        title = "Imminent Release Wave Alert",
                        subtitle = "Alerts whenever any detainee enters Being Discharged (~5–30 min exit).",
                        checked = state.preferences.notifyImminentReleases,
                        onCheckedChange = onSetNotifyImminent
                    )
                    ToggleRow(
                        title = "Queue Clear Alert",
                        subtitle = "Alerts when active pending releases drop to 0 so shift leads know the wave is done.",
                        checked = state.preferences.notifyQueueCleared,
                        onCheckedChange = onSetNotifyQueueCleared
                    )
                }
            }
        }

        item(key = "watchlist_manager") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Pinned Booking Watchlist (${state.watchlist.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Add a booking number even before it appears on the discharge board.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = newBooking,
                        onValueChange = { newBooking = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Booking # (e.g. 20260610163)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = newNote,
                        onValueChange = { newNote = it },
                        label = { Text("Optional Note (e.g. Family outside Div 5)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            if (newBooking.isNotBlank()) {
                                onAddWatchlist(newBooking, newNote)
                                newBooking = ""
                                newNote = ""
                            }
                        },
                        enabled = newBooking.length >= 4,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Pin Booking to Watchlist")
                    }

                    if (state.watchlist.isNotEmpty()) {
                        HorizontalDivider()
                        state.watchlist.forEach { entry ->
                            val live = recordsByBooking[entry.bookingNumber]
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "#${entry.bookingNumber}",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    val liveSummary = if (live != null) {
                                        "${live.dischargeStatus} (${live.progressPercent}%) • Pg ${live.boardPage}"
                                    } else {
                                        "Not currently listed on discharge board"
                                    }
                                    Text(
                                        text = liveSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    if (entry.note.isNotBlank()) {
                                        Text(
                                            text = entry.note,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                IconButton(onClick = { onRemoveWatchlist(entry.bookingNumber) }) {
                                    Icon(
                                        imageVector = Icons.Filled.Delete,
                                        contentDescription = "Remove #${entry.bookingNumber}"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "disclaimer_and_sources") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Official Sources & Government Disclaimer",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Cook County Release Monitor is an independent community support tool built for volunteers and families waiting outside 2700 S. California Ave (Division 5). It is NOT affiliated with, endorsed by, or operated by the Cook County Sheriff's Office or any government entity.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "All status data is read directly from the public Cook County Sheriff's Office Detainee Discharge Tracker. Zero personal data is collected or sent to any third-party server; observation history stays strictly on your device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    TextButton(onClick = { onOpenUrl(DischargeRepository.OFFICIAL_PORTAL_URL) }) {
                        Text("Official CCSO Discharge Portal (iic.ccsheriff.org)")
                    }
                    TextButton(onClick = { onOpenUrl(DischargeRepository.DEFAULT_BASE_URL) }) {
                        Text("Direct CCSO Discharge Board (detaineedischargeex.ccsheriff.org)")
                    }
                    TextButton(onClick = { onOpenUrl(DischargeRepository.OFFICIAL_LOCATOR_URL) }) {
                        Text("Cook County Individual in Custody Locator")
                    }
                    TextButton(onClick = { onOpenUrl(DischargeRepository.OFFICIAL_PRIVACY_URL) }) {
                        Text("Cook County Sheriff's Office Privacy Policy")
                    }

                    state.snapshot?.let { snap ->
                        HorizontalDivider()
                        Text(
                            text = "Diagnostics: ${snap.totalPagesFetched} pages synced in ${snap.syncDurationMs} ms • ${state.trackedObservationsCount} observations cached locally (72h window).",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
