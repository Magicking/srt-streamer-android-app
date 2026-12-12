package app.srtstreamer.recording

import app.srtstreamer.core.model.TrackType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPipelineTest {
    private val av = RecordingConfig(width = 1280, height = 720, rotationDegrees = 90, sampleRate = 44_100, channelCount = 1)
    private val audioOnly = RecordingConfig(hasVideo = false)
    private val target = FakeTarget()

    private fun pipeline(config: RecordingConfig = av, minFree: Long = 1000) = RecordingPipeline(config, target, minFree)

    private fun RecordingPipeline.feed(vararg frames: QueuedFrame) = frames.forEach { assertTrue(process(it)) }

    // --- track setup and start gating ---

    @Test fun `starts on the first keyframe once both configs are in`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig())
        assertFalse(p.started)
        assertTrue(target.calls.isEmpty())
        p.feed(key(1000))
        assertTrue(p.started)
        assertEquals(listOf("addVideo", "addAudio", "start"), target.calls)
        assertEquals(listOf((SC4 + SPS).toList(), (SC4 + PPS).toList(), 1280, 720), target.videoFormat)
        assertEquals(listOf(ASC.toList(), 44_100, 1), target.audioFormat)
        assertEquals(90, target.rotation)
        assertEquals(1, target.samples.size)
        assertTrue(target.samples[0].keyFrame)
    }

    @Test fun `waits for the audio config before starting`() {
        val p = pipeline()
        p.feed(videoConfig(), key(0), delta(33), audio(10))
        assertFalse(p.started)
        p.feed(audioConfig(), delta(66), audio(40))
        assertFalse(p.started) // configs complete, still needs a keyframe
        p.feed(key(100), delta(133), audio(120))
        assertTrue(p.started)
        assertEquals(listOf(0L, 33L), target.pts(target.videoTrack))
        assertEquals(listOf(20L), target.pts(target.audioTrack))
    }

    @Test fun `waits for the video config before starting`() {
        val p = pipeline()
        p.feed(audioConfig(), audio(0), key(10), videoConfig(), delta(43))
        assertFalse(p.started)
        p.feed(key(76))
        assertTrue(p.started)
    }

    @Test fun `mid-stream start skips delta frames until a keyframe`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), delta(500), audio(505), delta(533), key(566), delta(599))
        assertEquals(listOf(0L, 33L), target.pts(target.videoTrack))
        assertTrue(target.samples.first().keyFrame)
        assertFalse(target.samples.last().keyFrame)
        assertTrue(target.pts(target.audioTrack).isEmpty())
    }

    @Test fun `takes parameter sets from an inline keyframe when no config frame came`() {
        val p = pipeline()
        p.feed(audioConfig(), key(0, SC4 + SPS + SC4 + PPS + SC4 + IDR))
        assertTrue(p.started)
        assertEquals((SC4 + SPS).toList(), target.videoFormat!![0])
        assertArrayEquals(SC4 + IDR, target.samples[0].data)
    }

    @Test fun `malformed video config is ignored`() {
        val p = pipeline()
        p.feed(QueuedFrame(TrackType.VIDEO, SC4 + SPS, 0, false, true), audioConfig(), key(0))
        assertFalse(p.started)
    }

    @Test fun `audio-only starts on the first audio frame after its config`() {
        val p = pipeline(audioOnly)
        p.feed(audio(5000))
        assertFalse(p.started)
        p.feed(audioConfig(), audio(5021), audio(5042))
        assertEquals(listOf("addAudio", "start"), target.calls)
        assertEquals(listOf(0L, 21L), target.pts(target.audioTrack))
        assertNull(target.videoFormat)
    }

    @Test fun `audio-only ignores stray video`() {
        val p = pipeline(audioOnly)
        p.feed(videoConfig(), key(0), audioConfig(), audio(10), delta(33))
        assertEquals(1, target.samples.size)
        assertEquals(target.audioTrack, target.samples[0].track)
    }

    @Test fun `video-only does not wait for audio`() {
        val p = pipeline(RecordingConfig(hasAudio = false, width = 640, height = 360))
        p.feed(videoConfig(), audio(0), key(10), audio(20), delta(43))
        assertEquals(listOf("addVideo", "start"), target.calls)
        assertEquals(listOf(0L, 33L), target.pts(target.videoTrack))
        assertEquals(2, target.samples.size)
    }

    @Test fun `config repeated after start is not written as a sample`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(0), videoConfig(), audioConfig(), delta(33))
        assertEquals(2, target.samples.size)
        assertEquals(listOf("addVideo", "addAudio", "start"), target.calls)
    }

    @Test fun `invalid rotation falls back to zero and negatives wrap`() {
        assertEquals(0, RecordingConfig(rotationDegrees = 45).normalizedRotation)
        assertEquals(270, RecordingConfig(rotationDegrees = -90).normalizedRotation)
        assertEquals(90, RecordingConfig(rotationDegrees = 450).normalizedRotation)
        assertEquals(180, RecordingConfig(rotationDegrees = 180).normalizedRotation)
    }

    // --- sample format ---

    @Test fun `video samples reach the muxer as VCL units with 4-byte start codes`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(0, SC4 + AUD + SC4 + SPS + SC4 + PPS + SC3 + IDR), delta(33, SC3 + SLICE))
        assertArrayEquals(SC4 + IDR, target.samples[0].data)
        assertArrayEquals(SC4 + SLICE, target.samples[1].data)
    }

    @Test fun `video frame without picture data is skipped`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(0, SC4 + SEI))
        assertFalse(p.started)
        p.feed(key(33), delta(66, SC4 + SEI), delta(99))
        assertEquals(listOf(0L, 66L), target.pts(target.videoTrack))
    }

    // --- timestamps ---

    @Test fun `both tracks are rebased by the same offset`() {
        val p = pipeline()
        val t0 = 987_654_321L
        p.feed(videoConfig(), audioConfig(), key(t0), audio(t0 + 4_000), delta(t0 + 33_333), audio(t0 + 25_333))
        assertEquals(listOf(0L, 33_333L), target.pts(target.videoTrack))
        assertEquals(listOf(4_000L, 25_333L), target.pts(target.audioTrack))
    }

    @Test fun `audio older than the first video frame is discarded`() {
        val p = pipeline()
        // The audio frame was queued after the keyframe but captured before it.
        p.feed(videoConfig(), audioConfig(), key(1000), audio(990), audio(1011))
        assertEquals(listOf(11L), target.pts(target.audioTrack))
        assertEquals(1, p.audioSamples)
    }

    @Test fun `non-increasing timestamps are nudged forward per track`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(100), delta(133), delta(133), delta(120), delta(166))
        assertEquals(listOf(0L, 33L, 34L, 35L, 66L), target.pts(target.videoTrack))
        p.feed(audio(150), audio(150), audio(171))
        assertEquals(listOf(50L, 51L, 71L), target.pts(target.audioTrack))
        assertEquals(3, p.adjustedTimestamps)
    }

    @Test fun `audio at exactly the start timestamp is kept`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(100), audio(100))
        assertEquals(listOf(0L), target.pts(target.audioTrack))
    }

    // --- finishing and failures ---

    @Test fun `finish saves and keeps the file`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(0), audio(1))
        assertEquals(RecordingOutcome.Saved("SRT_test.mp4"), p.finish())
        assertEquals(true, target.closedKeep)
        assertEquals(1, target.closeCount)
    }

    @Test fun `finish before the muxer started discards the file`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), delta(0))
        assertEquals(RecordingOutcome.Failed(RecordingPipeline.NOTHING_RECORDED), p.finish())
        assertEquals(false, target.closedKeep)
    }

    @Test fun `write failure stops the recording and keeps the partial file`() {
        val p = pipeline()
        target.failOnWriteNumber = 3
        p.feed(videoConfig(), audioConfig(), key(0), delta(33))
        assertFalse(p.process(delta(66)))
        assertTrue(p.failed)
        assertFalse(p.process(delta(99))) // nothing more is written
        assertEquals(2, target.samples.size)
        assertEquals(RecordingOutcome.Failed("disk error", "SRT_test.mp4"), p.finish())
        assertEquals(true, target.closedKeep)
    }

    @Test fun `failure on the very first write leaves nothing to keep`() {
        val p = pipeline()
        target.failOnWriteNumber = 1
        p.feed(videoConfig(), audioConfig())
        assertFalse(p.process(key(0)))
        assertEquals(RecordingOutcome.Failed("disk error"), p.finish())
        assertEquals(false, target.closedKeep)
    }

    @Test fun `failure while finalizing is reported and nothing is claimed kept`() {
        val p = pipeline()
        target.failOnClose = true
        p.feed(videoConfig(), audioConfig(), key(0))
        assertEquals(RecordingOutcome.Failed("stop failed"), p.finish())
    }

    @Test fun `low storage at start fails before any track is added`() {
        val p = pipeline(minFree = 1000)
        target.freeBytes = 999
        p.feed(videoConfig(), audioConfig())
        assertFalse(p.process(key(0)))
        assertTrue(target.calls.isEmpty())
        assertEquals(RecordingOutcome.Failed("Storage is full"), p.finish())
        assertEquals(false, target.closedKeep)
    }

    @Test fun `storage running out mid-recording stops and finalizes`() {
        val p = pipeline(minFree = 1000)
        target.freeBytes = 5000
        p.feed(videoConfig(), audioConfig(), key(0), delta(1_000_000))
        target.freeBytes = 10
        p.feed(delta(1_500_000)) // next check is due at 2 s
        assertFalse(p.process(delta(2_000_000)))
        assertEquals(RecordingOutcome.Failed("Storage is full", "SRT_test.mp4"), p.finish())
        assertEquals(true, target.closedKeep)
    }

    @Test fun `unknown free space does not block recording`() {
        val p = pipeline()
        target.freeBytes = null
        p.feed(videoConfig(), audioConfig(), key(0), delta(5_000_000))
        assertEquals(2, target.samples.size)
    }

    @Test fun `process after finish is refused and finish is not repeated`() {
        val p = pipeline()
        p.feed(videoConfig(), audioConfig(), key(0))
        p.finish()
        assertFalse(p.process(delta(33)))
        assertTrue(p.finish() is RecordingOutcome.Failed)
        assertEquals(1, target.closeCount)
    }
}
