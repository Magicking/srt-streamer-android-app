package app.srtstreamer

import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.ui.OrientationRequest
import app.srtstreamer.ui.bpsToKbps
import app.srtstreamer.ui.camera.METER_FLOOR_DB
import app.srtstreamer.ui.camera.PeakHold
import app.srtstreamer.ui.camera.PictureRect
import app.srtstreamer.ui.camera.ScaleMode
import app.srtstreamer.ui.camera.dbToMeterFraction
import app.srtstreamer.ui.camera.nextZoom
import app.srtstreamer.ui.camera.pictureRect
import app.srtstreamer.ui.camera.tapToPicture
import app.srtstreamer.ui.countdownSeconds
import app.srtstreamer.ui.formatDuration
import app.srtstreamer.ui.formatOneDecimal
import app.srtstreamer.ui.liveDurationMs
import app.srtstreamer.ui.orientationRequest
import app.srtstreamer.ui.surfaceRotationToDegrees
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FormattingTest {
    @Test
    fun durationUnderAnHourIsMinutesAndSeconds() {
        assertEquals("00:00", formatDuration(0))
        assertEquals("00:00", formatDuration(999))
        assertEquals("00:01", formatDuration(1_000))
        assertEquals("12:34", formatDuration(754_000))
        assertEquals("59:59", formatDuration(3_599_999))
    }

    @Test
    fun durationFromAnHourShowsHours() {
        assertEquals("1:00:00", formatDuration(3_600_000))
        assertEquals("27:46:40", formatDuration(100_000_000))
    }

    @Test
    fun negativeDurationIsZero() = assertEquals("00:00", formatDuration(-5_000))

    @Test
    fun countdownRoundsUpAndStopsAtZero() {
        assertEquals(4, countdownSeconds(4_000))
        assertEquals(4, countdownSeconds(3_001))
        assertEquals(1, countdownSeconds(1))
        assertEquals(0, countdownSeconds(0))
        assertEquals(0, countdownSeconds(-200))
    }

    @Test
    fun liveDurationUsesLocalClockUnlessItDisagrees() {
        assertEquals(5_000, liveDurationMs(nowElapsedMs = 15_000, sinceElapsedMs = 10_000, statsDurationMs = 4_000))
        assertEquals(4_000, liveDurationMs(nowElapsedMs = 5_000, sinceElapsedMs = 10_000, statsDurationMs = 4_000))
    }

    @Test
    fun bitrateAndDecimals() {
        assertEquals(4000, bpsToKbps(4_000_000))
        assertEquals(128, bpsToKbps(127_600))
        assertEquals(0, bpsToKbps(0L))
        assertEquals("29.8", formatOneDecimal(29.84f))
        assertEquals("1.0", formatOneDecimal(1.0))
    }
}

class OrientationPolicyTest {
    @Test
    fun settingDecidesWhileIdle() {
        assertEquals(OrientationRequest.FOLLOW_SYSTEM, orientationRequest(OrientationLock.AUTO, streamActive = false))
        assertEquals(OrientationRequest.PORTRAIT, orientationRequest(OrientationLock.PORTRAIT, streamActive = false))
        assertEquals(OrientationRequest.LANDSCAPE, orientationRequest(OrientationLock.LANDSCAPE, streamActive = false))
    }

    @Test
    fun activeStreamPinsTheCurrentOrientationInEveryMode() {
        for (lock in OrientationLock.entries) {
            assertEquals(OrientationRequest.LOCK_CURRENT, orientationRequest(lock, streamActive = true))
        }
    }

    @Test
    fun rotationConstantsToDegrees() {
        assertEquals(listOf(0, 90, 180, 270), (0..3).map(::surfaceRotationToDegrees))
    }
}

class ViewfinderGeometryTest {
    private val tolerance = 1e-4f

    @Test
    fun fitLetterboxesAWidePictureInATallContainer() {
        val rect = pictureRect(1080f, 2400f, 16f / 9f, ScaleMode.FIT)
        assertEquals(0f, rect.left, tolerance)
        assertEquals(896.25f, rect.top, 0.01f)
        assertEquals(1080f, rect.width, tolerance)
        assertEquals(607.5f, rect.height, 0.01f)
    }

    @Test
    fun fitPillarboxesATallPictureInAWideContainer() {
        val rect = pictureRect(2400f, 1080f, 9f / 16f, ScaleMode.FIT)
        assertEquals(607.5f, rect.width, 0.01f)
        assertEquals(1080f, rect.height, tolerance)
        assertEquals(896.25f, rect.left, 0.01f)
        assertEquals(0f, rect.top, tolerance)
    }

