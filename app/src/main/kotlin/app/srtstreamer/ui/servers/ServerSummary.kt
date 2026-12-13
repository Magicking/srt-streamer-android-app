package app.srtstreamer.ui.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.srtstreamer.R
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.settings.ProfilesState
import app.srtstreamer.ui.srtModeLabel

/** Where a profile streams to, as shown in lists. */
sealed interface ServerAddress {
    /** Caller and rendezvous: the receiver's host and port. */
    data class Remote(val host: String, val port: Int) : ServerAddress

    /** Caller or rendezvous without a host yet. */
    data class NoHost(val port: Int) : ServerAddress

    /** Listener: this phone waits on [port]. */
    data class Listening(val port: Int) : ServerAddress
}

/** One profile as the server pickers show it. */
data class ServerSummary(
    val id: String,
    val name: String,
    val address: ServerAddress,
    val mode: SrtMode,
    /** A passphrase is set. */
    val encrypted: Boolean,
    val active: Boolean,
)

fun ProfilesState.summaries(): List<ServerSummary> {
    val activeId = active.id
    return profiles.map { p ->
        val srt = p.settings.srt
        ServerSummary(
            id = p.id,
            name = p.name,
            address = when {
                srt.mode == SrtMode.LISTENER -> ServerAddress.Listening(srt.port)
                srt.host.isBlank() -> ServerAddress.NoHost(srt.port)
                else -> ServerAddress.Remote(srt.host.trim(), srt.port)
            },
            mode = srt.mode,
            encrypted = srt.passphrase.isNotEmpty(),
            active = p.id == activeId,
        )
    }
}

/** `host:port`, with an IPv6 literal in brackets. */
fun hostPort(host: String, port: Int): String = if (':' in host) "[$host]:$port" else "$host:$port"

@Composable
fun addressText(address: ServerAddress): String = when (address) {
    is ServerAddress.Remote -> hostPort(address.host, address.port)
    is ServerAddress.NoHost -> stringResource(R.string.server_no_host, address.port)
    is ServerAddress.Listening -> stringResource(R.string.server_listening, address.port)
}

/** "Caller", with a lock and "encrypted" when a passphrase is set. */
@Composable
fun ModeHint(summary: ServerSummary, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (summary.encrypted) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
        }
        Text(
            text = if (summary.encrypted) {
                stringResource(R.string.server_mode_encrypted, stringResource(srtModeLabel(summary.mode)))
            } else {
                stringResource(srtModeLabel(summary.mode))
            },
            style = MaterialTheme.typography.bodySmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
