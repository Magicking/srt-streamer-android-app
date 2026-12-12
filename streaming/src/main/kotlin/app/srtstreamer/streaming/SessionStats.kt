package app.srtstreamer.streaming

import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.transport.abr.BitrateController

/** Cumulative encoder counters for one session, read once per statistics tick. */
internal data class MediaCounters(
    val videoFrames: Long = 0,
    val videoBytes: Long = 0,
    val audioBytes: Long = 0,
    /** Video frames lost before the muxer (camera and encoder). */
    val droppedFrames: Long = 0,
)

/** Everything that is not a counter delta, passed through to [StreamStats] as is. */
internal data class StatsInputs(
    val targetBitrateBps: Int = 0,
    val lossPercent: Float = 0f,
    val audioLevel: AudioLevel = AudioLevel(),
    val avDriftMs: Float = 0f,
    val durationMs: Long = 0,
    val isRecording: Boolean = false,
)

/**
 * Turns counter snapshots into rates. Not thread-safe: one caller, the statistics ticker.
 *
 * Bitrates and FPS are deltas over the time since the previous sample. Retransmits are summed
 * over every connection of the session: SRT restarts its totals on each connect, which shows up
 * here as a total that went backwards.
 */
internal class StatsAggregator(startNs: Long) {
    private var lastNs = startNs
    private var last = MediaCounters()
    private var retransmitBase = 0L
    private var lastRetransmitTotal = 0L

    /**
     * A new SRT connection starts its counters at zero. Carrying the old total over here is
     * needed because a sample of the new connection may already exceed the last old one.
     */
    @Synchronized
    fun onNewConnection() {
        retransmitBase += lastRetransmitTotal
        lastRetransmitTotal = 0
    }
    private var lastRttMs = 0.0

    @Synchronized
    fun sample(
        nowNs: Long,
        counters: MediaCounters,
        queueDroppedFrames: Long,
        srt: SrtStats?,
        inputs: StatsInputs,
    ): StreamStats {
        val elapsedNs = nowNs - lastNs
        var videoBps = 0
        var audioBps = 0
        var fps = 0f
        if (elapsedNs > 0) {
            videoBps = rate(counters.videoBytes - last.videoBytes, elapsedNs, 8.0).toInt()
            audioBps = rate(counters.audioBytes - last.audioBytes, elapsedNs, 8.0).toInt()
            fps = rate(counters.videoFrames - last.videoFrames, elapsedNs, 1.0).toFloat()
            lastNs = nowNs
            last = counters
        }
        if (srt != null) {
            if (srt.packetsRetransmitted < lastRetransmitTotal) retransmitBase += lastRetransmitTotal
            lastRetransmitTotal = srt.packetsRetransmitted
            lastRttMs = srt.rttMs
        }
        return StreamStats(
            videoBitrateBps = videoBps,
            videoTargetBitrateBps = inputs.targetBitrateBps,
            audioBitrateBps = audioBps,
            fps = fps,
            rttMs = if (srt != null) lastRttMs else 0.0,
            packetLossPercent = if (srt != null) inputs.lossPercent else 0f,
            retransmittedPackets = retransmitBase + lastRetransmitTotal,
            droppedFrames = counters.droppedFrames + queueDroppedFrames,
            audioLevel = inputs.audioLevel,
            avDriftMs = inputs.avDriftMs,
            durationMs = inputs.durationMs,
            isRecording = inputs.isRecording,
        )
    }

    private fun rate(delta: Long, elapsedNs: Long, unitsPerCount: Double): Double =
        if (delta <= 0) 0.0 else delta * unitsPerCount * 1e9 / elapsedNs
}

/** The part of [BitrateController] the session uses; an interface so tests can watch the calls. */
internal interface RateControl {
    val lastLossPercent: Float

    fun update(stats: SrtStats, nowNs: Long): Int

    fun onReconnect(nowNs: Long)
}

internal class BitrateControllerRateControl(private val controller: BitrateController) : RateControl {
    override val lastLossPercent: Float get() = controller.lastLossPercent

    override fun update(stats: SrtStats, nowNs: Long): Int = controller.update(stats, nowNs)

    override fun onReconnect(nowNs: Long) = controller.onReconnect(nowNs)
}

/**
 * Decides which bitrate changes are worth a [app.srtstreamer.core.model.StreamEvent.BitrateAdapted].
 *
 * The controller raises in 5 % steps every couple of seconds, which would be a stream of toasts.
 * An event goes out when the direction changes (the first cut after raises, the first raise after
 * cuts), when the bitrate is back at the user's target, and otherwise at most once per
 * [minIntervalNs].
 */
internal class BitrateEventThrottle(
    private val targetBitrateBps: Int,
    private val minIntervalNs: Long = DEFAULT_MIN_INTERVAL_NS,
) {
    private var hasLast = false
    private var lastLowered = false
    private var lastNs = 0L

    fun shouldEmit(newBitrateBps: Int, lowered: Boolean, nowNs: Long): Boolean {
        val emit = !hasLast || lowered != lastLowered ||
            (!lowered && newBitrateBps >= targetBitrateBps) ||
            nowNs - lastNs >= minIntervalNs
        if (emit) {
            hasLast = true
            lastLowered = lowered
            lastNs = nowNs
        }
        return emit
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_NS = 10_000_000_000L
    }
}
