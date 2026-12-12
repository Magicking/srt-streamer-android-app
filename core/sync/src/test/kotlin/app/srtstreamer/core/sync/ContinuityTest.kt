package app.srtstreamer.core.sync

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture and encode side keeps running while the transport reconnects and while the encoder
 * bitrate changes. These tests drive the whole sync chain through both and check that nothing in
 * it restarts or jumps.
 */
class ContinuityTest {
    private val epochNs = 123_456_789_000L
    private val bootAheadNs = 3_600_000_000_000L // sensor is on the boot-time base, 1 h ahead
    private val videoIntervalNs = 33_333_333L
    private val audioFrames = 1024
    private val sampleRate = 48_000
    private val audioIntervalUs = audioFrames * 1_000_000L / sampleRate

    private class Sent(val audio: Boolean, val ptsUs: Long, val atUs: Long)

    @Test
    fun `timestamps stay continuous across a reconnect gap and a bitrate change`() {
        val clock = FakeClock(epochNs)
        val timebase = SessionTimebase(clock)
        val sensorOffsetNs = SessionTimebase.offsetBetween(clock.ns, clock.ns + bootAheadNs)
        val video = PtsNormalizer(timebase)
        val audioClamp = PtsNormalizer(timebase)
        val audio = AudioTimestamper(sampleRate)
        val drift = AvDriftMeter()

        val reconnectFromUs = 3_000_000L
        val reconnectToUs = 6_500_000L
        val bitrateChangeAtUs = 8_000_000L
        val endUs = 12_000_000L

        val sent = ArrayList<Sent>()
        var lastVideoUs = -1L
        var lastAudioUs = -1L
        var videoFrames = 0L
        var audioBuffers = 0L
        var videoCount = 0
        var audioCount = 0
        var bitrateChanged = false

        while (true) {
            val nextVideoNs = epochNs + videoFrames * videoIntervalNs
            val nextAudioNs = epochNs + audioBuffers * audioFrames * 1_000_000_000L / sampleRate
            val isAudio = nextAudioNs <= nextVideoNs
            clock.ns = minOf(nextVideoNs, nextAudioNs)
            val nowUs = timebase.nowUs()
            if (nowUs >= endUs) break

            if (!bitrateChanged && nowUs >= bitrateChangeAtUs) {
                // Encoder bitrate is changed in place; the sync objects are deliberately untouched.
                bitrateChanged = true
            }

            val pts: Long
            if (isAudio) {
                pts = audioClamp.normalizeSessionUs(audio.stamp(audioFrames, timebase.toSessionUs(clock.ns)))
                if (lastAudioUs >= 0) assertTrue(abs((pts - lastAudioUs) - audioIntervalUs) <= 1)
                lastAudioUs = pts
                audioBuffers++
                audioCount++
                drift.onAudioPts(pts)
            } else {
                pts = video.normalize(clock.ns + bootAheadNs, sensorOffsetNs)
                if (lastVideoUs >= 0) assertTrue(abs((pts - lastVideoUs) - 33_333L) <= 1)
                lastVideoUs = pts
                videoFrames++
                videoCount++
                drift.onVideoPts(pts)
            }
            // PTS equals capture time on the session clock throughout, to rounding.
            assertTrue(abs(pts - nowUs) <= 1)

            // While reconnecting the transport is down, so frames are produced but not sent.
            val transportUp = nowUs < reconnectFromUs || nowUs >= reconnectToUs
            if (transportUp) sent += Sent(isAudio, pts, nowUs)
        }

        assertTrue(bitrateChanged)
        assertTrue(videoCount in 359..361)
        assertTrue(audioCount in 562..564)
        assertEquals(0L, video.clampedCount)
        assertEquals(0L, audioClamp.clampedCount)
        assertEquals(0, audio.reanchorCount)
        assertEquals(0f, drift.driftMs, 3f)

        // What the receiver sees: per track strictly increasing, and the hole in PTS across the
        // reconnect equals the wall-clock hole, so playback resumes in sync and on the same timeline.
        for (isAudio in booleanArrayOf(false, true)) {
            val track = sent.filter { it.audio == isAudio }
            val interval = if (isAudio) audioIntervalUs else 33_333L
            var gaps = 0
            for (i in 1 until track.size) {
                val ptsStep = track[i].ptsUs - track[i - 1].ptsUs
                val timeStep = track[i].atUs - track[i - 1].atUs
                assertTrue(ptsStep > 0)
                assertTrue(abs(ptsStep - timeStep) <= 1)
                assertTrue(MpegTsTime.diff90k(MpegTsTime.usTo90k(track[i].ptsUs), MpegTsTime.usTo90k(track[i - 1].ptsUs)) > 0)
                if (ptsStep > interval + 1) {
                    gaps++
                    assertTrue(abs(ptsStep - (reconnectToUs - reconnectFromUs)) <= 2 * interval)
                }
            }
            assertEquals(1, gaps)
            val firstAfter = track.first { it.atUs >= reconnectToUs }
            assertTrue(firstAfter.ptsUs >= reconnectToUs)
        }
    }

    @Test
    fun `a repeated or reordered timestamp around a bitrate change is clamped forward`() {
        val clock = FakeClock(epochNs)
        val video = PtsNormalizer(SessionTimebase(clock))
        var last = -1L
        val rawUs = longArrayOf(0, 33_333, 66_666, 66_666, 60_000, 100_000, 133_333)
        for (us in rawUs) {
            val pts = video.normalize(epochNs + us * 1_000L)
            assertTrue(pts > last)
            last = pts
        }
        assertEquals(133_333L, last)
        assertEquals(2L, video.clampedCount)
    }

    @Test
    fun `audio capture interrupted during the session resumes on the same timeline as video`() {
        val clock = FakeClock(epochNs)
        val timebase = SessionTimebase(clock)
        val audio = AudioTimestamper(sampleRate)
        val bufferNs = audioFrames * 1_000_000_000L / sampleRate

        var pts = 0L
        repeat(100) {
            pts = audio.stamp(audioFrames, timebase.toSessionUs(clock.ns))
            clock.ns += bufferNs
        }
        clock.ns += 4_000_000_000L // interruption: no buffers for 4 s
        val resumed = audio.stamp(audioFrames, timebase.toSessionUs(clock.ns))
        assertEquals(timebase.nowUs(), resumed)
        assertTrue(resumed - pts >= 4_000_000L)
        assertEquals(1, audio.reanchorCount)
    }
}