    @Test
    fun cropOverflowsTheContainerSymmetrically() {
        val rect = pictureRect(1000f, 2000f, 1f, ScaleMode.CROP)
        assertEquals(PictureRect(-500f, 0f, 2000f, 2000f), rect)
    }

    @Test
    fun unknownAspectRatioFillsTheContainer() {
        assertEquals(PictureRect(0f, 0f, 300f, 500f), pictureRect(300f, 500f, 0f, ScaleMode.FIT))
    }

    @Test
    fun letterboxTapIsMappedIntoThePicture() {
        val rect = pictureRect(1080f, 2400f, 16f / 9f, ScaleMode.FIT)
        val centre = tapToPicture(540f, 1200f, rect)!!
        assertEquals(0.5f, centre.x, tolerance)
        assertEquals(0.5f, centre.y, tolerance)
        val topLeft = tapToPicture(rect.left, rect.top, rect)!!
        assertEquals(0f, topLeft.x, tolerance)
        assertEquals(0f, topLeft.y, tolerance)
        val lowerRight = tapToPicture(810f, rect.top + rect.height * 0.75f, rect)!!
        assertEquals(0.75f, lowerRight.x, tolerance)
        assertEquals(0.75f, lowerRight.y, tolerance)
    }

    @Test
    fun tapOnALetterboxBarIsNotInThePicture() {
        val rect = pictureRect(1080f, 2400f, 16f / 9f, ScaleMode.FIT)
        assertNull(tapToPicture(540f, 100f, rect))
        assertNull(tapToPicture(540f, 2300f, rect))
    }

    @Test
    fun cropTapAccountsForTheHiddenEdges() {
        // Square picture 2000 wide in a 1000 wide container: 500 px hidden on each side.
        val rect = pictureRect(1000f, 2000f, 1f, ScaleMode.CROP)
        val left = tapToPicture(0f, 0f, rect)!!
        assertEquals(0.25f, left.x, tolerance)
        assertEquals(0f, left.y, tolerance)
        val right = tapToPicture(1000f, 2000f, rect)!!
        assertEquals(0.75f, right.x, tolerance)
        assertEquals(1f, right.y, tolerance)
        assertNotNull(tapToPicture(500f, 1000f, rect))
    }

    @Test
    fun emptyPictureHasNoTapTarget() = assertNull(tapToPicture(1f, 1f, PictureRect(0f, 0f, 0f, 0f)))

    @Test
    fun zoomIsClampedToTheLensRange() {
        assertEquals(2f, nextZoom(1f, 2f, 1f, 8f), tolerance)
        assertEquals(8f, nextZoom(6f, 2f, 1f, 8f), tolerance)
        assertEquals(1f, nextZoom(1.2f, 0.5f, 1f, 8f), tolerance)
        assertEquals(0.6f, nextZoom(1f, 0.5f, 0.6f, 8f), tolerance)
        assertEquals(3f, nextZoom(3f, Float.NaN, 1f, 8f), tolerance)
        assertEquals(1f, nextZoom(1f, 3f, 1f, 1f), tolerance)
    }
}

class MeterMathTest {
    private val tolerance = 1e-4f

    @Test
    fun meterIsLinearInDecibelsBetweenFloorAndFullScale() {
        assertEquals(0f, dbToMeterFraction(METER_FLOOR_DB), tolerance)
        assertEquals(0.5f, dbToMeterFraction(-30f), tolerance)
        assertEquals(0.8f, dbToMeterFraction(-12f), tolerance)
        assertEquals(1f, dbToMeterFraction(0f), tolerance)
    }

    @Test
    fun meterClampsSilenceOvershootAndBadInput() {
        assertEquals(0f, dbToMeterFraction(-90f), tolerance)
        assertEquals(1f, dbToMeterFraction(6f), tolerance)
        assertEquals(0f, dbToMeterFraction(Float.NaN), tolerance)
        assertEquals(0f, dbToMeterFraction(-10f, floorDb = 0f), tolerance)
        assertEquals(0.75f, dbToMeterFraction(-10f, floorDb = -40f), tolerance)
    }

    @Test
    fun peakIsHeldThenFalls() {
        val hold = PeakHold(holdMs = 1_000, decayDbPerSecond = 20f)
        assertEquals(-6f, hold.update(-6f, nowMs = 0), tolerance)
        assertEquals(-6f, hold.update(-30f, nowMs = 900), tolerance)
        assertEquals(-16f, hold.update(-30f, nowMs = 1_500), tolerance)
        assertEquals(-30f, hold.update(-30f, nowMs = 5_000), tolerance)
        assertEquals(-3f, hold.update(-3f, nowMs = 5_100), tolerance)
    }
}
