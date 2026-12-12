package app.srtstreamer.media.camera

import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.VideoSettings

/** Clock the sensor timestamps are on (`SENSOR_INFO_TIMESTAMP_SOURCE`). */
enum class SensorTimestampSource {
    /** `SystemClock.elapsedRealtimeNanos()` (boot time, counts suspend). */
    REALTIME,

    /** Unspecified monotonic clock; in practice `System.nanoTime()`. */
    UNKNOWN,
}

enum class ModeUnsupportedReason {
    /** The camera has no output of this size for a MediaCodec/SurfaceTexture target. */
    SIZE_UNAVAILABLE,

    /** No auto-exposure FPS range tops out at the requested rate. */
    FPS_RANGE_UNAVAILABLE,

    /** A range exists, but this output size cannot be produced that fast. */
    FRAME_DURATION_TOO_LONG,

    /**
     * Only reachable through a constrained high-speed session, which this app does not use (it
     * restricts the session to fixed-size preview and video targets and to burst requests).
     */
    HIGH_SPEED_ONLY,
}

/** Whether one resolution and frame rate can be captured, and with which AE FPS range. */
data class ModeSupport(
    val resolution: Resolution,
    val fps: Int,
    /** The range the controller will request. Null when unsupported. */
    val fpsRange: FpsRange?,
    val reason: ModeUnsupportedReason? = null,
) {
    val supported: Boolean get() = fpsRange != null

    /** False when the range is `[lower, fps]`: the camera may slow down in low light. */
    val fixedFrameRate: Boolean get() = fpsRange?.isFixed == true
}

/** Raw stream data of one lens, reduced to plain types. */
data class LensStreamData(
    /** Output sizes usable for a MediaCodec (and SurfaceTexture) target. */
    val sizes: List<PixelSize>,
    /** `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES`, in frames per second. */
    val aeFpsRanges: List<FpsRange>,
    /** Minimum frame duration per size, nanoseconds. Missing or 0 means unknown. */
    val minFrameDurationNs: Map<PixelSize, Long> = emptyMap(),
    /** Constrained high-speed sizes and their ranges. */
    val highSpeed: Map<PixelSize, List<FpsRange>> = emptyMap(),
)

object CapabilityFilter {
    /** Slack for min frame durations that are rounded (33333333 against 33366666 and the like). */
    private const val FRAME_DURATION_TOLERANCE_PERCENT = 2L

    /**
     * Some legacy HALs report ranges multiplied by 1000. Returns the ranges in frames per second
     * and the factor that was removed (1 or 1000); requests must multiply by it again.
     */
    fun normalizeFpsRanges(raw: List<FpsRange>): Pair<List<FpsRange>, Int> {
        val scaled = raw.isNotEmpty() && raw.all { it.max >= 1000 }
        return if (scaled) raw.map { FpsRange(it.min / 1000, it.max / 1000) } to 1000 else raw to 1
    }

    /**
     * The AE range for a target rate: the fixed `[fps, fps]` range when the lens has it, otherwise
     * the range that tops out at [fps] with the highest lower bound. Ranges that go above [fps]
     * are never used, since the stream would then run faster than configured.
     */
    fun selectFpsRange(ranges: List<FpsRange>, fps: Int): FpsRange? =
        ranges.filter { it.max == fps && it.min in 1..fps }.maxByOrNull { it.min }

    fun evaluate(data: LensStreamData, resolution: Resolution, fps: Int): ModeSupport {
        val size = PixelSize(resolution.width, resolution.height)
        fun unsupported(reason: ModeUnsupportedReason) = ModeSupport(resolution, fps, null, reason)

        val highSpeedHasIt = data.highSpeed[size].orEmpty().any { it.max == fps }
        if (size !in data.sizes) {
            return unsupported(if (highSpeedHasIt) ModeUnsupportedReason.HIGH_SPEED_ONLY else ModeUnsupportedReason.SIZE_UNAVAILABLE)
        }
        val range = selectFpsRange(data.aeFpsRanges, fps)
            ?: return unsupported(if (highSpeedHasIt) ModeUnsupportedReason.HIGH_SPEED_ONLY else ModeUnsupportedReason.FPS_RANGE_UNAVAILABLE)
        val minDurationNs = data.minFrameDurationNs[size] ?: 0L
        if (minDurationNs > 0L) {
            val frameNs = 1_000_000_000L / fps
            if (minDurationNs > frameNs + frameNs * FRAME_DURATION_TOLERANCE_PERCENT / 100) {
                return unsupported(if (highSpeedHasIt) ModeUnsupportedReason.HIGH_SPEED_ONLY else ModeUnsupportedReason.FRAME_DURATION_TOO_LONG)
            }
        }
        return ModeSupport(resolution, fps, range)
    }

