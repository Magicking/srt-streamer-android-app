package app.srtstreamer.recording

import app.srtstreamer.core.model.TrackType
import java.io.IOException

internal sealed interface RecordingOutcome {
    data class Saved(val displayName: String) : RecordingOutcome

    /** [keptDisplayName] is set when a playable partial file survived the failure. */
    data class Failed(val detail: String, val keptDisplayName: String? = null) : RecordingOutcome
}

/**
 * Everything between the queue and the muxer: track setup, start gating, timestamp rebasing and
 * failure handling. Single-threaded (the writer thread); no Android types, so it runs in JVM tests.
 *
 * The muxer starts once every expected track has its codec config and, when there is video, on
 * the first video keyframe after that. Frames before that point are discarded. The start frame's
 * timestamp becomes the one offset subtracted from both tracks.
 */
internal class RecordingPipeline(
    private val config: RecordingConfig,
    private val target: RecordingTarget,
    private val minFreeBytes: Long = DEFAULT_MIN_FREE_BYTES,
) {
    private var videoConfig: List<ByteArray>? = null
    private var audioConfig: ByteArray? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var baseUs = 0L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var nextSpaceCheckUs = 0L
    private var failure: String? = null
    private var finished = false

    var started = false
        private set
    var videoSamples = 0L
        private set
    var audioSamples = 0L
        private set

    /** Timestamps that had to be nudged forward to stay strictly increasing. */
    var adjustedTimestamps = 0L
        private set

    val failed: Boolean get() = failure != null

    /** Handles one frame. Never throws; returns false once the recording has failed. */
    fun process(frame: QueuedFrame): Boolean {
        if (failure != null || finished) return false
        try {
            handle(frame)
        } catch (t: Throwable) {
            failure = describe(t)
            return false
        }
        return true
    }

    private fun handle(frame: QueuedFrame) {
        when (frame.track) {
            TrackType.VIDEO -> if (config.hasVideo) handleVideo(frame)
            TrackType.AUDIO -> if (config.hasAudio) handleAudio(frame)
        }
    }

    private fun handleVideo(frame: QueuedFrame) {
        if (frame.isConfig) {
            // Track formats are fixed once the muxer has started.
            if (!started) AnnexB.trackCsd(frame.data, config.videoCodec)?.let { videoConfig = it }
            return
        }
        if (!started) {
            if (!frame.isKeyFrame) return
            // Fallback for a missing config frame: keyframes may carry SPS/PPS inline.
            if (videoConfig == null) videoConfig = AnnexB.trackCsd(frame.data, config.videoCodec)
            if (!configsReady()) return
        }
        val sample = AnnexB.toMuxerSample(frame.data, config.videoCodec) ?: return
        if (!started) startMuxer(frame.ptsUs)
        val ptsUs = guard(frame.ptsUs - baseUs, lastVideoPtsUs)
        target.writeSample(videoTrack, sample, ptsUs, frame.isKeyFrame)
        lastVideoPtsUs = ptsUs
        videoSamples++
        checkFreeSpace(ptsUs)
    }

    private fun handleAudio(frame: QueuedFrame) {
        if (frame.isConfig) {
            if (!started && frame.data.size >= 2) audioConfig = frame.data
            return
        }
        if (frame.data.isEmpty()) return
        if (!started) {
            // With video, the file begins on a video keyframe; audio before it is discarded.
            if (config.hasVideo || !configsReady()) return
            startMuxer(frame.ptsUs)
        }
        val rebased = frame.ptsUs - baseUs
        if (rebased < 0) return // captured before the first video frame of the file
        val ptsUs = guard(rebased, lastAudioPtsUs)
        target.writeSample(audioTrack, frame.data, ptsUs, true)
        lastAudioPtsUs = ptsUs
        audioSamples++
        checkFreeSpace(ptsUs)
    }

    private fun configsReady() =
        (!config.hasVideo || videoConfig != null) && (!config.hasAudio || audioConfig != null)

    private fun startMuxer(firstPtsUs: Long) {
        ensureFreeSpace()
        if (config.hasVideo) {
            videoTrack = target.addVideoTrack(config.videoCodec, videoConfig!!, config.width, config.height)
        }
        if (config.hasAudio) {
            audioTrack = target.addAudioTrack(audioConfig!!, config.sampleRate, config.channelCount)
        }
        target.start(config.normalizedRotation)
        baseUs = firstPtsUs
        started = true
    }

    /** MediaMuxer rejects a timestamp that does not advance on its track. */
    private fun guard(ptsUs: Long, lastPtsUs: Long): Long {
        if (ptsUs > lastPtsUs) return ptsUs
        adjustedTimestamps++
        return lastPtsUs + 1
    }

    private fun checkFreeSpace(ptsUs: Long) {
        if (ptsUs < nextSpaceCheckUs) return
        nextSpaceCheckUs = ptsUs + SPACE_CHECK_INTERVAL_US
        ensureFreeSpace()
    }

    private fun ensureFreeSpace() {
        // The MPEG-4 writer needs room for its index when it stops, and reports write errors
        // late or not at all, so stop while the file can still be finalized.
        val free = target.freeSpaceBytes() ?: return
        if (free < minFreeBytes) throw IOException("Storage is full")
    }

    /**
     * Finalizes the file. Call exactly once, after the last [process]. A recording is kept when
     * the muxer started and its primary track (video, or audio when there is no video) has samples.
     */
    fun finish(): RecordingOutcome {
        if (finished) return RecordingOutcome.Failed("Recording already finished")
        finished = true
        val primarySamples = if (config.hasVideo) videoSamples else audioSamples
        val usable = started && primarySamples > 0
        var kept = usable
        try {
            target.close(keep = usable)
        } catch (t: Throwable) {
            kept = false
            if (failure == null) failure = describe(t)
        }
        val detail = failure
        return when {
            detail != null -> RecordingOutcome.Failed(detail, if (kept) target.displayName else null)
            !usable -> RecordingOutcome.Failed(NOTHING_RECORDED)
            else -> RecordingOutcome.Saved(target.displayName)
        }
    }

    companion object {
        const val DEFAULT_MIN_FREE_BYTES = 48L * 1024 * 1024
        const val SPACE_CHECK_INTERVAL_US = 2_000_000L
        const val NOTHING_RECORDED = "Nothing was recorded"

        fun describe(t: Throwable): String = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }
}
