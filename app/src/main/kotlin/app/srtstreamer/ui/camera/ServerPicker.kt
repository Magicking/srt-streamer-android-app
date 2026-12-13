package app.srtstreamer.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.srtstreamer.R
import app.srtstreamer.ui.servers.ModeHint
import app.srtstreamer.ui.servers.ServerSummary
import app.srtstreamer.ui.servers.addressText
import app.srtstreamer.ui.theme.StreamColors

private val ChipShape = RoundedCornerShape(50)

/** The address is dropped below this width so the name keeps its room. */
private val AddressMinWidth = 200.dp

/** Shows the active server; tapping it opens the picker. Visibly locked while a stream runs. */
@Composable
fun ServerChip(server: ServerSummary, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val address = addressText(server.address)
    val description = stringResource(R.string.server_chip_description, server.name, address)
    val locked = stringResource(R.string.server_chip_locked)
    val openLabel = stringResource(R.string.server_chip_open)
    val content = if (enabled) StreamColors.OnScrim else StreamColors.OnScrimMuted.copy(alpha = 0.45f)
    BoxWithConstraints(modifier) {
        val showAddress = maxWidth >= AddressMinWidth
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(ChipShape)
                .background(StreamColors.Scrim)
                .border(1.dp, Color.White.copy(alpha = if (enabled) 0.28f else 0.12f), ChipShape)
                // One node for TalkBack: name and address in one description, the lock as its state.
                .clearAndSetSemantics {
                    contentDescription = description
                    role = Role.Button
                    if (enabled) {
                        onClick(openLabel) {
                            onClick()
                            true
                        }
                    } else {
                        disabled()
                        stateDescription = locked
                    }
                }
                .clickable(enabled = enabled, onClick = onClick)
                .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompositionLocalProvider(LocalContentColor provides content) {
                Icon(Icons.Filled.Dns, contentDescription = null, modifier = Modifier.size(16.dp))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(
                        server.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showAddress) {
                        Text(
                            address,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (enabled) StreamColors.OnScrimMuted else content,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(if (enabled) Icons.Filled.ExpandMore else Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** All profiles in list order, the active one checked; ends with a way to the servers screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerSheet(servers: List<ServerSummary>, callbacks: CameraCallbacks) {
    ModalBottomSheet(
        onDismissRequest = callbacks.onCloseServerSheet,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Text(
            stringResource(R.string.server_sheet_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(servers, key = { it.id }) { server ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .selectable(selected = server.active, role = Role.RadioButton) { callbacks.onSelectServer(server.id) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(selected = server.active, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(server.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                addressText(server.address),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            ModeHint(server, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(onClick = callbacks.onManageServers)
                .padding(horizontal = 24.dp, vertical = 8.dp)
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Filled.Tune, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(stringResource(R.string.server_sheet_manage), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
