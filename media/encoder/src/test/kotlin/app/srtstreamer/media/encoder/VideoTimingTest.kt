package app.srtstreamer.media.encoder

import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.VideoSettings
import app.srtstreamer.core.sync.PtsNormalizer
import app.srtstreamer.core.sync.SessionTimebase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoTimingTest {
    private val epochNs = 5_000_000_000L
    private fun converter(offsetNs: Long = 0L) =
        VideoTimestampConverter(PtsNormalizer(SessionTimebase(Clock { epochNs }, epochNs)), offsetNs)

    @Test
    fun sensorTimeOnTheSessionClockBecomesTimeSinceTheEpoch() {
        val c = converter()
        assertEquals(0L, c.lastPtsUs)
        // The encoder reports microseconds; 5.1 s on the clock is 100 ms into the session.
        assertEquals(100_000L, c.toSessionPtsUs(5_100_000L))
        assertEquals(133_333L, c.toSessionPtsUs(5_133_333L))
        assertEquals(133_333L, c.lastPtsUs)
    }

    @Test
    fun bootTimeSensorClockIsShiftedByTheOffset() {
        // The sensor clock reads 90 s where the session clock reads 5 s: offset is -85 s.
        val offsetNs = SessionTimebase.offsetBetween(sessionClockNowNs = 5_000_000_000L, sourceClockNowNs = 90_000_000_000L)
        val c = converter(offsetNs)
        assertEquals(250_000L, c.toSessionPtsUs(90_250_000L))
    }

    @Test
    fun offsetCanBeReplacedOnACameraSwitchAndPtsKeepsIncreasing() {
        val c = converter(-85_000_000_000L)
        assertEquals(1_000_000L, c.toSessionPtsUs(91_000_000L))
        // The other lens stamps on the session clock itself.
        c.offsetToSessionClockNs = 0L
        assertEquals(1_200_000L, c.toSessionPtsUs(6_200_000L))
        // A frame that would land before the previous one is nudged forward, never back.
        assertEquals(1_200_001L, c.toSessionPtsUs(6_100_000L))
    }

    @Test
    fun framesFromBeforeTheSessionAreClampedToItsStart() {
        val c = converter()
        assertEquals(0L, c.toSessionPtsUs(4_900_000L))
        assertEquals(1L, c.toSessionPtsUs(4_950_000L))
        assertEquals(33_000L, c.toSessionPtsUs(5_033_000L))
    }

    @Test
    fun steadyFramesHaveNoGaps() {
        val counter = VideoFrameGapCounter(30)
        var t = 1_000_000L
        repeat(100) {
            assertEquals(0, counter.onFrame(t))
            t += if (it % 3 == 0) 33_334L else 33_333L
        }
        assertEquals(0L, counter.total)
    }

    @Test
    fun jitterBelowHalfAFrameIsNotAGap() {
        val counter = VideoFrameGapCounter(30)
        counter.onFrame(0L)
        assertEquals(0, counter.onFrame(45_000L))
        assertEquals(0, counter.onFrame(65_000L))
        assertEquals(0L, counter.total)
    }

    @Test
    fun missingFramesAreCounted() {
        val counter = VideoFrameGapCounter(30)
        counter.onFrame(0L)
        assertEquals(1, counter.onFrame(66_666L))
        assertEquals(3, counter.onFrame(200_000L))
        assertEquals(0, counter.onFrame(233_333L))
        assertEquals(4L, counter.total)
    }

    @Test
    fun discontinuityAndBackwardStepsAreNotGaps() {
        val counter = VideoFrameGapCounter(60)
        counter.onFrame(0L)
        counter.discontinuity()
        assertEquals(0, counter.onFrame(5_000_000L))
        assertEquals(0, counter.onFrame(4_000_000L))
        assertEquals(0, counter.onFrame(4_016_667L))
        assertEquals(0L, counter.total)
    }

    @Test
    fun configCopiesSettingsAndTakesTheEncodedSize() {
        val settings = VideoSettings(Resolution.HD_720, fps = 60, bitrateBps = 6_000_000, keyframeIntervalSec = 1)
        assertEquals(VideoEncoderConfig(1280, 720, 60, 6_000_000, 1), VideoEncoderConfig.from(settings))
        assertEquals(VideoEncoderConfig(720, 1280, 60, 6_000_000, 1), VideoEncoderConfig.from(settings, 720, 1280))
        assertThrows(IllegalArgumentException::class.java) { VideoEncoderConfig(0, 720, 30, 1, 2) }
    }

    @Test
    fun exceptionsMapToStreamErrors() {
        assertEquals(StreamError.EncoderFailure("boom"), VideoEncoderException("boom").toStreamError(Resolution.HD_720))
        assertEquals(
            StreamError.UnsupportedResolution(Resolution.UHD_4K, 60),
            VideoEncoderUnsupportedException(2160, 3840, 60, "no").toStreamError(Resolution.UHD_4K),
        )
    }
}
