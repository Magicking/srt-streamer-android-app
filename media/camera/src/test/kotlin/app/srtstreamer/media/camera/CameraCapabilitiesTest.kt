package app.srtstreamer.media.camera

import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraDevice
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraCapabilitiesTest {
    private val hd = PixelSize(1280, 720)
    private val fhd = PixelSize(1920, 1080)
    private val uhd = PixelSize(3840, 2160)
    private val typicalRanges = listOf(FpsRange(15, 15), FpsRange(7, 30), FpsRange(15, 30), FpsRange(30, 30), FpsRange(30, 60), FpsRange(60, 60))

    @Test
    fun fixedRangeIsPreferred() {
        assertEquals(FpsRange(30, 30), CapabilityFilter.selectFpsRange(typicalRanges, 30))
        assertEquals(FpsRange(60, 60), CapabilityFilter.selectFpsRange(typicalRanges, 60))
    }

    @Test
    fun withoutAFixedRangeTheTightestRangeEndingAtTheRateIsUsed() {
        val ranges = listOf(FpsRange(7, 30), FpsRange(15, 30), FpsRange(30, 60))
        assertEquals(FpsRange(15, 30), CapabilityFilter.selectFpsRange(ranges, 30))
        assertEquals(FpsRange(30, 60), CapabilityFilter.selectFpsRange(ranges, 60))
    }

    @Test
    fun rangesThatOnlyContainTheRateAreNotUsed() {
        // 24 lies inside [15, 30], but the camera would be free to run at 30.
        assertNull(CapabilityFilter.selectFpsRange(typicalRanges, 24))
        assertNull(CapabilityFilter.selectFpsRange(emptyList(), 30))
    }

    @Test
    fun supportedModeCarriesItsRange() {
        val data = LensStreamData(listOf(hd, fhd), typicalRanges, mapOf(fhd to 16_666_666L))
        val mode = CapabilityFilter.evaluate(data, Resolution.FHD_1080, 60)
        assertTrue(mode.supported)
        assertTrue(mode.fixedFrameRate)
        assertEquals(FpsRange(60, 60), mode.fpsRange)
        assertNull(mode.reason)
    }

    @Test
    fun variableRangeIsSupportedButFlagged() {
        val data = LensStreamData(listOf(hd), listOf(FpsRange(15, 30)))
        val mode = CapabilityFilter.evaluate(data, Resolution.HD_720, 30)
        assertTrue(mode.supported)
        assertFalse(mode.fixedFrameRate)
    }

    @Test
    fun missingSizeIsUnsupported() {
        val data = LensStreamData(listOf(hd, fhd), typicalRanges)
        val mode = CapabilityFilter.evaluate(data, Resolution.UHD_4K, 30)
        assertFalse(mode.supported)
        assertEquals(ModeUnsupportedReason.SIZE_UNAVAILABLE, mode.reason)
    }

    @Test
    fun missingRateIsUnsupported() {
        val data = LensStreamData(listOf(hd), typicalRanges)
        assertEquals(ModeUnsupportedReason.FPS_RANGE_UNAVAILABLE, CapabilityFilter.evaluate(data, Resolution.HD_720, 24).reason)
    }

    @Test
    fun sizeTooSlowForTheRateIsUnsupported() {
        // 4K limited to 30 fps although the lens does 60 at lower sizes.
        val data = LensStreamData(listOf(hd, uhd), typicalRanges, mapOf(hd to 16_666_666L, uhd to 33_333_333L))
        assertTrue(CapabilityFilter.evaluate(data, Resolution.UHD_4K, 30).supported)
        assertEquals(ModeUnsupportedReason.FRAME_DURATION_TOO_LONG, CapabilityFilter.evaluate(data, Resolution.UHD_4K, 60).reason)
        assertTrue(CapabilityFilter.evaluate(data, Resolution.HD_720, 60).supported)
    }

    @Test
    fun roundedFrameDurationsAreTolerated() {
        val data = LensStreamData(listOf(hd), typicalRanges, mapOf(hd to 33_400_000L))
        assertTrue(CapabilityFilter.evaluate(data, Resolution.HD_720, 30).supported)
        val slow = LensStreamData(listOf(hd), typicalRanges, mapOf(hd to 40_000_000L))
        assertFalse(CapabilityFilter.evaluate(slow, Resolution.HD_720, 30).supported)
    }

    @Test
    fun unknownFrameDurationDoesNotBlockAMode() {
        val data = LensStreamData(listOf(hd), typicalRanges, mapOf(hd to 0L))
        assertTrue(CapabilityFilter.evaluate(data, Resolution.HD_720, 60).supported)
    }

    @Test
    fun highSpeedOnlyModesAreReportedAsSuch() {
        val ranges = listOf(FpsRange(15, 30), FpsRange(30, 30))
        val data = LensStreamData(listOf(hd, fhd), ranges, highSpeed = mapOf(hd to listOf(FpsRange(30, 120), FpsRange(60, 60))))
        assertEquals(ModeUnsupportedReason.HIGH_SPEED_ONLY, CapabilityFilter.evaluate(data, Resolution.HD_720, 60).reason)
        assertEquals(ModeUnsupportedReason.FPS_RANGE_UNAVAILABLE, CapabilityFilter.evaluate(data, Resolution.FHD_1080, 60).reason)
    }

    @Test
    fun evaluateAllCoversEveryCombination() {
        val data = LensStreamData(listOf(hd, fhd), listOf(FpsRange(24, 24), FpsRange(30, 30)))
        val modes = CapabilityFilter.evaluateAll(data)
        assertEquals(9, modes.size)
        val supported = modes.filter { it.supported }.map { it.resolution to it.fps }.toSet()
        assertEquals(
            setOf(Resolution.HD_720 to 24, Resolution.HD_720 to 30, Resolution.FHD_1080 to 24, Resolution.FHD_1080 to 30),
            supported,
        )
    }

    @Test
    fun rangesInThousandthsAreNormalized() {
        val (ranges, scale) = CapabilityFilter.normalizeFpsRanges(listOf(FpsRange(15000, 30000), FpsRange(30000, 30000)))
        assertEquals(listOf(FpsRange(15, 30), FpsRange(30, 30)), ranges)
        assertEquals(1000, scale)
        val (plain, plainScale) = CapabilityFilter.normalizeFpsRanges(typicalRanges)
        assertEquals(typicalRanges, plain)
        assertEquals(1, plainScale)
        assertEquals(1, CapabilityFilter.normalizeFpsRanges(emptyList()).second)
    }

    @Test
    fun lensCapabilitiesAnswerForTheEngine() {
        val lens = LensCapabilities(
            cameraId = "0",
            facing = LensFacing.BACK,
            sensorOrientation = 90,
            timestampSource = SensorTimestampSource.REALTIME,
            modes = CapabilityFilter.evaluateAll(LensStreamData(listOf(hd, fhd, uhd), typicalRanges, mapOf(uhd to 33_333_333L))),
            minZoomRatio = 1f,
            maxZoomRatio = 8f,
            hasFlash = true,
            maxAfRegions = 1,
            maxAeRegions = 1,
            activeArraySize = PixelSize(4000, 3000),
        )
        assertTrue(lens.isSupported(Resolution.FHD_1080, 60))
        assertNull(lens.errorFor(Resolution.FHD_1080, 60))
        assertEquals(StreamError.UnsupportedResolution(Resolution.UHD_4K, 60), lens.errorFor(Resolution.UHD_4K, 60))
        assertEquals(StreamError.UnsupportedResolution(Resolution.HD_720, 25), lens.errorFor(Resolution.HD_720, 25))
        assertEquals(PixelSize(1920, 1080), lens.recommendedPreviewSize(Resolution.UHD_4K))
        assertEquals(PixelSize(1280, 720), lens.recommendedPreviewSize(Resolution.HD_720))
        assertTrue(lens.supportsTapToFocus)
    }

    @Test
    fun errorCodesMirrorThePlatformConstants() {
        assertEquals(CameraAccessException.CAMERA_DISABLED, CameraErrorMapper.ACCESS_CAMERA_DISABLED)
        assertEquals(CameraAccessException.CAMERA_DISCONNECTED, CameraErrorMapper.ACCESS_CAMERA_DISCONNECTED)
        assertEquals(CameraAccessException.CAMERA_ERROR, CameraErrorMapper.ACCESS_CAMERA_ERROR)
        assertEquals(CameraAccessException.CAMERA_IN_USE, CameraErrorMapper.ACCESS_CAMERA_IN_USE)
        assertEquals(CameraAccessException.MAX_CAMERAS_IN_USE, CameraErrorMapper.ACCESS_MAX_CAMERAS_IN_USE)
        assertEquals(CameraDevice.StateCallback.ERROR_CAMERA_IN_USE, CameraErrorMapper.DEVICE_ERROR_CAMERA_IN_USE)
        assertEquals(CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE, CameraErrorMapper.DEVICE_ERROR_MAX_CAMERAS_IN_USE)
        assertEquals(CameraDevice.StateCallback.ERROR_CAMERA_DISABLED, CameraErrorMapper.DEVICE_ERROR_CAMERA_DISABLED)
        assertEquals(CameraDevice.StateCallback.ERROR_CAMERA_DEVICE, CameraErrorMapper.DEVICE_ERROR_CAMERA_DEVICE)
        assertEquals(CameraDevice.StateCallback.ERROR_CAMERA_SERVICE, CameraErrorMapper.DEVICE_ERROR_CAMERA_SERVICE)
    }

    @Test
    fun evictionsAreRecoverableAndFaultsAreNot() {
        for (reason in listOf(CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE, CameraAccessException.CAMERA_DISABLED, CameraAccessException.CAMERA_DISCONNECTED)) {
            assertEquals(StreamError.CameraInUse, CameraErrorMapper.fromAccessExceptionReason(reason))
        }
        assertEquals(StreamError.CameraUnavailable, CameraErrorMapper.fromAccessExceptionReason(CameraAccessException.CAMERA_ERROR))
        for (code in listOf(CameraDevice.StateCallback.ERROR_CAMERA_IN_USE, CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE, CameraDevice.StateCallback.ERROR_CAMERA_DISABLED)) {
            assertEquals(StreamError.CameraInUse, CameraErrorMapper.fromDeviceError(code))
        }
        assertEquals(StreamError.CameraUnavailable, CameraErrorMapper.fromDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_DEVICE))
        assertEquals(StreamError.CameraUnavailable, CameraErrorMapper.fromDeviceError(CameraDevice.StateCallback.ERROR_CAMERA_SERVICE))
        assertTrue(StreamError.CameraInUse.recoverable)
    }
}
