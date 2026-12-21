package org.chicago.cookjailrelease.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.chicago.cookjailrelease.model.BreakWindowStatus
import org.chicago.cookjailrelease.model.VolunteerBreakAdvisory
import org.chicago.cookjailrelease.ui.theme.LocalStatusPalette
import java.util.Locale

@Composable
fun VolunteerBreakCard(
    advisory: VolunteerBreakAdvisory,
    watchlistWarningBooking: String?,
    activeBreakRemainingSec: Int?,
    breakInterruptedByImminent: Boolean,
    showDetailedMetrics: Boolean,
    isMeshActive: Boolean = false,
    breakPostedToMesh: Boolean = false,
    activeBreakReturnTimeLabel: String? = null,
    onStartBreak: (Int) -> Unit,
    onEndBreak: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalStatusPalette.current
    val isOnBreak = activeBreakRemainingSec != null

    val (cardBg, accentFg, badgeLabel) = when {
        breakInterruptedByImminent -> Triple(
            palette.noGoBg,
            palette.noGoFg,
            "RETURN TO DIV 5"
        )
        isOnBreak -> Triple(
            palette.dischargedBg,
            palette.dischargedFg,
            "ON BREAK"
        )
        advisory.status == BreakWindowStatus.EXTENDED_BREAK_QUEUE_CLEAR -> Triple(
            palette.dischargedBg,
            palette.dischargedFg,
            "QUEUE CLEAR"
        )
        advisory.status == BreakWindowStatus.PAUSE_RECOMMENDED_BREAK -> Triple(
            palette.dischargedBg,
            palette.dischargedFg,
            "DISCHARGE PAUSE"
        )
        advisory.status == BreakWindowStatus.SHORT_ROTATION_ONLY -> Triple(
            MaterialTheme.colorScheme.surface,
            MaterialTheme.colorScheme.tertiary,
            "SHORT ROTATION"
        )
        else -> Triple(
            MaterialTheme.colorScheme.surface,
            palette.imminentFg,
            "STAY POSTED"
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(
            width = if (breakInterruptedByImminent || isOnBreak || advisory.isPauseDetected) 1.5.dp else 1.dp,
            color = accentFg.copy(alpha = 0.45f)
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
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
                    Icon(
                        imageVector = when {
                            breakInterruptedByImminent -> Icons.Filled.Warning
                            isOnBreak -> Icons.Filled.Timer
                            else -> Icons.Filled.LocalCafe
                        },
                        contentDescription = null,
                        tint = accentFg,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = if (showDetailedMetrics) "Volunteer Break & Activity" else "Volunteer Break Window",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = accentFg
                    )
                }

                Surface(
                    color = accentFg.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = accentFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            if (breakInterruptedByImminent) {
                Text(
                    text = "Imminent release posted — wrap up your break and return to Division 5.",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = accentFg
                )
                Text(
                    text = advisory.guidance,
                    style = MaterialTheme.typography.bodySmall,
                    color = accentFg.copy(alpha = 0.92f)
                )
                Button(
                    onClick = onEndBreak,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = accentFg,
                        contentColor = cardBg
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Dismiss / I'm Back at Division 5")
                }
            } else if (activeBreakRemainingSec != null) {
                val mins = activeBreakRemainingSec / 60
                val secs = activeBreakRemainingSec % 60
                Text(
                    text = String.format(Locale.US, "Break Timer: %d:%02d remaining", mins, secs),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = accentFg
                )
                Text(
                    text = "Shift Mode (3-min auto-refresh) and Imminent Release alerts are active. If anyone enters Being Discharged early, we'll alert you right away.",
                    style = MaterialTheme.typography.bodySmall,
                    color = accentFg.copy(alpha = 0.9f)
                )
                Text(
                    text = advisory.evidenceSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = accentFg.copy(alpha = 0.8f)
                )
                Text(
                    text = if (breakPostedToMesh) {
                        val backSuffix = activeBreakReturnTimeLabel?.let { " (back ~$it)" }.orEmpty()
                        "Posted to Nearby Bluetooth Chat$backSuffix — ending your break will also notify teammates."
                    } else if (isMeshActive) {
                        "Nearby Bluetooth Chat is ON — ending your break will notify nearby volunteers."
                    } else {
                        "Tip: Turn on Nearby Bluetooth Chat to automatically post break updates to nearby volunteers."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = accentFg.copy(alpha = 0.85f)
                )
                OutlinedButton(
                    onClick = onEndBreak,
                    border = BorderStroke(1.dp, accentFg.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("End Break / I'm Back", color = accentFg)
                }
            } else {
                Text(
                    text = advisory.headline,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (advisory.isPauseDetected) accentFg else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = advisory.guidance,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (advisory.isPauseDetected) {
                        accentFg.copy(alpha = 0.9f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = advisory.evidenceSummary,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (advisory.isPauseDetected) {
                            accentFg.copy(alpha = 0.85f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.weight(1f)
                    )
                }

                if (advisory.status == BreakWindowStatus.PAUSE_RECOMMENDED_BREAK) {
                    val confidenceText = if (advisory.isVerifiedByShiftHistory) {
                        "Verified by ${advisory.monitoringSpanMinutes}m of live shift tracking"
                    } else {
                        "Initial board snapshot — verifying pause over next 15 min of polling"
                    }
                    Text(
                        text = confidenceText,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = accentFg.copy(alpha = 0.85f)
                    )
                }

                if (watchlistWarningBooking != null && advisory.recommendedBreakMaxMinutes > 0) {
                    Surface(
                        color = palette.noGoBg,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Watchlist heads-up: pinned booking #$watchlistWarningBooking is active and advancing — keep notifications on before stepping away.",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.noGoFg,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                if (advisory.recommendedBreakMaxMinutes >= 10 &&
                    (advisory.isPauseDetected || showDetailedMetrics)
                ) {
                    val quickOptions = buildQuickBreakOptions(
                        minMin = advisory.recommendedBreakMinMinutes,
                        maxMin = advisory.recommendedBreakMaxMinutes
                    )
                    if (quickOptions.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            quickOptions.forEachIndexed { idx, mins ->
                                if (idx == 0 && advisory.isPauseDetected) {
                                    Button(
                                        onClick = { onStartBreak(mins) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = accentFg,
                                            contentColor = cardBg
                                        ),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Timer,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Start ${mins}m Break")
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onStartBreak(mins) },
                                        border = BorderStroke(1.dp, accentFg.copy(alpha = 0.55f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("${mins}m Break", color = accentFg)
                                    }
                                }
                            }
                        }
                        Text(
                            text = if (isMeshActive) {
                                "Nearby Bluetooth Chat is ON — starting a break automatically posts a coverage message to nearby volunteers."
                            } else {
                                "Turn on Nearby Bluetooth Chat to automatically announce breaks to nearby volunteers."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (advisory.isPauseDetected) {
                                accentFg.copy(alpha = 0.82f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }

            if (showDetailedMetrics) {
                var metricsExpanded by rememberSaveable { mutableStateOf(false) }
                val metricFg = if (advisory.isPauseDetected || isOnBreak) accentFg else MaterialTheme.colorScheme.onSurface
                HorizontalDivider(color = accentFg.copy(alpha = 0.2f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { metricsExpanded = !metricsExpanded }
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (metricsExpanded) "Hide Activity Details" else "Show Activity Details",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = accentFg
                    )
                    Icon(
                        imageVector = if (metricsExpanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                        contentDescription = if (metricsExpanded) "Collapse activity details" else "Expand activity details",
                        tint = accentFg,
                        modifier = Modifier.size(18.dp)
                    )
                }
                AnimatedVisibility(visible = metricsExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        BreakMetricRow(
                            label = "Shift Monitoring Span",
                            value = if (advisory.monitoringSpanMinutes > 0) "${advisory.monitoringSpanMinutes} min" else "Initial sync",
                            fg = metricFg
                        )
                        BreakMetricRow(
                            label = "Time Since Last Observed Discharge",
                            value = advisory.minutesSinceLastDischarge?.let { "${it} min ago" } ?: "None observed in session",
                            fg = metricFg
                        )
                        BreakMetricRow(
                            label = "Board Quiet (No Status Changes)",
                            value = advisory.minutesSinceLastBoardActivity?.let { "${it} min" } ?: "Collecting history",
                            fg = metricFg
                        )
                        BreakMetricRow(
                            label = "Earliest Active Exit Estimate",
                            value = advisory.nearestExpectedExitMinutes?.let { "≥ $it min (max ${advisory.highestActiveProgressPercent}% progress)" }
                                ?: "Clear (0 active)",
                            fg = metricFg
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BreakMetricRow(
    label: String,
    value: String,
    fg: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = fg.copy(alpha = 0.78f),
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            textAlign = TextAlign.End
        )
    }
}

private fun buildQuickBreakOptions(minMin: Int, maxMin: Int): List<Int> {
    if (maxMin < 10) return emptyList()
    val first = minMin.coerceIn(10, maxMin)
    val second = maxMin.coerceAtMost(45)
    return if (second - first >= 5) listOf(first, second) else listOf(first)
}
