package org.chicago.cookjailrelease.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.chicago.cookjailrelease.model.DetaineeRecord
import org.chicago.cookjailrelease.model.DischargeCategory
import org.chicago.cookjailrelease.model.FilterCategory
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.model.SortOrder
import org.chicago.cookjailrelease.ui.theme.LocalStatusPalette

@Composable
fun QueueScreen(
    state: DischargeUiState,
    onSearchChange: (String) -> Unit,
    onFilterSelect: (FilterCategory) -> Unit,
    onSortSelect: (SortOrder) -> Unit,
    onToggleWatch: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpenStatistics: () -> Unit,
    onStartBreak: (Int) -> Unit,
    onEndBreak: () -> Unit,
    onOpenOfficialPortal: () -> Unit,
    onOpenInmateLocator: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focusManager = LocalFocusManager.current
    val palette = LocalStatusPalette.current
    var showStatsAndFilters by rememberSaveable { mutableStateOf(false) }
    var expandImminent by rememberSaveable { mutableStateOf(true) }
    var expandWatched by rememberSaveable { mutableStateOf(true) }
    var expandReviewing by rememberSaveable { mutableStateOf(false) }
    var expandNoGo by rememberSaveable { mutableStateOf(false) }
    var expandDischarged by rememberSaveable { mutableStateOf(false) }

    val watchedSet = remember(state.watchlist) {
        state.watchlist.map { it.bookingNumber }.toSet()
    }

    val normalizedBookingQuery = remember(state.searchQuery) {
        state.searchQuery.trim().removePrefix("#").replace("-", "").replace(" ", "")
    }
    val isNumericSearch = normalizedBookingQuery.isNotEmpty() && normalizedBookingQuery.all { it.isDigit() }

    val filteredRecords = remember(
        state.snapshot,
        state.searchQuery,
        normalizedBookingQuery,
        isNumericSearch,
        state.filterCategory,
        state.sortOrder,
        watchedSet
    ) {
        val base = state.snapshot?.records.orEmpty()
        val query = state.searchQuery.trim()

        val afterQuery = if (query.isEmpty()) {
            base
        } else if (isNumericSearch) {
            base.filter { it.bookingNumber.contains(normalizedBookingQuery, ignoreCase = true) }
        } else {
            base.filter {
                it.bookingNumber.contains(query, ignoreCase = true) ||
                    it.dischargeStatus.contains(query, ignoreCase = true)
            }
        }

        // When actively searching a specific numeric booking #, search across ALL categories
        // so an active filter chip never hides a real match!
        val afterFilter = if (isNumericSearch) {
            afterQuery
        } else {
            when (state.filterCategory) {
                FilterCategory.ALL -> afterQuery
                FilterCategory.IMMINENT -> afterQuery.filter { it.category == DischargeCategory.IMMINENT }
                FilterCategory.ACTIVE_PROCESSING -> afterQuery.filter { it.category == DischargeCategory.ACTIVE_PROCESSING }
                FilterCategory.NO_GO_HOLD -> afterQuery.filter { it.category == DischargeCategory.NO_GO_HOLD }
                FilterCategory.DISCHARGED -> afterQuery.filter { it.category == DischargeCategory.DISCHARGED }
                FilterCategory.WATCHED -> afterQuery.filter { it.bookingNumber in watchedSet }
            }
        }

        when (state.sortOrder) {
            SortOrder.RELEASE_PRIORITY -> afterFilter.sortedWith(
                compareBy<DetaineeRecord>(
                    { categorySortWeight(it.category) },
                    { it.priorityRank ?: Int.MAX_VALUE },
                    { -it.progressPercent },
                    { it.boardPage },
                    { it.boardRowOnPage }
                )
            )
            SortOrder.BOARD_ORDER -> afterFilter.sortedWith(
                compareBy<DetaineeRecord>({ it.boardPage }, { it.boardRowOnPage })
            )
            SortOrder.BOOKING_NUMBER_DESC -> afterFilter.sortedByDescending { it.bookingNumber }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (state.isLoading) {
            item(key = "loading_bar") {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        state.errorMessage?.let { error ->
            item(key = "error_card") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = "Sync warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        state.snapshot?.let { snapshot ->
            item(key = "shift_decision_banner") {
                ShiftDecisionBanner(
                    snapshot = snapshot,
                    nextAutoRefreshInSec = state.nextAutoRefreshInSec,
                    isFromMeshRelay = state.isSnapshotFromMeshRelay
                )
            }

            item(key = "kpi_strip") {
                QueueKpiStrip(
                    snapshot = snapshot,
                    activeFilter = state.filterCategory,
                    onFilterSelect = onFilterSelect
                )
            }

            val breakAdvisory = snapshot.statistics.breakAdvisory
            val showBreakOnQueue = breakAdvisory.isPauseDetected ||
                state.activeBreakRemainingSec != null ||
                state.breakInterruptedByImminent
            if (showBreakOnQueue) {
                val warningWatchBooking = snapshot.records.firstOrNull { rec ->
                    rec.bookingNumber in watchedSet &&
                        rec.isActivelyReleasing &&
                        (rec.category == DischargeCategory.IMMINENT || rec.progressPercent >= 50)
                }?.bookingNumber
                item(key = "volunteer_break_card") {
                    VolunteerBreakCard(
                        advisory = breakAdvisory,
                        watchlistWarningBooking = warningWatchBooking,
                        activeBreakRemainingSec = state.activeBreakRemainingSec,
                        breakInterruptedByImminent = state.breakInterruptedByImminent,
                        showDetailedMetrics = false,
                        isMeshActive = state.mesh.transportState == org.chicago.cookjailrelease.mesh.MeshTransportState.ACTIVE,
                        breakPostedToMesh = state.breakPostedToMesh,
                        activeBreakReturnTimeLabel = state.activeBreakReturnTimeLabel,
                        onStartBreak = onStartBreak,
                        onEndBreak = onEndBreak
                    )
                }
            }
        } ?: run {
            if (!state.isLoading) {
                item(key = "empty_initial") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Unable to load discharge board yet.",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Button(onClick = onRefresh) {
                                Text("Try Again")
                            }
                        }
                    }
                }
            }
        }

        item(key = "search_bar") {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = onSearchChange,
                label = { Text("Search Booking #") },
                placeholder = { Text("Type or paste e.g. 20260610163") },
                leadingIcon = {
                    Icon(imageVector = Icons.Filled.Search, contentDescription = "Search")
                },
                trailingIcon = {
                    if (state.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchChange("") }) {
                            Icon(imageVector = Icons.Filled.Close, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Search
                ),
                keyboardActions = KeyboardActions(
                    onSearch = { focusManager.clearFocus() }
                ),
                supportingText = if (state.searchQuery.isNotBlank() && state.snapshot != null) {
                    {
                        val count = filteredRecords.size
                        Text(
                            text = if (count == 1) {
                                "1 matching record found across all ${state.snapshot.totalPagesFetched} board pages"
                            } else {
                                "$count matching records found across all ${state.snapshot.totalPagesFetched} board pages"
                            }
                        )
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        item(key = "stats_and_filters_collapsible") {
            val statsSummary = state.snapshot?.let { snap ->
                val st = snap.statistics
                val filterLabel = when (state.filterCategory) {
                    FilterCategory.ALL -> "All"
                    FilterCategory.IMMINENT -> "Imminent"
                    FilterCategory.ACTIVE_PROCESSING -> "Reviewing"
                    FilterCategory.NO_GO_HOLD -> "No Go"
                    FilterCategory.DISCHARGED -> "Discharged"
                    FilterCategory.WATCHED -> "Watched"
                }
                "Mean ${st.meanEstimatedWaitMin.toInt()}m • ${st.releasesLastHour}/hr • Filter: $filterLabel"
            } ?: "Tap to filter or sort the board"

            CollapsibleSectionCard(
                title = "Live Stats, Filters & Sort",
                summary = statsSummary,
                expanded = showStatsAndFilters,
                onToggle = { showStatsAndFilters = !showStatsAndFilters }
            ) {
                state.snapshot?.let { snap ->
                    LiveQueueStatsLineCard(
                        snapshot = snap,
                        onOpenStatistics = onOpenStatistics
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val chips = listOf(
                            FilterCategory.ALL to "All",
                            FilterCategory.IMMINENT to "Imminent",
                            FilterCategory.ACTIVE_PROCESSING to "Reviewing",
                            FilterCategory.NO_GO_HOLD to "No Go / Hold",
                            FilterCategory.DISCHARGED to "Discharged",
                            FilterCategory.WATCHED to "Watched (${watchedSet.size})"
                        )
                        chips.forEach { (cat, label) ->
                            FilterChip(
                                selected = state.filterCategory == cat,
                                onClick = { onFilterSelect(cat) },
                                label = { Text(label) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Sort:",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val sorts = listOf(
                            SortOrder.RELEASE_PRIORITY to "Release Priority",
                            SortOrder.BOARD_ORDER to "Official Board Page",
                            SortOrder.BOOKING_NUMBER_DESC to "Newest Booking #"
                        )
                        sorts.forEach { (order, label) ->
                            FilterChip(
                                selected = state.sortOrder == order,
                                onClick = { onSortSelect(order) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        if (state.snapshot != null && filteredRecords.isEmpty()) {
            item(key = "no_matches") {
                val query = normalizedBookingQuery.ifEmpty { state.searchQuery.trim() }
                val isDigitBooking = normalizedBookingQuery.length >= 6 && isNumericSearch
                val alreadyWatched = normalizedBookingQuery in watchedSet

                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = if (query.isNotEmpty()) {
                                "Booking #$query is not currently listed on the active discharge board."
                            } else {
                                "No detainees match this filter right now."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        if (isDigitBooking) {
                            Text(
                                text = "Detainees only appear on the board after discharge paperwork begins. Pin this booking number to alert you as soon as it appears, or check the Inmate Locator.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { onToggleWatch(normalizedBookingQuery) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = if (alreadyWatched) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        if (alreadyWatched) "Watching" else "Watch #$normalizedBookingQuery",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                OutlinedButton(onClick = onOpenInmateLocator) {
                                    Text("Inmate Locator")
                                }
                            }
                        }
                    }
                }
            }
        }

        val useGroupedAccordion = state.searchQuery.isBlank() &&
            state.filterCategory == FilterCategory.ALL &&
            filteredRecords.isNotEmpty()

        if (useGroupedAccordion) {
            val imminentList = filteredRecords.filter { it.category == DischargeCategory.IMMINENT }
            val watchedOtherList = filteredRecords.filter {
                it.bookingNumber in watchedSet && it.category != DischargeCategory.IMMINENT
            }
            val watchedOtherIds = watchedOtherList.map { it.bookingNumber }.toSet()
            val reviewingList = filteredRecords.filter {
                it.category == DischargeCategory.ACTIVE_PROCESSING && it.bookingNumber !in watchedOtherIds
            }
            val noGoList = filteredRecords.filter {
                it.category == DischargeCategory.NO_GO_HOLD && it.bookingNumber !in watchedOtherIds
            }
            val dischargedList = filteredRecords.filter {
                it.category == DischargeCategory.DISCHARGED && it.bookingNumber !in watchedOtherIds
            }

            val anyCollapsed = (imminentList.isNotEmpty() && !expandImminent) ||
                (watchedOtherList.isNotEmpty() && !expandWatched) ||
                (reviewingList.isNotEmpty() && !expandReviewing) ||
                (noGoList.isNotEmpty() && !expandNoGo) ||
                (dischargedList.isNotEmpty() && !expandDischarged)

            item(key = "queue_expand_toggle") {
                ExpandCollapseAllRow(
                    label = "${filteredRecords.size} total • Tap any group to expand",
                    anyCollapsed = anyCollapsed,
                    onToggleAll = { expandAll ->
                        expandImminent = expandAll
                        expandWatched = expandAll
                        expandReviewing = expandAll
                        expandNoGo = expandAll
                        expandDischarged = expandAll
                    }
                )
            }

            if (imminentList.isNotEmpty()) {
                item(key = "group_hdr_imminent") {
                    CollapsibleGroupHeader(
                        title = "Imminent Exits (Being Discharged)",
                        count = imminentList.size,
                        subtitle = "Est. 5–30 min exit at Division 5",
                        badgeBg = palette.imminentBg,
                        badgeFg = palette.imminentFg,
                        expanded = expandImminent,
                        onToggle = { expandImminent = !expandImminent }
                    )
                }
                if (expandImminent) {
                    items(imminentList, key = { it.bookingNumber }) { record ->
                        DetaineeCard(
                            record = record,
                            isWatched = record.bookingNumber in watchedSet,
                            onToggleWatch = { onToggleWatch(record.bookingNumber) }
                        )
                    }
                }
            }

            if (watchedOtherList.isNotEmpty()) {
                item(key = "group_hdr_watched") {
                    CollapsibleGroupHeader(
                        title = "Pinned Watchlist",
                        count = watchedOtherList.size,
                        subtitle = "Your saved bookings on the board",
                        badgeBg = MaterialTheme.colorScheme.tertiaryContainer,
                        badgeFg = MaterialTheme.colorScheme.tertiary,
                        expanded = expandWatched,
                        onToggle = { expandWatched = !expandWatched }
                    )
                }
                if (expandWatched) {
                    items(watchedOtherList, key = { it.bookingNumber }) { record ->
                        DetaineeCard(
                            record = record,
                            isWatched = true,
                            onToggleWatch = { onToggleWatch(record.bookingNumber) }
                        )
                    }
                }
            }

            if (reviewingList.isNotEmpty()) {
                val medianWait = state.snapshot?.statistics?.medianEstimatedWaitMin?.toInt() ?: 0
                item(key = "group_hdr_reviewing") {
                    CollapsibleGroupHeader(
                        title = "Actively Reviewing",
                        count = reviewingList.size,
                        subtitle = if (medianWait > 0) "Median est. wait ~${medianWait}m • Tap to view list" else "Tap to view full list",
                        badgeBg = palette.activeBg,
                        badgeFg = palette.activeFg,
                        expanded = expandReviewing,
                        onToggle = { expandReviewing = !expandReviewing }
                    )
                }
                if (expandReviewing) {
                    items(reviewingList, key = { it.bookingNumber }) { record ->
                        DetaineeCard(
                            record = record,
                            isWatched = false,
                            onToggleWatch = { onToggleWatch(record.bookingNumber) }
                        )
                    }
                }
            }

            if (noGoList.isNotEmpty()) {
                item(key = "group_hdr_nogo") {
                    CollapsibleGroupHeader(
                        title = "NO GO / Holds",
                        count = noGoList.size,
                        subtitle = "Blocked by hold — excluded from active wait ETA",
                        badgeBg = palette.noGoBg,
                        badgeFg = palette.noGoFg,
                        expanded = expandNoGo,
                        onToggle = { expandNoGo = !expandNoGo }
                    )
                }
                if (expandNoGo) {
                    items(noGoList, key = { it.bookingNumber }) { record ->
                        DetaineeCard(
                            record = record,
                            isWatched = false,
                            onToggleWatch = { onToggleWatch(record.bookingNumber) }
                        )
                    }
                }
            }

            if (dischargedList.isNotEmpty()) {
                item(key = "group_hdr_discharged") {
                    CollapsibleGroupHeader(
                        title = "Already Discharged (YES)",
                        count = dischargedList.size,
                        subtitle = "Check Division 5 exit area",
                        badgeBg = palette.dischargedBg,
                        badgeFg = palette.dischargedFg,
                        expanded = expandDischarged,
                        onToggle = { expandDischarged = !expandDischarged }
                    )
                }
                if (expandDischarged) {
                    items(dischargedList, key = { it.bookingNumber }) { record ->
                        DetaineeCard(
                            record = record,
                            isWatched = false,
                            onToggleWatch = { onToggleWatch(record.bookingNumber) }
                        )
                    }
                }
            }
        } else {
            items(filteredRecords, key = { it.bookingNumber }) { record ->
                DetaineeCard(
                    record = record,
                    isWatched = record.bookingNumber in watchedSet,
                    onToggleWatch = { onToggleWatch(record.bookingNumber) }
                )
            }
        }

        item(key = "compliance_footer") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Independent community support tool — not affiliated with or endorsed by the Cook County Sheriff's Office. Discharge processing can take up to 5 hours or longer depending on holds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onOpenOfficialPortal,
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    Text("Open Official Cook County Discharge Portal")
                }
            }
        }
    }
}

@Composable
private fun ShiftDecisionBanner(
    snapshot: QueueSnapshot,
    nextAutoRefreshInSec: Int?,
    isFromMeshRelay: Boolean
) {
    val palette = LocalStatusPalette.current
    val st = snapshot.statistics

    val (bgColor, fgColor, headline, guidance) = when {
        st.imminentCount > 0 -> Quadruple(
            palette.imminentBg,
            palette.imminentFg,
            "${st.imminentCount} Imminent Release${if (st.imminentCount == 1) "" else "s"} Now",
            buildString {
                append("${st.imminentCount} marked Being Discharged / final stage (est. 5–30 min exit). ")
                if (st.activeProcessingCount > 0) {
                    append("${st.activeProcessingCount} more actively reviewing. ")
                }
                if (st.noGoHoldCount > 0) {
                    append("${st.noGoHoldCount} NO GO hold(s) excluded.")
                }
            }
        )
        st.totalActivelyReleasingCount > 0 -> Quadruple(
            palette.activeBg,
            palette.activeFg,
            "${st.totalActivelyReleasingCount} Actively in Release Queue",
            buildString {
                append("Mean est. wait ~${st.meanEstimatedWaitMin.toInt()} min ")
                append("(median ${st.medianEstimatedWaitMin.toInt()} min). ")
                if (st.noGoHoldCount > 0) {
                    append("${st.noGoHoldCount} NO GO hold(s) separated below.")
                } else {
                    append("No imminent exits posted yet.")
                }
            }
        )
        else -> Quadruple(
            palette.clearBannerBg,
            palette.clearBannerFg,
            "Active Release Queue Clear (0 Pending)",
            if (st.noGoHoldCount > 0) {
                "No active discharges are pending. Only ${st.noGoHoldCount} NO GO hold(s) and ${st.dischargedOnBoardCount} already discharged record(s) remain."
            } else {
                "No active discharges are pending on the Cook County board right now."
            }
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = BorderStroke(1.dp, fgColor.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = headline,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = fgColor,
                    modifier = Modifier.weight(1f)
                )
                if (isFromMeshRelay) {
                    Surface(
                        color = palette.dischargedBg,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = "VIA MESH",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = palette.dischargedFg,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                } else if (snapshot.isFromOfflineCache) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = "CACHED",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Text(
                text = guidance,
                style = MaterialTheme.typography.bodyMedium,
                color = fgColor.copy(alpha = 0.92f)
            )

            HorizontalDivider(color = fgColor.copy(alpha = 0.22f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val clockText = snapshot.officialBoardTimestamp
                    ?: "Synced ${ShiftReportFormatter.formatLocalSyncTime(snapshot.fetchedAtMs)}"
                Text(
                    text = clockText,
                    style = MaterialTheme.typography.labelSmall,
                    color = fgColor.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (nextAutoRefreshInSec != null) {
                    val m = nextAutoRefreshInSec / 60
                    val s = nextAutoRefreshInSec % 60
                    Text(
                        text = String.format(" • Shift sync %d:%02d", m, s),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = fgColor
                    )
                }
            }
        }
    }
}

@Composable
private fun QueueKpiStrip(
    snapshot: QueueSnapshot,
    activeFilter: FilterCategory,
    onFilterSelect: (FilterCategory) -> Unit
) {
    val palette = LocalStatusPalette.current
    val st = snapshot.statistics

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        KpiTile(
            label = "Imminent",
            value = st.imminentCount.toString(),
            bg = palette.imminentBg,
            fg = palette.imminentFg,
            selected = activeFilter == FilterCategory.IMMINENT,
            onClick = {
                onFilterSelect(
                    if (activeFilter == FilterCategory.IMMINENT) FilterCategory.ALL else FilterCategory.IMMINENT
                )
            },
            modifier = Modifier.weight(1f)
        )
        KpiTile(
            label = "Reviewing",
            value = st.activeProcessingCount.toString(),
            bg = palette.activeBg,
            fg = palette.activeFg,
            selected = activeFilter == FilterCategory.ACTIVE_PROCESSING,
            onClick = {
                onFilterSelect(
                    if (activeFilter == FilterCategory.ACTIVE_PROCESSING) FilterCategory.ALL else FilterCategory.ACTIVE_PROCESSING
                )
            },
            modifier = Modifier.weight(1f)
        )
        KpiTile(
            label = "No Go",
            value = st.noGoHoldCount.toString(),
            bg = palette.noGoBg,
            fg = palette.noGoFg,
            selected = activeFilter == FilterCategory.NO_GO_HOLD,
            onClick = {
                onFilterSelect(
                    if (activeFilter == FilterCategory.NO_GO_HOLD) FilterCategory.ALL else FilterCategory.NO_GO_HOLD
                )
            },
            modifier = Modifier.weight(1f)
        )
        KpiTile(
            label = "Released",
            value = st.dischargedOnBoardCount.toString(),
            bg = palette.dischargedBg,
            fg = palette.dischargedFg,
            selected = activeFilter == FilterCategory.DISCHARGED,
            onClick = {
                onFilterSelect(
                    if (activeFilter == FilterCategory.DISCHARGED) FilterCategory.ALL else FilterCategory.DISCHARGED
                )
            },
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun KpiTile(
    label: String,
    value: String,
    bg: Color,
    fg: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) fg else fg.copy(alpha = 0.25f)
        ),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = fg
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = fg.copy(alpha = 0.9f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun LiveQueueStatsLineCard(
    snapshot: QueueSnapshot,
    onOpenStatistics: () -> Unit
) {
    val st = snapshot.statistics
    val ql = st.queueLengthStats
    val palette = LocalStatusPalette.current

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenStatistics)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "LIVE STATS",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    ql.deltaFromPrevious?.let { delta ->
                        val (chipBg, chipFg, chipText) = when {
                            delta < 0 -> Triple(palette.imminentBg, palette.imminentFg, "↓ $delta")
                            delta > 0 -> Triple(palette.noGoBg, palette.noGoFg, "↑ +$delta")
                            else -> Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, "Steady")
                        }
                        Surface(color = chipBg, shape = RoundedCornerShape(6.dp)) {
                            Text(
                                text = chipText,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = chipFg,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = "Charts & Details →",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                QuickStatCell(
                    label = "Avg Queue",
                    value = if (ql.sampleCount >= 2) {
                        String.format(Locale.US, "%.1f", ql.meanLength)
                    } else {
                        ql.currentLength.toString()
                    },
                    sub = if (ql.sampleCount >= 2) {
                        "Now ${ql.currentLength} • Pk ${ql.maxLength}"
                    } else {
                        "Active queue"
                    },
                    modifier = Modifier.weight(1f)
                )
                QuickStatCell(
                    label = "Mean Wait",
                    value = "${st.meanEstimatedWaitMin.toInt()}m",
                    sub = String.format(Locale.US, "%.1f hrs avg", st.meanEstimatedWaitMin / 60.0),
                    modifier = Modifier.weight(1f)
                )
                QuickStatCell(
                    label = "Median",
                    value = "${st.medianEstimatedWaitMin.toInt()}m",
                    sub = "IQR ${st.iqrWaitMin.first}–${st.iqrWaitMin.second}",
                    modifier = Modifier.weight(1f)
                )
                QuickStatCell(
                    label = "Pace",
                    value = "${st.releasesLastHour}/hr",
                    sub = when {
                        st.totalActivelyReleasingCount == 0 -> "Clear"
                        st.estimatedClearanceHours == null -> "Paused"
                        else -> String.format(Locale.US, "~%.1fh ETA", st.estimatedClearanceHours)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun QuickStatCell(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(
            text = sub,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DetaineeCard(
    record: DetaineeRecord,
    isWatched: Boolean,
    onToggleWatch: () -> Unit
) {
    val palette = LocalStatusPalette.current
    val (badgeBg, badgeFg, badgeLabel) = when (record.category) {
        DischargeCategory.IMMINENT -> Triple(palette.imminentBg, palette.imminentFg, "IMMINENT")
        DischargeCategory.ACTIVE_PROCESSING -> Triple(palette.activeBg, palette.activeFg, "REVIEWING")
        DischargeCategory.NO_GO_HOLD -> Triple(palette.noGoBg, palette.noGoFg, "NO GO / HOLD")
        DischargeCategory.DISCHARGED -> Triple(palette.dischargedBg, palette.dischargedFg, "DISCHARGED")
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (record.category == DischargeCategory.IMMINENT || isWatched) 1.5.dp else 1.dp,
            color = if (record.category == DischargeCategory.IMMINENT) {
                badgeFg.copy(alpha = 0.65f)
            } else if (isWatched) {
                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Booking #${record.bookingNumber}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    val intakeMeta = buildString {
                        append("Board Pg ${record.boardPage}, Row ${record.boardRowOnPage}")
                        record.priorityRank?.let { append(" • Priority #$it") }
                        record.intakeAgeDays?.let { days ->
                            val ageLabel = when (days) {
                                0 -> "Same-day intake"
                                1 -> "1 day ago"
                                else -> "$days days ago"
                            }
                            append(" • $ageLabel")
                        }
                    }
                    Text(
                        text = intakeMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        color = badgeBg,
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = badgeFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    IconButton(onClick = onToggleWatch) {
                        Icon(
                            imageVector = if (isWatched) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                            contentDescription = if (isWatched) "Remove from watchlist" else "Watch booking",
                            tint = if (isWatched) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = record.dischargeStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${record.progressPercent}%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = badgeFg
                )
            }

            LinearProgressIndicator(
                progress = { (record.progressPercent / 100f).coerceIn(0f, 1f) },
                color = badgeFg,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
            )

            val waitText = when (record.category) {
                DischargeCategory.DISCHARGED -> "Discharged (YES) — check Division 5 exit area"
                DischargeCategory.NO_GO_HOLD -> "Blocked by hold — excluded from active release ETA"
                DischargeCategory.IMMINENT -> "Est. Remaining: ${record.estimatedMinutesRemaining.first}–${record.estimatedMinutesRemaining.last} min (imminent exit)"
                DischargeCategory.ACTIVE_PROCESSING -> "Est. Remaining: ${record.estimatedMinutesRemaining.first}–${record.estimatedMinutesRemaining.last} min (up to 5 hrs total)"
            }
            Text(
                text = waitText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun categorySortWeight(category: DischargeCategory): Int {
    return when (category) {
        DischargeCategory.IMMINENT -> 0
        DischargeCategory.ACTIVE_PROCESSING -> 1
        DischargeCategory.NO_GO_HOLD -> 2
        DischargeCategory.DISCHARGED -> 3
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
