package app.srtstreamer.media.audio

import app.srtstreamer.core.sync.AudioTimestamper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCaptureTimelineTest {
    private val rate = 48_000
    private val frames = 1024
    private val timeline = AudioCaptureTimeline(rate, frames)
    private val dur = timeline.bufferDurationUs // 21333

    /** Exact start of buffer [n] on a perfect clock starting at [origin]. */
    private fun at(origin: Long, n: Long): Long = origin + n * frames * 1_000_000L / rate

    @Test
    fun bufferDuration() {
        assertEquals(21_333L, dur)
        assertEquals(23_219L, AudioCaptureTimeline(44_100, 1024).bufferDurationUs)
    }

    @Test
    fun capturedBuffersAdvanceBySampleCount() {
        val origin = 1_000_000L
        var last = -1L
        for (n in 0L until 200L) {
            val start = at(origin, n)
            val pts = timeline.stampCaptured(nowUs = start + dur + 3_000, hardwareStartUs = start)
            assertEquals(start, pts)
            assertTrue(pts > last)
            last = pts
        }
    }

    @Test
    fun arrivalTimeIsUsedWhenThereIsNoHardwareTimestamp() {
        val pts = timeline.stampCaptured(nowUs = 500_000L)
        assertEquals(500_000L - dur, pts)
    }

    @Test
    fun implausibleHardwareTimestampsAreIgnored() {
        // In the future.
        assertEquals(500_000L - dur, AudioCaptureTimeline(rate, frames).stampCaptured(500_000L, 900_000L))
        // Far too old.
        assertEquals(
            5_000_000L - dur,
            AudioCaptureTimeline(rate, frames).stampCaptured(5_000_000L, 5_000_000L - AudioCaptureTimeline.MAX_HARDWARE_AGE_US - 1),
        )
        // Old but within the limit: backlog, taken as is.
        assertEquals(4_500_000L, AudioCaptureTimeline(rate, frames).stampCaptured(5_000_000L, 4_500_000L))
    }

    @Test
    fun noSilenceIsDueRightAfterCapture() {
        val pts = timeline.stampCaptured(1_000_000L + dur, 1_000_000L)
        assertEquals(1_000_000L, pts)
        // The next buffer would end one buffer later.
        assertFalse(timeline.silenceDue(1_000_000L + dur))
        assertFalse(timeline.silenceDue(1_000_000L + 2 * dur - 1))
        assertEquals(1L, timeline.untilNextSilenceUs(1_000_000L + 2 * dur - 1).coerceAtMost(1L))
        assertTrue(timeline.silenceDue(at(1_000_000L, 2)))
    }

    @Test
    fun silenceContinuesTheTimelineAtTheRightPace() {
        val origin = 2_000_000L
        // Ten real buffers.
        for (n in 0L until 10L) timeline.stampCaptured(at(origin, n + 1), at(origin, n))

        // The recorder dies. Simulate a loop that wakes every 5 ms for one second.
        val stamps = ArrayList<Long>()
        var now = at(origin, 10)
        val end = now + 1_000_000L
        while (now <= end) {
            while (timeline.silenceDue(now)) stamps.add(timeline.stampSilence())
            now += 5_000L
        }

        // One second of audio is 46.875 buffers: 46 are complete by then.
        assertEquals(46, stamps.size)
        // Contiguous with the real audio and with each other (1 us of integer rounding allowed).
        for ((i, pts) in stamps.withIndex()) assertEquals(at(origin, 10L + i).toDouble(), pts.toDouble(), 1.0)
        assertEquals(0, timeline.pacingResyncs)
    }

    @Test
    fun silenceIsNeverEmittedAheadOfTheClock() {
        timeline.stampCaptured(1_000_000L + dur, 1_000_000L)
        var now = 1_000_000L + dur
        repeat(500) {
            while (timeline.silenceDue(now)) {
                val pts = timeline.stampSilence()
                assertTrue("buffer ending ${pts + dur} emitted at $now", pts + dur <= now + 1)
            }
            now += 7_000L
        }
    }

    @Test
    fun lateWakeUpIsFilledInBufferByBuffer() {
        timeline.stampCaptured(1_000_000L + dur, 1_000_000L)
        // The thread was busy reopening the recorder for 300 ms.
        val now = at(1_000_000L, 1) + 300_000L
        var count = 0
        var last = 0L
        while (timeline.silenceDue(now)) {
            last = timeline.stampSilence()
            count++
        }
        assertEquals(14, count) // 300 ms / 21.33 ms
        assertEquals(at(1_000_000L, 14).toDouble(), last.toDouble(), 1.0)
        assertEquals(0, timeline.pacingResyncs)
        assertTrue(timeline.untilNextSilenceUs(now) in 1..dur)
    }

    @Test
    fun hugeStallSkipsAheadInsteadOfFlooding() {
        timeline.stampCaptured(1_000_000L + dur, 1_000_000L)
        val now = 1_000_000L + 10_000_000L
        assertTrue(timeline.silenceDue(now))
        val pts = timeline.stampSilence()
        assertEquals(now - dur, pts) // re-anchored at the clock: the gap is real
        assertEquals(1, timeline.pacingResyncs)
        assertFalse(timeline.silenceDue(now))
    }

    @Test
    fun captureResumesAfterSilenceWithoutGoingBackwards() {
        val origin = 1_000_000L
        timeline.stampCaptured(at(origin, 1), at(origin, 0))
        var now = at(origin, 1)
        var last = origin
        // Half a second down.
        while (now < origin + 500_000L) {
            while (timeline.silenceDue(now)) last = timeline.stampSilence()
            now += 4_000L
        }
        // The new recorder's first buffer overlaps the last silent one by 10 ms.
        val overlapping = timeline.stampCaptured(now + dur, last + dur - 10_000L)
        assertTrue(overlapping > last)
        // It is slewed, not jumped: within a small step of the sample-count position.
        assertTrue(overlapping - (last + dur) in -200L..0L)
        // And the next one keeps going from there.
        val next = timeline.stampCaptured(now + 2 * dur, last + 2 * dur - 10_000L)
        assertTrue(next - overlapping in (dur - 200)..(dur + 1))
    }

    @Test
    fun silenceWithNoAudioBeforeItStartsAtTheClock() {
        val now = 3_000_000L
        assertTrue(timeline.silenceDue(now))
        assertEquals(now - dur, timeline.stampSilence())
        assertFalse(timeline.silenceDue(now))
    }

    @Test
    fun ptsIsStrictlyIncreasingAcrossAMixOfEverything() {
        val ts = AudioTimestamper(rate)
        val t = AudioCaptureTimeline(rate, frames, ts)
        var now = 100_000L
        var last = -1L
        fun check(pts: Long) {
            assertTrue("$pts after $last", pts > last)
            last = pts
        }
        repeat(50) { now += dur; check(t.stampCaptured(now, now - dur - 2_000)) }
        repeat(40) { now += 9_000; while (t.silenceDue(now)) check(t.stampSilence()) }
        repeat(50) { now += dur; check(t.stampCaptured(now)) }
        now += 3_000_000L
        while (t.silenceDue(now)) check(t.stampSilence())
        repeat(50) { now += dur; check(t.stampCaptured(now, now - dur)) }
        assertEquals(last, ts.lastPtsUs)
    }
}
