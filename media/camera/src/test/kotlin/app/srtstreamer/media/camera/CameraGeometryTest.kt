package app.srtstreamer.media.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraGeometryTest {
    private val hd = PixelSize(1280, 720)

    @Test
    fun surfaceRotationConstantsMapToDegrees() {
        assertEquals(listOf(0, 90, 180, 270), (0..3).map(CameraOrientation::surfaceRotationToDegrees))
        assertThrows(IllegalArgumentException::class.java) { CameraOrientation.surfaceRotationToDegrees(4) }
    }

    @Test
    fun backCameraRotationFollowsTheDisplayBackwards() {
        // Typical phone: back sensor mounted at 90.
        val rotations = listOf(0, 90, 180, 270).map { CameraOrientation.relativeRotation(90, it, LensFacing.BACK) }
        assertEquals(listOf(90, 0, 270, 180), rotations)
    }

    @Test
    fun frontCameraRotationFollowsTheDisplayForwards() {
        // Typical phone: front sensor mounted at 270.
        val rotations = listOf(0, 90, 180, 270).map { CameraOrientation.relativeRotation(270, it, LensFacing.FRONT) }
        assertEquals(listOf(270, 0, 90, 180), rotations)
    }

    @Test
    fun landscapeNaturalDeviceNeedsNoRotationAtRest() {
        assertEquals(0, CameraOrientation.relativeRotation(0, 0, LensFacing.BACK))
        assertEquals(90, CameraOrientation.relativeRotation(0, 270, LensFacing.BACK))
        assertEquals(270, CameraOrientation.relativeRotation(0, 270, LensFacing.FRONT))
    }

    @Test
    fun rejectsAnglesThatAreNotQuarterTurns() {
        assertThrows(IllegalArgumentException::class.java) { CameraOrientation.relativeRotation(45, 0, LensFacing.BACK) }
        assertThrows(IllegalArgumentException::class.java) { CameraOrientation.relativeRotation(90, 360, LensFacing.BACK) }
    }

    @Test
    fun streamOrientationInPortraitSwapsTheEncodedSize() {
        val o = CameraOrientation.streamOrientation(90, 0, LensFacing.BACK, hd)
        assertEquals(90, o.bufferRotationDegrees)
        assertEquals(hd, o.cameraBufferSize)
        assertEquals(PixelSize(720, 1280), o.uprightSize)
        assertEquals(0, o.textureRotationDegrees)
        assertFalse(o.textureNeedsUnmirror)
    }

    @Test
    fun streamOrientationInLandscapeKeepsTheSizeAndCountersTheDisplay() {
        val left = CameraOrientation.streamOrientation(90, 90, LensFacing.BACK, hd)
        assertEquals(0, left.bufferRotationDegrees)
        assertEquals(hd, left.uprightSize)
        assertEquals(270, left.textureRotationDegrees)

        val right = CameraOrientation.streamOrientation(90, 270, LensFacing.BACK, hd)
        assertEquals(180, right.bufferRotationDegrees)
        assertEquals(hd, right.uprightSize)
        assertEquals(90, right.textureRotationDegrees)
    }

    @Test
    fun frontStreamIsUnmirrored() {
        val o = CameraOrientation.streamOrientation(270, 0, LensFacing.FRONT, hd)
        assertEquals(270, o.bufferRotationDegrees)
        assertEquals(PixelSize(720, 1280), o.uprightSize)
        assertTrue(o.textureNeedsUnmirror)
    }

    @Test
    fun rotatedSizeSwapsOnQuarterTurnsOnly() {
        assertEquals(hd, CameraOrientation.rotatedSize(hd, 0))
        assertEquals(hd, CameraOrientation.rotatedSize(hd, 180))
        assertEquals(hd.swapped, CameraOrientation.rotatedSize(hd, 90))
        assertEquals(hd.swapped, CameraOrientation.rotatedSize(hd, 270))
    }

    @Test
    fun zoomOfOneIsTheWholeArray() {
        assertEquals(PixelRect(0, 0, 4000, 3000), ZoomMath.cropRegion(PixelSize(4000, 3000), 1f))
    }

    @Test
    fun zoomCropIsCentredAndScaled() {
        assertEquals(PixelRect(1000, 750, 3000, 2250), ZoomMath.cropRegion(PixelSize(4000, 3000), 2f))
        assertEquals(PixelRect(1500, 1125, 2500, 1875), ZoomMath.cropRegion(PixelSize(4000, 3000), 4f))
    }

    @Test
    fun zoomCropToleratesBadRatios() {
        val whole = PixelRect(0, 0, 4000, 3000)
        assertEquals(whole, ZoomMath.cropRegion(PixelSize(4000, 3000), 0.5f))
        assertEquals(whole, ZoomMath.cropRegion(PixelSize(4000, 3000), Float.NaN))
        val tiny = ZoomMath.cropRegion(PixelSize(4000, 3000), 1e9f)
        assertEquals(1, tiny.width)
        assertEquals(1, tiny.height)
    }

    @Test
    fun zoomRatioIsClampedToTheLensRange() {
        assertEquals(8f, ZoomMath.clampRatio(20f, 1f, 8f), 0f)
        assertEquals(0.6f, ZoomMath.clampRatio(0.1f, 0.6f, 8f), 0f)
        assertEquals(3f, ZoomMath.clampRatio(3f, 1f, 8f), 0f)
        assertEquals(1f, ZoomMath.clampRatio(Float.NaN, 1f, 8f), 0f)
        assertEquals(1f, ZoomMath.clampRatio(2f, 1f, 0.5f), 0f)
    }

    @Test
    fun clockOffsetUsesTheTightestRound() {
        // Session clock readings: three rounds with windows 100, 10 and 50.
        val session = listOf(1_000L, 1_100L, 2_000L, 2_010L, 3_000L, 3_050L).iterator()
        val source = listOf(500L, 1_500L, 2_500L).iterator()
        val offset = ClockOffsetSampler.sample({ session.next() }, { source.next() }, rounds = 3)
        assertEquals(2_005L - 1_500L, offset)
    }

    @Test
    fun clockOffsetIsZeroForTheSameClock() {
        var t = 0L
        assertEquals(0L, ClockOffsetSampler.sample({ t }, { t++ }))
    }
}
