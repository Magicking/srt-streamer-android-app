package app.srtstreamer.ui.camera

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.srtstreamer.R
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.ui.bpsToKbps
import app.srtstreamer.ui.countdownSeconds
import app.srtstreamer.ui.formatDuration
import app.srtstreamer.ui.formatOneDecimal
import app.srtstreamer.ui.liveDurationMs
import app.srtstreamer.ui.theme.StreamColors
import app.srtstreamer.ui.videoCodecLabel
import kotlin.math.roundToInt

private val PillShape = RoundedCornerShape(50)

// Status chip

/** One look per state, so the state is readable at a glance and from colour alone. */
@Composable
fun StatusChip(status: StatusUi, nowMs: () -> Long, statsDurationMs: () -> Long, modifier: Modifier = Modifier) {
    when (status) {
        StatusUi.Idle -> ChipFrame(StreamColors.Scrim, StreamColors.OnScrim, modifier) {
            Dot(StreamColors.OnScrimMuted)
            ChipText(stringResource(R.string.status_idle))
        }
        StatusUi.Connecting -> ChipFrame(StreamColors.Scrim, StreamColors.Warning, modifier, border = StreamColors.Warning) {
            CircularProgressIndicator(Modifier.size(14.dp), color = StreamColors.Warning, strokeWidth = 2.dp)
            ChipText(stringResource(R.string.status_connecting))
        }
        is StatusUi.Live -> ChipFrame(StreamColors.Live, Color.White, modifier) {
            Dot(Color.White)
            val duration = liveDurationMs(nowMs(), status.sinceElapsedMs, statsDurationMs())
            ChipText(stringResource(R.string.status_live, formatDuration(duration)), bold = true)
        }
        is StatusUi.Reconnecting -> ChipFrame(StreamColors.Warning, Color.Black, modifier) {
            Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
            val seconds = countdownSeconds(status.retryAtElapsedMs - nowMs())
            ChipText(stringResource(R.string.status_reconnecting, status.attempt, seconds), bold = true)
        }
        is StatusUi.Error -> ChipFrame(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, modifier) {
            Icon(Icons.Filled.ErrorOutline, contentDescription = null, modifier = Modifier.size(16.dp))
            ChipText(stringResource(R.string.status_error), bold = true)
        }
    }
}

@Composable
private fun ChipFrame(
    background: Color,
    content: Color,
    modifier: Modifier,
    border: Color? = null,
    body: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .clip(PillShape)
            .background(background)
            .then(if (border != null) Modifier.border(1.dp, border, PillShape) else Modifier)
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .semantics(mergeDescendants = true) { },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides content,
            content = body,
        )
    }
}

@Composable
private fun Dot(color: Color) {
    Box(Modifier.size(9.dp).clip(CircleShape).background(color))
}

@Composable
private fun ChipText(text: String, bold: Boolean = false) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
        maxLines = 1,
    )
}

// VU meter

/**
 * RMS bar with a held peak marker on a dBFS scale. Muted is shown by an empty, greyed bar, a
 * crossed-out microphone and the word instead of the reading.
 */
@Composable
fun VuMeter(level: AudioLevel, muted: Boolean, modifier: Modifier = Modifier) {
    val peakHold = remember { PeakHold() }
    val heldPeakDb = peakHold.update(if (muted) AudioLevel.SILENCE_DB else level.peakDb, SystemClock.elapsedRealtime())
    val description =
        if (muted) stringResource(R.string.meter_description_muted)
        else stringResource(R.string.meter_description, level.rmsDb.roundToInt(), level.peakDb.roundToInt())

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(StreamColors.Scrim)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clearAndSetSemantics { contentDescription = description },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (muted) Icons.Filled.MicOff else Icons.Filled.Mic,
            contentDescription = null,
            tint = if (muted) StreamColors.Live else StreamColors.OnScrim,
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f)) {
            MeterBar(rmsDb = level.rmsDb, peakDb = heldPeakDb, muted = muted, modifier = Modifier.fillMaxWidth().height(10.dp))
            MeterScale(Modifier.fillMaxWidth().height(12.dp))
        }
        Text(
            text = if (muted) stringResource(R.string.meter_muted) else stringResource(R.string.meter_db, level.rmsDb.roundToInt().coerceAtLeast(METER_FLOOR_DB.toInt())),
            color = if (muted) StreamColors.Live else StreamColors.OnScrim,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (muted) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(58.dp),
        )
    }
}

