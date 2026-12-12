package app.srtstreamer.media.camera

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.os.Build
import android.os.SystemClock
import android.util.Size
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.Resolution

/** Reads [LensCapabilities] from Camera2. Binder calls: keep off the main thread. */
object CameraCapabilitiesReader {

    /**
     * Capabilities of the default lens of each facing the device has. Does not open a camera and
     * does not need the camera permission.
     *
     * @throws android.hardware.camera2.CameraAccessException when the camera service is unreachable.
     */
    fun readAll(manager: CameraManager): Map<LensFacing, LensCapabilities> =
        LensFacing.entries.mapNotNull { facing -> read(manager, facing)?.let { facing to it } }.toMap()

    /** The first backward-compatible camera with this facing, which is the device's main lens. */
    fun read(manager: CameraManager, facing: LensFacing): LensCapabilities? {
        val wanted = if (facing == LensFacing.FRONT) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
        for (id in manager.cameraIdList) {
            val chars = try {
                manager.getCameraCharacteristics(id)
            } catch (e: IllegalArgumentException) {
                continue // Removed between listing and reading.
            }
            if (chars.get(CameraCharacteristics.LENS_FACING) != wanted) continue
            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            if (capabilities != null &&
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities
            ) {
                continue
            }
            return fromCharacteristics(id, facing, chars)
        }
        return null
    }

    internal fun fromCharacteristics(id: String, facing: LensFacing, chars: CameraCharacteristics): LensCapabilities {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val codecSizes = map?.getOutputSizes(MediaCodec::class.java).toPixelSizes()
        val textureSizes = map?.getOutputSizes(SurfaceTexture::class.java).toPixelSizes()
        // Both target kinds are used (the encoder directly, or a SurfaceTexture in front of it
        // when the picture has to be rotated), so a size has to work for both.
        val sizes = when {
            codecSizes.isEmpty() -> textureSizes
            textureSizes.isEmpty() -> codecSizes
            else -> codecSizes.filter { it in textureSizes }
        }

        val durations = HashMap<PixelSize, Long>()
        val highSpeed = HashMap<PixelSize, List<FpsRange>>()
        if (map != null) {
            for (resolution in Resolution.entries) {
                val size = PixelSize(resolution.width, resolution.height)
                if (size !in sizes) continue
                val ns = try {
                    map.getOutputMinFrameDuration(MediaCodec::class.java, Size(size.width, size.height))
                } catch (e: IllegalArgumentException) {
                    0L
                }
                if (ns > 0L) durations[size] = ns
            }
            for (size in map.highSpeedVideoSizes.orEmpty()) {
                val ranges = try {
                    map.getHighSpeedVideoFpsRangesFor(size)
                } catch (e: IllegalArgumentException) {
                    null
                }
                highSpeed[PixelSize(size.width, size.height)] = ranges.orEmpty().map { FpsRange(it.lower, it.upper) }
            }
        }

        val rawRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            .orEmpty().map { FpsRange(it.lower, it.upper) }
        val (ranges, scale) = CapabilityFilter.normalizeFpsRanges(rawRanges)

        var minZoom = 1f
        var maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                minZoom = it.lower
                maxZoom = it.upper
            }
        }

        val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val timestampSource =
            if (chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            ) SensorTimestampSource.REALTIME else SensorTimestampSource.UNKNOWN

        return LensCapabilities(
            cameraId = id,
            facing = facing,
            sensorOrientation = ((chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) % 360 + 360) % 360,
            timestampSource = timestampSource,
            modes = CapabilityFilter.evaluateAll(LensStreamData(sizes, ranges, durations, highSpeed)),
            minZoomRatio = minZoom,
            maxZoomRatio = maxOf(minZoom, maxZoom),
            hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
            activeArraySize = PixelSize(active?.width() ?: 0, active?.height() ?: 0),
            aeFpsRanges = ranges,
            fpsRangeUnitScale = scale,
            afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty(),
        )
    }

    private fun Array<Size>?.toPixelSizes(): List<PixelSize> = this.orEmpty().map { PixelSize(it.width, it.height) }
}

object CameraTimestamps {
    /**
     * Nanoseconds to add to a sensor timestamp of a lens with this [source] to land on [clock]
     * (the session clock). Pass the result to the video encoder; sample it again after every
     * camera switch. For [SensorTimestampSource.REALTIME] the value is only stable while the
     * device does not suspend, which holds for a streaming session.
     */
    fun offsetToSessionClockNs(source: SensorTimestampSource, clock: Clock = Clock.SYSTEM): Long = when (source) {
        SensorTimestampSource.REALTIME ->
            ClockOffsetSampler.sample({ clock.nanoTime() }, { SystemClock.elapsedRealtimeNanos() })
        SensorTimestampSource.UNKNOWN ->
            if (clock === Clock.SYSTEM) 0L else ClockOffsetSampler.sample({ clock.nanoTime() }, { System.nanoTime() })
    }
}
