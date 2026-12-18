package app.srtstreamer.media.encoder

import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.VideoSettings

/** What the encoder is configured with. [width] and [height] are the encoded picture, upright. */
data class VideoEncoderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
    val keyframeIntervalSec: Int,
    val codec: VideoCodec = VideoCodec.H264,
) {
    init {
        require(width > 0 && height > 0) { "size must be positive" }
        require(fps > 0) { "fps must be positive" }
        require(bitrateBps > 0) { "bitrate must be positive" }
        require(keyframeIntervalSec >= 0) { "keyframe interval must not be negative" }
    }

    companion object {
        /**
         * Settings plus the size to encode at. The default is the resolution as is (landscape);
         * pass swapped values for a portrait stream.
         */
        fun from(
            settings: VideoSettings,
            width: Int = settings.resolution.width,
            height: Int = settings.resolution.height,
        ) = VideoEncoderConfig(width, height, settings.fps, settings.bitrateBps, settings.keyframeIntervalSec, settings.codec)
    }
}

/** A failure of the video encoder. Maps to [StreamError.EncoderFailure]. */
open class VideoEncoderException(val detail: String, cause: Throwable? = null) : Exception(detail, cause) {
    open fun toStreamError(resolution: Resolution): StreamError = StreamError.EncoderFailure(detail)
}

/** No AVC encoder on this device takes the size and rate. Maps to [StreamError.UnsupportedResolution]. */
class VideoEncoderUnsupportedException(
    val width: Int,
    val height: Int,
    val fps: Int,
    detail: String,
    cause: Throwable? = null,
) : VideoEncoderException(detail, cause) {
    override fun toStreamError(resolution: Resolution): StreamError = StreamError.UnsupportedResolution(resolution, fps)
}

/** Totals since the encoder started. */
data class VideoEncoderStats(
    /** Media frames handed to the sink (codec config not counted). */
    val framesOut: Long = 0,
    /** Bytes of those frames. */
    val bytesOut: Long = 0,
    val keyFramesOut: Long = 0,
    /**
     * Frames missing from the output, estimated from gaps in the encoder's timestamps: a gap of n
     * frame intervals counts n - 1. Covers drops by the camera and by the encoder alike. With a
     * variable camera FPS range, low-light slowdowns are counted too.
     */
    val droppedFrames: Long = 0,
    /** Output buffers discarded because they were neither Annex B nor length-prefixed NAL units. */
    val malformedFrames: Long = 0,
)

/** What [VideoEncoder.configure] settled on. */
data class VideoEncoderInfo(
    val codecName: String,
    val hardwareAccelerated: Boolean,
    /** `MediaCodecInfo.CodecProfileLevel` AVC profile, or 0 when the codec chose its default. */
    val profile: Int,
    val constantBitrate: Boolean,
    /** Start bitrate after clamping to the codec's range. */
    val bitrateBps: Int,
)
