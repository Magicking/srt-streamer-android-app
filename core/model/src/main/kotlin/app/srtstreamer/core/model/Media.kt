package app.srtstreamer.core.model

import java.nio.ByteBuffer

enum class TrackType { VIDEO, AUDIO }

/**
 * One encoder output buffer.
 *
 * Timestamps are microseconds on the session clock (see [Clock]); they are already normalized, so
 * consumers must not re-base them. [data] is positioned at the first byte and limited at the end;
 * consumers that keep the frame past the call must copy it.
 *
 * Video is H.264 or H.265 in Annex B (start-code prefixed NAL units), as chosen by
 * [VideoSettings.codec]. Audio is raw AAC-LC access units with no ADTS header. Codec config
 * ([isConfig]) is SPS+PPS (H.264) or VPS+SPS+PPS (H.265) in Annex B for video, and the
 * AudioSpecificConfig for audio.
 */
class EncodedFrame(
    val track: TrackType,
    val data: ByteBuffer,
    val ptsUs: Long,
    val dtsUs: Long = ptsUs,
    val isKeyFrame: Boolean = false,
    val isConfig: Boolean = false,
)

/** Receives encoder output. Called on encoder threads; implementations must not block for long. */
fun interface FrameSink {
    fun onFrame(frame: EncodedFrame)
}

/** Monotonic time source shared by audio and video. Injected so tests can drive time. */
fun interface Clock {
    /** Nanoseconds on a monotonic timeline with an arbitrary origin (System.nanoTime semantics). */
    fun nanoTime(): Long

    companion object {
        val SYSTEM = Clock { System.nanoTime() }
    }
}
