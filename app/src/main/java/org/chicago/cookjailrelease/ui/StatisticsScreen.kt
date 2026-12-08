package org.chicago.cookjailrelease.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.chicago.cookjailrelease.model.QueueSnapshot
import org.chicago.cookjailrelease.ui.theme.LocalStatusPalette
import java.util.Locale

@Composable
fun StatisticsScreen(
    state: DischargeUiState,
    onShareShiftReport: () -> Unit,
    modifier: Modifier = Modifier
) {
    val snapshot = state.snapshot

    if (snapshot == null) {
        Column(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Statistics will populate after the first live sync.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    val stats = snapshot.statistics
    val palette = LocalStatusPalette.current

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "wait_stats_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Cross-Sectional Wait Estimates",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    val holdLabel = if (stats.noGoHoldCount == 1) "1 NO GO hold" else "${stats.noGoHoldCount} NO GO holds"
                    Text(
                        text = "Computed strictly across ${stats.totalActivelyReleasingCount} actively releasing detainees ($holdLabel and ${stats.dischargedOnBoardCount} discharged excluded).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    StatRow(
                        label = "Mean Est. Wait",
                        value = "${stats.meanEstimatedWaitMin.toInt()} min (${String.format(Locale.US, "%.1f", stats.meanEstimatedWaitMin / 60.0)} hrs)"
                    )
                    StatRow(
                        label = "Median Wait (50th %)",
                        value = "${stats.medianEstimatedWaitMin.toInt()} min"
                    )
                    StatRow(
                        label = "Typical Spread (IQR 25–75%)",
                        value = "${stats.iqrWaitMin.first}–${stats.iqrWaitMin.second} min"
                    )
                    StatRow(
                        label = "Std. Deviation (SD)",
                        value = "±${stats.stdDevEstimatedWaitMin.toInt()} min"
                    )
                }
            }
        }

        item(key = "flow_throughput_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Release Pace & Queue Clearance",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    HorizontalDivider()
                    StatRow(
                        label = "Releases Observed (Last 60m)",
                        value = "${stats.releasesLastHour} discharged"
                    )
                    StatRow(
                        label = "Releases Observed (Last 3h)",
                        value = "${stats.releasesLast3Hours} discharged"
                    )
                    val etaText = when {
                        stats.totalActivelyReleasingCount == 0 -> "Clear now (0 active)"
                        stats.estimatedClearanceHours == null -> "Paused (0/hr observed)"
                        else -> String.format(Locale.US, "~%.1f hrs at current pace", stats.estimatedClearanceHours)
                    }
                    StatRow(label = "Est. Queue Clearance (ETA)", value = etaText)
                    StatRow(
                        label = "NO GO / Hold Rate",
                        value = "${stats.noGoHoldRatePercent}% (${stats.noGoHoldCount} of ${stats.totalActivelyReleasingCount + stats.noGoHoldCount} non-discharged)"
                    )
                }
            }
        }

        item(key = "empirical_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Observed Shift Turnaround (72h On-Device)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (stats.observedCompletedCount > 0 &&
                        stats.observedMeanDurationMin != null &&
                        stats.observedMedianDurationMin != null
                    ) {
                        val ciSuffix = stats.observedCi95HalfWidthMin?.let {
                            String.format(Locale.US, " (±%.0f min 95%% CI)", it)
                        }.orEmpty()
                        StatRow(
                            label = "Tracked Completions",
                            value = "n = ${stats.observedCompletedCount}"
                        )
                        StatRow(
                            label = "Observed Mean Duration",
                            value = "${stats.observedMeanDurationMin.toInt()} min$ciSuffix"
                        )
                        StatRow(
                            label = "Observed Median Duration",
                            value = "${stats.observedMedianDurationMin.toInt()} min"
                        )
                        StatRow(
                            label = "Observed Min – Max Range",
                            value = "${stats.observedMinDurationMin}–${stats.observedMaxDurationMin} min"
                        )
                        if (stats.observedImminentToExitCount > 0 && stats.observedImminentToExitMeanMin != null) {
                            HorizontalDivider()
                            StatRow(
                                label = "Being Discharged -> Exit Mean",
                                value = "${stats.observedImminentToExitMeanMin.toInt()} min (n = ${stats.observedImminentToExitCount})"
                            )
                        }
                    } else {
                        Text(
                            text = "Tracking ${state.trackedObservationsCount} booking number(s) locally. Keep Shift Mode (3-min auto-refresh) or Background Watch enabled so the app timestamps each booking from first-seen to YES discharge and calculates real empirical turnaround times.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        item(key = "stage_breakdown_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Board Stage Breakdown (${stats.totalBoardCount} Total)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    HorizontalDivider()
                    if (stats.allStageBreakdown.isEmpty()) {
                        Text(
                            text = "No entries on board.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val denom = stats.totalBoardCount.coerceAtLeast(1).toFloat()
                        stats.allStageBreakdown.forEach { (stage, count) ->
                            val ratio = (count / denom).coerceIn(0f, 1f)
                            val pct = (ratio * 100f).toInt()
                            val lower = stage.lowercase(Locale.US)
                            val barColor = when {
                                lower.startsWith("no go") || lower.contains("hold") -> palette.noGoFg
                                lower.contains("being discharged") -> palette.imminentFg
                                lower == "discharged" -> palette.dischargedFg
                                else -> palette.activeFg
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = stage,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = "$count ($pct%)",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = barColor
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { ratio },
                                    color = barColor,
                                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "cohort_card") {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Intake Cohort Age Breakdown (Active Queue)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Parsed from Cook County YYYYMMDD booking prefixes. Long-term detainees often require additional property and warrant clearance.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    val activeTotal = stats.totalActivelyReleasingCount.coerceAtLeast(1)
                    CohortBarRow(
                        label = "Same-Day Intakes (0d)",
                        count = stats.sameDayCount,
                        total = activeTotal,
                        color = palette.imminentFg
                    )
                    CohortBarRow(
                        label = "Recent Intakes (1–7 days)",
                        count = stats.recent1To7DaysCount,
                        total = activeTotal,
                        color = palette.activeFg
                    )
                    CohortBarRow(
                        label = "Long-Term Detainees (> 7 days)",
                        count = stats.longTermOver7DaysCount,
                        total = activeTotal,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
        }

        item(key = "share_report_button") {
            Button(
                onClick = onShareShiftReport,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Share,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Share Shift Handoff Report (SMS / Signal / WhatsApp)")
            }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun CohortBarRow(
    label: String,
    count: Int,
    total: Int,
    color: androidx.compose.ui.graphics.Color
) {
    val ratio = (count.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    val pct = (ratio * 100f).toInt()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = "$count ($pct%)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
        LinearProgressIndicator(
            progress = { ratio },
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
        )
    }
}