@Composable
private fun MeterBar(rmsDb: Float, peakDb: Float, muted: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val corner = CornerRadius(size.height / 2)
        drawRoundRect(Color.White.copy(alpha = if (muted) 0.10f else 0.18f), cornerRadius = corner)
        if (muted) return@Canvas

        val warnAt = dbToMeterFraction(METER_WARN_DB) * size.width
        val clipAt = dbToMeterFraction(METER_CLIP_DB) * size.width
        val fill = dbToMeterFraction(rmsDb) * size.width
        fun segment(from: Float, to: Float, color: Color) {
            val end = minOf(fill, to)
            if (end > from) drawRect(color, topLeft = Offset(from, 0f), size = Size(end - from, size.height))
        }
        segment(0f, warnAt, StreamColors.MeterOk)
        segment(warnAt, clipAt, StreamColors.MeterWarn)
        segment(clipAt, size.width, StreamColors.MeterClip)

        val peak = dbToMeterFraction(peakDb)
        if (peak > 0f) {
            val x = (peak * size.width).coerceAtMost(size.width - 1.5.dp.toPx())
            val color = when {
                peakDb >= METER_CLIP_DB -> StreamColors.MeterClip
                peakDb >= METER_WARN_DB -> StreamColors.MeterWarn
                else -> Color.White
            }
            drawRect(color, topLeft = Offset(x, 0f), size = Size(3.dp.toPx(), size.height))
        }
    }
}

@Composable
private fun MeterScale(modifier: Modifier) {
    BoxWithConstraints(modifier) {
        for (tick in METER_TICKS_DB) {
            val labelWidth = 24.dp
            Text(
                text = stringResource(R.string.meter_tick, tick.toInt()),
                color = StreamColors.OnScrimMuted,
                fontSize = 8.sp,
                lineHeight = 10.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.width(labelWidth).offset(x = maxWidth * dbToMeterFraction(tick) - labelWidth / 2),
            )
        }
    }
}

// Stats overlay

/** Plain text on a translucent panel. It has no pointer input, so taps and pinches fall through to the viewfinder. */
@Composable
fun StatsOverlay(stats: StreamStats, recording: Boolean, modifier: Modifier = Modifier, codec: VideoCodec? = null) {
    Column(
        modifier = modifier
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(StreamColors.Scrim)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (codec != null) StatRow(R.string.stats_codec, stringResource(videoCodecLabel(codec)))
        StatRow(R.string.stats_video_bitrate, stringResource(R.string.stats_value_video_bitrate, bpsToKbps(stats.videoBitrateBps), bpsToKbps(stats.videoTargetBitrateBps)))
        StatRow(R.string.stats_audio_bitrate, stringResource(R.string.stats_value_kbps, bpsToKbps(stats.audioBitrateBps)))
        StatRow(R.string.stats_fps, formatOneDecimal(stats.fps))
        StatRow(R.string.stats_rtt, stringResource(R.string.stats_value_ms, formatOneDecimal(stats.rttMs)))
        StatRow(R.string.stats_packet_loss, stringResource(R.string.stats_value_percent, formatOneDecimal(stats.packetLossPercent)))
        StatRow(R.string.stats_retransmitted, stats.retransmittedPackets.toString())
        StatRow(R.string.stats_dropped_frames, stats.droppedFrames.toString())
        StatRow(R.string.stats_audio_level, stringResource(R.string.stats_value_audio_level, stats.audioLevel.rmsDb.roundToInt(), stats.audioLevel.peakDb.roundToInt()))
        StatRow(R.string.stats_av_drift, stringResource(R.string.stats_value_ms, formatOneDecimal(stats.avDriftMs)))
        StatRow(R.string.stats_duration, formatDuration(stats.durationMs))
        StatRow(
            R.string.stats_recording,
            stringResource(if (recording || stats.isRecording) R.string.stats_recording_on else R.string.stats_recording_off),
            valueColor = if (recording || stats.isRecording) StreamColors.Live else StreamColors.OnScrim,
        )
    }
}