    /** Every [Resolution] crossed with every rate in [fpsOptions]. */
    fun evaluateAll(data: LensStreamData, fpsOptions: List<Int> = VideoSettings.FPS_OPTIONS): List<ModeSupport> =
        Resolution.entries.flatMap { resolution -> fpsOptions.map { fps -> evaluate(data, resolution, fps) } }
}

/** Static description of one lens. Read once from `CameraCharacteristics`; safe to share. */
data class LensCapabilities(
    val cameraId: String,
    val facing: LensFacing,
    /** `SENSOR_ORIENTATION`: clockwise rotation that makes the sensor image upright in the device's natural orientation. */
    val sensorOrientation: Int,
    val timestampSource: SensorTimestampSource,
    /** One entry per [Resolution] and rate of [VideoSettings.FPS_OPTIONS]. */
    val modes: List<ModeSupport>,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val hasFlash: Boolean,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val activeArraySize: PixelSize,
    /** All AE ranges in frames per second, for diagnostics and best-effort fallback. */
    val aeFpsRanges: List<FpsRange> = emptyList(),
    /** Factor between frames per second and the units the HAL expects in requests (1 or 1000). */
    val fpsRangeUnitScale: Int = 1,
    /** `CONTROL_AF_AVAILABLE_MODES` values. */
    val afModes: List<Int> = emptyList(),
) {
    val supportsTapToFocus: Boolean get() = maxAfRegions > 0

    fun support(resolution: Resolution, fps: Int): ModeSupport =
        modes.firstOrNull { it.resolution == resolution && it.fps == fps }
            ?: ModeSupport(resolution, fps, null, ModeUnsupportedReason.FPS_RANGE_UNAVAILABLE)

    fun isSupported(resolution: Resolution, fps: Int): Boolean = support(resolution, fps).supported

    /** The error to fail with before opening anything, or null when the mode can be captured. */
    fun errorFor(resolution: Resolution, fps: Int): StreamError? =
        if (isSupported(resolution, fps)) null else StreamError.UnsupportedResolution(resolution, fps)

    /** Largest 16:9 preview size worth requesting for a stream of [resolution]: capped at 1080p, which every stream combination guarantees next to a recording target. */
    fun recommendedPreviewSize(resolution: Resolution): PixelSize =
        if (resolution.height > 1080) PixelSize(1920, 1080) else PixelSize(resolution.width, resolution.height)
}

/** Maps Camera2 failure codes to the app's errors. Plain ints so it runs in JVM tests. */
object CameraErrorMapper {
    // CameraAccessException reasons.
    const val ACCESS_CAMERA_DISABLED = 1
    const val ACCESS_CAMERA_DISCONNECTED = 2
    const val ACCESS_CAMERA_ERROR = 3
    const val ACCESS_CAMERA_IN_USE = 4
    const val ACCESS_MAX_CAMERAS_IN_USE = 5

    // CameraDevice.StateCallback error codes.
    const val DEVICE_ERROR_CAMERA_IN_USE = 1
    const val DEVICE_ERROR_MAX_CAMERAS_IN_USE = 2
    const val DEVICE_ERROR_CAMERA_DISABLED = 3
    const val DEVICE_ERROR_CAMERA_DEVICE = 4
    const val DEVICE_ERROR_CAMERA_SERVICE = 5

    /**
     * `CAMERA_DISABLED` is what a background app without camera access gets as well as what a
     * device policy produces; both clear without a settings change, so it maps to the recoverable
     * [StreamError.CameraInUse] like an eviction does.
     */
    fun fromAccessExceptionReason(reason: Int): StreamError = when (reason) {
        ACCESS_CAMERA_IN_USE, ACCESS_MAX_CAMERAS_IN_USE, ACCESS_CAMERA_DISABLED, ACCESS_CAMERA_DISCONNECTED -> StreamError.CameraInUse
        else -> StreamError.CameraUnavailable
    }

    fun fromDeviceError(code: Int): StreamError = when (code) {
        DEVICE_ERROR_CAMERA_IN_USE, DEVICE_ERROR_MAX_CAMERAS_IN_USE, DEVICE_ERROR_CAMERA_DISABLED -> StreamError.CameraInUse
        else -> StreamError.CameraUnavailable
    }
}
