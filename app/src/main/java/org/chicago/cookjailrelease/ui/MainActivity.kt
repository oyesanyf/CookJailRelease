package org.chicago.cookjailrelease.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.chicago.cookjailrelease.data.DischargeRepository
import org.chicago.cookjailrelease.mesh.BleMeshService
import org.chicago.cookjailrelease.mesh.MeshTransportState
import org.chicago.cookjailrelease.model.ThemePreference
import org.chicago.cookjailrelease.ui.theme.CookJailReleaseTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CookReleaseMonitorRoot(
                onKeepScreenAwakeChanged = { keepAwake ->
                    if (keepAwake) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CookReleaseMonitorRoot(
    onKeepScreenAwakeChanged: (Boolean) -> Unit,
    viewModel: DischargeViewModel = viewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var notificationsGranted by remember { mutableStateOf(viewModel.canPostNotifications()) }
    var portalViewerUrl by remember { mutableStateOf<String?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = granted || viewModel.canPostNotifications()
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it } || viewModel.hasMeshPermissions()) {
            viewModel.setMeshEnabled(true)
        }
    }

    DisposableEffect(state.preferences.keepScreenAwake) {
        onKeepScreenAwakeChanged(state.preferences.keepScreenAwake)
        onDispose { }
    }

    fun openExternalUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    fun openOfficialPortalInApp(url: String) {
        portalViewerUrl = url
    }

    fun shareShiftReport() {
        val text = viewModel.buildShiftReportText() ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Cook County Release Shift Report")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(shareIntent, "Share Shift Report"))
    }

    CookJailReleaseTheme(themePreference = state.preferences.themePreference) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(
                                    text = "Cook Release Monitor",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                val subtitle = state.snapshot?.let {
                                    "Div 5 • ${it.statistics.totalActivelyReleasingCount} active • ${it.totalPagesFetched}p"
                                } ?: "Cook County Discharge Queue"
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        ),
                        actions = {
                            IconButton(onClick = { viewModel.cycleThemePreference() }) {
                                Icon(
                                    imageVector = if (state.preferences.themePreference == ThemePreference.DAYLIGHT) {
                                        Icons.Filled.LightMode
                                    } else {
                                        Icons.Filled.DarkMode
                                    },
                                    contentDescription = "Cycle Night/Day theme"
                                )
                            }
                            if (state.snapshot != null) {
                                IconButton(onClick = { shareShiftReport() }) {
                                    Icon(
                                        imageVector = Icons.Filled.Share,
                                        contentDescription = "Share shift handoff report"
                                    )
                                }
                            }
                            IconButton(
                                onClick = { viewModel.refreshQueue() },
                                enabled = !state.isLoading
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "Refresh discharge board"
                                )
                            }
                        }
                    )
                },
                bottomBar = {
                    val meshActive = state.mesh.transportState == MeshTransportState.ACTIVE
                    NavigationBar {
                        NavigationBarItem(
                            selected = selectedTab == 0,
                            onClick = { selectedTab = 0 },
                            icon = { Icon(Icons.AutoMirrored.Filled.ListAlt, contentDescription = "Queue") },
                            label = { Text("Queue") }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 1,
                            onClick = { selectedTab = 1 },
                            icon = { Icon(Icons.Filled.BarChart, contentDescription = "Stats") },
                            label = { Text("Stats") }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 2,
                            onClick = { selectedTab = 2 },
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (meshActive && state.mesh.peers.isNotEmpty()) {
                                            Badge { Text("${state.mesh.peers.size}") }
                                        }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (meshActive) Icons.Filled.BluetoothConnected else Icons.Filled.Bluetooth,
                                        contentDescription = "Nearby Chat"
                                    )
                                }
                            },
                            label = { Text("Nearby") }
                        )
                        NavigationBarItem(
                            selected = selectedTab == 3,
                            onClick = { selectedTab = 3 },
                            icon = { Icon(Icons.Filled.Tune, contentDescription = "Shift & Info") },
                            label = { Text("Shift") }
                        )
                    }
                }
            ) { innerPadding ->
                val contentModifier = Modifier.padding(innerPadding)
                when (selectedTab) {
                    0 -> QueueScreen(
                        state = state,
                        onSearchChange = viewModel::updateSearchQuery,
                        onFilterSelect = viewModel::selectFilter,
                        onSortSelect = viewModel::selectSortOrder,
                        onToggleWatch = { booking -> viewModel.toggleWatchBooking(booking) },
                        onRefresh = viewModel::refreshQueue,
                        onOpenStatistics = { selectedTab = 1 },
                        onStartBreak = { mins ->
                            if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            viewModel.startVolunteerBreak(mins)
                        },
                        onEndBreak = viewModel::endVolunteerBreak,
                        onOpenOfficialPortal = { openOfficialPortalInApp(DischargeRepository.OFFICIAL_PORTAL_URL) },
                        onOpenInmateLocator = { openExternalUrl(DischargeRepository.OFFICIAL_LOCATOR_URL) },
                        modifier = contentModifier
                    )
                    1 -> StatisticsScreen(
                        state = state,
                        onStartBreak = { mins ->
                            if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            viewModel.startVolunteerBreak(mins)
                        },
                        onEndBreak = viewModel::endVolunteerBreak,
                        onShareShiftReport = { shareShiftReport() },
                        modifier = contentModifier
                    )
                    2 -> ShiftMeshScreen(
                        mesh = state.mesh,
                        hasLiveBoardToShare = state.snapshot != null && !state.snapshot!!.isFromOfflineCache,
                        onToggleMesh = { enable ->
                            if (enable && !viewModel.hasMeshPermissions()) {
                                bluetoothPermissionLauncher.launch(BleMeshService.requiredPermissions())
                            } else {
                                viewModel.setMeshEnabled(enable)
                            }
                        },
                        onSendBeacon = viewModel::sendMeshBeacon,
                        onSendMessage = viewModel::sendMeshMessage,
                        onShareBoardOverMesh = viewModel::shareCurrentBoardToMesh,
                        onApplyRelayedBoard = {
                            viewModel.applyLatestRelayedBoard()
                            selectedTab = 0
                        },
                        onToggleMutePeer = viewModel::toggleMuteMeshPeer,
                        onClearHistory = viewModel::clearMeshHistory,
                        modifier = contentModifier
                    )
                    else -> ShiftAndInfoScreen(
                        state = state,
                        notificationsGranted = notificationsGranted,
                        onRequestNotificationPermission = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onToggleAutoRefresh = viewModel::toggleAutoRefresh,
                        onToggleKeepScreenAwake = viewModel::toggleKeepScreenAwake,
                        onSelectTheme = viewModel::setThemePreference,
                        onSetNotifyWatchlist = viewModel::setNotifyWatchlistChanges,
                        onSetNotifyImminent = viewModel::setNotifyImminentReleases,
                        onSetNotifyQueueCleared = viewModel::setNotifyQueueCleared,
                        onToggleBackgroundWatch = viewModel::toggleBackgroundWatch,
                        onAddWatchlist = viewModel::addOrUpdateWatchBooking,
                        onRemoveWatchlist = viewModel::removeWatchBooking,
                        onOpenUrl = { url ->
                            if (url == DischargeRepository.OFFICIAL_PORTAL_URL) {
                                openOfficialPortalInApp(url)
                            } else {
                                openExternalUrl(url)
                            }
                        },
                        modifier = contentModifier
                    )
                }
            }

            portalViewerUrl?.let { targetUrl ->
                OfficialPortalDialog(
                    url = targetUrl,
                    title = "Official CCSO Discharge Portal",
                    onDismiss = { portalViewerUrl = null },
                    onOpenInExternalBrowser = ::openExternalUrl
                )
            }
        }
    }
}