@Composable
private fun StatRow(label: Int, value: String, valueColor: Color = StreamColors.OnScrim) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = stringResource(label),
            color = StreamColors.OnScrimMuted,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        Text(
            text = value,
            color = valueColor,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
    }
}

// Buttons

val ControlButtonSize: Dp = 52.dp

/** A round button that stays legible over any picture. */
@Composable
fun OverlayIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = StreamColors.Scrim,
    contentColor: Color = StreamColors.OnScrim,
    enabled: Boolean = true,
) {
    FilledIconButton(
        onClick = onClick,
        enabled = enabled,
        // The hairline keeps the round shape visible where the button sits over the black
        // letterbox band, where the dark translucent fill alone disappears.
        modifier = modifier.size(ControlButtonSize).border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = StreamColors.Scrim,
            disabledContentColor = StreamColors.OnScrimMuted.copy(alpha = 0.4f),
        ),
    ) {
        Icon(icon, contentDescription = contentDescription)
    }
}

/** The shutter-style main button: a red disc to go live, a red square to stop. */
@Composable
fun StartStopButton(streamActive: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(if (streamActive) R.string.action_stop_stream else R.string.action_start_stream)
    Box(
        modifier = modifier
            .size(76.dp)
            .clip(CircleShape)
            .background(StreamColors.Scrim)
            .border(4.dp, if (enabled) Color.White else Color.White.copy(alpha = 0.4f), CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        val color = if (enabled) StreamColors.Live else StreamColors.Live.copy(alpha = 0.4f)
        if (streamActive) {
            Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(color))
        } else {
            Box(Modifier.size(56.dp).clip(CircleShape).background(color))
        }
    }
}

@Composable
fun MuteButton(muted: Boolean, onClick: () -> Unit) {
    OverlayIconButton(
        icon = if (muted) Icons.Filled.MicOff else Icons.Filled.Mic,
        contentDescription = stringResource(if (muted) R.string.action_unmute else R.string.action_mute),
        onClick = onClick,
        containerColor = if (muted) StreamColors.Live else StreamColors.Scrim,
    )
}

@Composable
fun TorchButton(on: Boolean, onClick: () -> Unit) {
    OverlayIconButton(
        icon = if (on) Icons.Filled.FlashlightOn else Icons.Filled.FlashlightOff,
        contentDescription = stringResource(if (on) R.string.action_torch_off else R.string.action_torch_on),
        onClick = onClick,
        containerColor = if (on) Color.White else StreamColors.Scrim,
        contentColor = if (on) Color.Black else StreamColors.OnScrim,
    )
}

@Composable
fun SwitchCameraButton(onClick: () -> Unit) {
    OverlayIconButton(Icons.Filled.Cameraswitch, stringResource(R.string.action_switch_camera), onClick)
}

@Composable
fun RecordButton(recording: Boolean, onClick: () -> Unit) {
    OverlayIconButton(
        icon = Icons.Filled.FiberManualRecord,
        contentDescription = stringResource(if (recording) R.string.action_stop_recording else R.string.action_start_recording),
        onClick = onClick,
        containerColor = if (recording) Color.White else StreamColors.Scrim,
        contentColor = StreamColors.Live,
    )
}

@Composable
fun ControlPlaceholder() {
    Spacer(Modifier.size(ControlButtonSize))
}

@Composable
fun ZoomPill(zoomRatio: Float, onReset: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.zoom_value, formatOneDecimal(zoomRatio))
    val description = stringResource(R.string.zoom_description, formatOneDecimal(zoomRatio))
    val resetLabel = stringResource(R.string.action_reset_zoom)
    Box(
        modifier = modifier
            .clip(PillShape)
            .background(StreamColors.Scrim)
            .clickable(role = Role.Button, onClickLabel = resetLabel, onClick = onReset)
            .padding(horizontal = 16.dp)
            .height(48.dp)
            .widthIn(min = 40.dp)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = StreamColors.OnScrim, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    }
}
