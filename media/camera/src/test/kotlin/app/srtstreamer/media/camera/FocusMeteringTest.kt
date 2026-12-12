package app.srtstreamer.media.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class FocusMeteringTest {
    private val array = PixelRect(0, 0, 4000, 3000)

    private fun assertPoint(expectedU: Float, expectedV: Float, actual: Pair<Float, Float>) {
        assertEquals(expectedU, actual.first, 1e-6f)
        assertEquals(expectedV, actual.second, 1e-6f)
    }

    @Test
    fun unrotatedPictureMapsStraightThrough() {
        assertPoint(0.2f, 0.7f, FocusMetering.uprightToSensor(0.2f, 0.7f, 0, mirrored = false))
    }

    @Test
    fun backCameraPortraitTopOfScreenIsTheLeftOfTheSensor() {
        // Rotating the sensor image 90 clockwise puts its left edge at the top.
        assertPoint(0f, 0.5f, FocusMetering.uprightToSensor(0.5f, 0f, 90, mirrored = false))
        // The top right of the screen is the sensor's top left; the bottom left its bottom right.
        assertPoint(0f, 0f, FocusMetering.uprightToSensor(1f, 0f, 90, mirrored = false))
        assertPoint(1f, 1f, FocusMetering.uprightToSensor(0f, 1f, 90, mirrored = false))
        assertPoint(0.7f, 0.8f, FocusMetering.uprightToSensor(0.2f, 0.7f, 90, mirrored = false))
    }

    @Test
    fun upsideDownPictureInvertsBothAxes() {
        assertPoint(0.8f, 0.3f, FocusMetering.uprightToSensor(0.2f, 0.7f, 180, mirrored = false))
    }

    @Test
    fun threeQuarterTurnPutsTheSensorRightEdgeOnTop() {
        assertPoint(1f, 0.5f, FocusMetering.uprightToSensor(0.5f, 0f, 270, mirrored = false))
        assertPoint(0.3f, 0.2f, FocusMetering.uprightToSensor(0.2f, 0.7f, 270, mirrored = false))
    }

    @Test
    fun frontCameraPreviewIsUnmirroredBeforeRotating() {
        // Front lens in portrait: rotation 270 and a mirrored preview. A tap on the left of the
        // screen is the right of the unmirrored picture.
        assertPoint(0.3f, 0.8f, FocusMetering.uprightToSensor(0.2f, 0.7f, 270, mirrored = true))
        // Mirroring leaves the vertical screen axis, hence the sensor's horizontal axis, alone.
        assertEquals(
            FocusMetering.uprightToSensor(0.2f, 0.7f, 270, mirrored = false).first,
            FocusMetering.uprightToSensor(0.2f, 0.7f, 270, mirrored = true).first,
            0f,
        )
    }

    @Test
    fun frontCameraLandscapeMirrorsTheSensorHorizontally() {
        assertPoint(0.8f, 0.7f, FocusMetering.uprightToSensor(0.2f, 0.7f, 0, mirrored = true))
    }

    @Test
    fun rotationsComposeBackToTheStart() {
        // Mapping through all four quarter turns of the same sensor point gives distinct screen
        // points, each of which maps back to that sensor point.
        val screenPoints = mapOf(0 to (0.25f to 0.4f), 90 to (0.6f to 0.25f), 180 to (0.75f to 0.6f), 270 to (0.4f to 0.75f))
        for ((rotation, point) in screenPoints) {
            assertPoint(0.25f, 0.4f, FocusMetering.uprightToSensor(point.first, point.second, rotation, mirrored = false))
        }
    }

    @Test
    fun outOfRangeTapsAreClamped() {
        assertPoint(0f, 1f, FocusMetering.uprightToSensor(-3f, 7f, 0, mirrored = false))
    }

    @Test
    fun visibleRegionOfAFourByThreeSensorForSixteenByNine() {
        assertEquals(PixelRect(0, 375, 4000, 2625), FocusMetering.visibleRegion(array, 16, 9))
    }

    @Test
    fun visibleRegionOfAWideCropIsNarrowed() {
        assertEquals(PixelRect(500, 0, 3500, 1000), FocusMetering.visibleRegion(PixelRect(0, 0, 4000, 1000), 3, 1))
        // 2000 wide at 16:9 is 1125 high, centred in the 1500-high crop.
        assertEquals(PixelRect(1000, 937, 3000, 2062), FocusMetering.visibleRegion(PixelRect(1000, 750, 3000, 2250), 16, 9))
    }

    @Test
    fun meteringRectIsCentredOnTheTap() {
        val visible = FocusMetering.visibleRegion(array, 16, 9)
        val rect = FocusMetering.meteringRect(0.5f, 0.5f, 0, mirrored = false, visible = visible, sizeFraction = 0.2f)
        assertEquals(450, rect.width)
        assertEquals(450, rect.height)
        assertEquals(PixelRect(1775, 1275, 2225, 1725), rect)
    }

    @Test
    fun meteringRectInPortraitLandsInTheRotatedSpot() {
        val visible = FocusMetering.visibleRegion(array, 16, 9)
        // Upper middle of a portrait back-camera picture: left part of the sensor, mid height.
        val rect = FocusMetering.meteringRect(0.5f, 0.25f, 90, mirrored = false, visible = visible, sizeFraction = 0.2f)
        assertEquals(PixelRect(775, 1275, 1225, 1725), rect)
    }

    @Test
    fun meteringRectStaysInsideTheVisibleRegion() {
        val visible = FocusMetering.visibleRegion(array, 16, 9)
        val topLeft = FocusMetering.meteringRect(0f, 0f, 0, mirrored = false, visible = visible, sizeFraction = 0.2f)
        assertEquals(PixelRect(0, 375, 450, 825), topLeft)
        val bottomRight = FocusMetering.meteringRect(1f, 1f, 0, mirrored = false, visible = visible, sizeFraction = 0.2f)
        assertEquals(PixelRect(3550, 2175, 4000, 2625), bottomRight)
    }

    @Test
    fun meteringRectFollowsACropRegionZoom() {
        // 2x crop-region zoom: the same tap addresses the middle half of the array.
        val crop = ZoomMath.cropRegion(PixelSize(4000, 3000), 2f)
        val visible = FocusMetering.visibleRegion(crop, 16, 9)
        assertEquals(PixelRect(1000, 937, 3000, 2062), visible)
        val rect = FocusMetering.meteringRect(0.25f, 0.5f, 0, mirrored = false, visible = visible, sizeFraction = 0.2f)
        assertEquals(225, rect.width)
        assertEquals(1500, (rect.left + rect.right) / 2)
        assertEquals(1500, (rect.top + rect.bottom) / 2)
    }

    @Test
    fun mirroredMeteringRectIsOnTheOtherSide() {
        val visible = FocusMetering.visibleRegion(array, 16, 9)
        val plain = FocusMetering.meteringRect(0.25f, 0.5f, 0, mirrored = false, visible = visible)
        val mirrored = FocusMetering.meteringRect(0.75f, 0.5f, 0, mirrored = true, visible = visible)
        assertEquals(plain, mirrored)
    }
}
