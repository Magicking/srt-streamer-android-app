package app.srtstreamer.ui

import java.util.Locale
import kotlin.math.roundToInt

/** `MM:SS` under an hour, `H:MM:SS` from there on. Negative input counts as zero. */
fun formatDuration(durationMs: Long): String {
    val totalSeconds = durationMs.coerceAtLeast(0) / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

/** Whole seconds left, rounded up so the countdown reaches 0 only when the time is over. */
fun countdownSeconds(remainingMs: Long): Int =
    if (remainingMs <= 0) 0 else ((remainingMs + 999) / 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

/**
 * Time a live stream has been running. [sinceElapsedMs] is on the caller's [nowElapsedMs] clock;
 * if it lies in the future the clocks disagree, and the engine's own [statsDurationMs] is used.
 */
fun liveDurationMs(nowElapsedMs: Long, sinceElapsedMs: Long, statsDurationMs: Long): Long {
    val local = nowElapsedMs - sinceElapsedMs
    return if (local >= 0) local else statsDurationMs.coerceAtLeast(0)
}

fun bpsToKbps(bps: Long): Int = (bps / 1000.0).roundToInt()

fun bpsToKbps(bps: Int): Int = bpsToKbps(bps.toLong())

/** One decimal, dot separator: `1.0`, `2.5`. */
fun formatOneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)

fun formatOneDecimal(value: Float): String = formatOneDecimal(value.toDouble())
