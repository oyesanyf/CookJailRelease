package org.chicago.cookjailrelease.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import org.chicago.cookjailrelease.mesh.MeshShiftMessage
import org.chicago.cookjailrelease.mesh.MeshTransportState
import org.chicago.cookjailrelease.mesh.MeshUiSnapshot
import org.chicago.cookjailrelease.mesh.VolunteerShiftBeacon
import org.chicago.cookjailrelease.ui.theme.LocalStatusPalette

@Composable
fun ShiftMeshScreen(
    mesh: MeshUiSnapshot,
    hasLiveBoardToShare: Boolean,
    onToggleMesh: (Boolean) -> Unit,
    onSendBeacon: (VolunteerShiftBeacon) -> Unit,
    onSendMessage: (String) -> Unit,
    onShareBoardOverMesh: () -> Unit,
    onApplyRelayedBoard: () -> Unit,
    onToggleMutePeer: (String) -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalStatusPalette.current
    val focusManager = LocalFocusManager.current
    var draft by remember { mutableStateOf("") }
    var expandPrivacy by rememberSaveable { mutableStateOf(false) }
    val isActive = mesh.transportState == MeshTransportState.ACTIVE

    Column(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "mesh_welcome_card") {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isActive) palette.activeBg else MaterialTheme.colorScheme.surface
                    ),
                    border = BorderStroke(
                        width = if (isActive) 1.5.dp else 1.dp,
                        color = if (isActive) palette.activeFg.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier.fillMaxWidth()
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
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isActive) Icons.Filled.BluetoothConnected else Icons.Filled.Bluetooth,
                                    contentDescription = null,
                                    tint = if (isActive) palette.activeFg else MaterialTheme.colorScheme.primary
                                )
                                Column {
                                    Text(
                                        text = "Division 5 Nearby Chat",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isActive) palette.activeFg else MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = if (isActive) {
                                            "${mesh.peers.size} nearby • You: ${mesh.localHandle}"
                                        } else {
                                            "Off by default • Bitchat Bluetooth mesh"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isActive) palette.activeFg.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Switch(
                                checked = isActive,
                                onCheckedChange = onToggleMesh
                            )
                        }

                        Text(
                            text = "Coordinate with nearby volunteers and waiting families outside Division 5 over Bluetooth — no phone numbers, accounts, or cell data required.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isActive) palette.activeFg.copy(alpha = 0.92f) else MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        mesh.statusNote?.let { note ->
                            Text(
                                text = note,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = if (isActive) palette.activeFg else MaterialTheme.colorScheme.error
                            )
                        }

                        if (!isActive) {
                            Button(
                                onClick = { onToggleMesh(true) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Turn On Nearby Bluetooth Chat")
                            }
                        } else if (hasLiveBoardToShare) {
                            OutlinedButton(
                                onClick = onShareBoardOverMesh,
                                border = BorderStroke(1.dp, palette.activeFg.copy(alpha = 0.55f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    Icons.Filled.Share,
                                    contentDescription = null,
                                    tint = palette.activeFg,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Relay Live Board Summary to Nearby Phones", color = palette.activeFg)
                            }
                        }
                    }
                }
            }

            mesh.latestRelayedSummary?.let { relayed ->
                item(key = "relayed_board_card") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = palette.dischargedBg),
                        border = BorderStroke(1.dp, palette.dischargedFg.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Board Update Received via Local Bluetooth Mesh",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = palette.dischargedFg
                            )
                            Text(
                                text = "${relayed.imminentCount} imminent • ${relayed.activeProcessingCount} reviewing • ${relayed.noGoHoldCount} NO GO • ${relayed.dischargedOnBoardCount} released",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.dischargedFg
                            )
                            Text(
                                text = "From ${relayed.relayedByHandle.ifBlank { "nearby volunteer" }} • ${relayed.officialBoardTimestamp ?: ShiftReportFormatter.formatLocalSyncTime(relayed.fetchedAtMs)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.dischargedFg.copy(alpha = 0.85f)
                            )
                            OutlinedButton(
                                onClick = onApplyRelayedBoard,
                                border = BorderStroke(1.dp, palette.dischargedFg.copy(alpha = 0.6f))
                            ) {
                                Text("View on Queue Tab", color = palette.dischargedFg)
                            }
                        }
                    }
                }
            }

            if (isActive) {
                item(key = "nearby_peers_strip") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Nearby Volunteers (${mesh.peers.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (mesh.peers.isEmpty()) {
                            Text(
                                text = "Waiting for nearby Cook Release Monitor devices to link over Bluetooth (~30–100 ft). Messages deliver once at least 1 volunteer links.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                mesh.peers.forEach { peer ->
                                    SuggestionChip(
                                        onClick = {},
                                        label = { Text("${peer.handle} (${peer.rssi} dBm)") }
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "quick_beacons") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Quick Volunteer Check-Ins",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            VolunteerShiftBeacon.entries.forEach { beacon ->
                                SuggestionChip(
                                    onClick = { onSendBeacon(beacon) },
                                    label = { Text(beacon.label) }
                                )
                            }
                        }
                    }
                }

                item(key = "chat_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Nearby Messages (${mesh.messages.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        if (mesh.messages.isNotEmpty()) {
                            IconButton(onClick = onClearHistory) {
                                Icon(
                                    Icons.Filled.DeleteSweep,
                                    contentDescription = "Clear local mesh chat"
                                )
                            }
                        }
                    }
                }

                if (mesh.messages.isEmpty()) {
                    item(key = "empty_chat") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Listening for nearby Cook Release Monitor and Bitchat phones (~30–100m via BLE mesh). Tap a quick check-in above or say hi below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                } else {
                    items(mesh.messages, key = { it.id }) { msg ->
                        MeshMessageBubble(
                            msg = msg,
                            onMutePeer = { onToggleMutePeer(msg.senderIdHex) }
                        )
                    }
                }
            }

            item(key = "mesh_privacy_banner") {
                CollapsibleSectionCard(
                    title = "Privacy Reminder",
                    summary = "Public Bluetooth range • Watchlists are never sent",
                    expanded = expandPrivacy,
                    onToggle = { expandPrivacy = !expandPrivacy },
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = "Nearby Bluetooth messages are public to anyone within Bluetooth range. Never share private names or case details here. Your pinned Watchlist and notes stay strictly on your phone and are never broadcast.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        if (isActive) {
            HorizontalDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 240) draft = it },
                    placeholder = { Text("Message nearby volunteers...") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (draft.isNotBlank()) {
                                onSendMessage(draft)
                                draft = ""
                                focusManager.clearFocus()
                            }
                        }
                    ),
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        if (draft.isNotBlank()) {
                            onSendMessage(draft)
                            draft = ""
                            focusManager.clearFocus()
                        }
                    },
                    enabled = draft.isNotBlank()
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send nearby message")
                }
            }
        }
    }
}

@Composable
private fun MeshMessageBubble(
    msg: MeshShiftMessage,
    onMutePeer: () -> Unit
) {
    val palette = LocalStatusPalette.current
    val bubbleBg = if (msg.isFromSelf) palette.activeBg else MaterialTheme.colorScheme.surface
    val accent = if (msg.isFromSelf) palette.activeFg else MaterialTheme.colorScheme.primary

    Surface(
        color = bubbleBg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val hopText = if (msg.isFromSelf) {
                    "You (${msg.senderHandle})"
                } else {
                    "${msg.senderHandle} • ${msg.hopCount} hop${if (msg.hopCount == 1) "" else "s"}"
                }
                Text(
                    text = hopText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = ShiftReportFormatter.formatLocalSyncTime(msg.timestampMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!msg.isFromSelf) {
                        IconButton(
                            onClick = onMutePeer,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Block,
                                contentDescription = "Mute ${msg.senderHandle}",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            Text(
                text = msg.text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (msg.isFromSelf) palette.activeFg else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
