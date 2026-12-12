package app.srtstreamer.streaming

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.transport.srt.BackoffPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamSessionTest {
    private val clock = FakeClock()
    private val transport = ScriptedTransport()
    private val media = FakeMediaPipeline()
    private val callbacks = RecordingCallbacks()
    private val rate = FakeRateControl(next = 4_000_000)
    private var elapsedMs = 5_000L
    private var recording = false

    private val video = AppSettings(srt = SrtSettings(host = "example.org"))
    private val audioOnly = video.copy(audioOnly = true)

    private fun TestScope.session(settings: AppSettings) = StreamSession(
        settings, transport, backgroundScope, clock, { elapsedMs }, callbacks,
        isRecording = { recording }, rate = rate, backoff = BackoffPolicy(jitterRatio = 0.0),
    )

    private fun StreamSession.audio(ptsUs: Long) = frameSink.onFrame(Frames.audio(ptsUs))

    @Test
    fun `first connection goes live with tables first and a keyframe request`() = runTest {
        val session = session(audioOnly)
        session.frameSink.onFrame(Frames.audioConfig())
        session.audio(0) // Before the link is up: dropped.
        session.start(media)
        runCurrent()
        assertEquals(listOf<StreamState>(StreamState.Live(5_000)), callbacks.states)
        assertEquals(1, media.keyFrameRequests)
        assertEquals(0, rate.reconnects)
        session.audio(21_333)
        runCurrent()
        assertEquals(0, Frames.pid(transport.sent[0])) // PAT
        assertTrue(transport.sent.size >= 2)
        assertEquals(1, session.queue.droppedFrames)
    }

    @Test
    fun `reconnect resends tables, asks for a keyframe, tells the rate controller and keeps the live time`() = runTest {
        val session = session(audioOnly)
        session.frameSink.onFrame(Frames.audioConfig())
        session.start(media)
        runCurrent()
        clock.advanceMs(60_000)
        elapsedMs += 60_000

        val before = transport.sent.size
        transport.failNextSend = StreamError.ConnectionLost
        session.audio(0)
        runCurrent()
        assertEquals(
            listOf(
                StreamState.Live(5_000),
                StreamState.Reconnecting(1, 0, StreamError.ConnectionLost),
                StreamState.Live(5_000),
            ),
            callbacks.states,
        )
        assertEquals(2, media.keyFrameRequests)
        assertEquals(1, rate.reconnects)
        assertEquals(2, transport.connectCalls)

        // Nothing of the frame that hit the dead link got out; the new connection starts with PAT.
        assertEquals(before + 1, transport.sent.size)
        assertEquals(0, Frames.pid(transport.sent[before]))
        session.audio(21_333)
        runCurrent()
        assertTrue(transport.sent.size > before + 1)
    }

    @Test
    fun `during an outage frames are dropped and counted, and the backoff is published`() = runTest {
        transport.connectScript += listOf(StreamError.ConnectionTimeout, StreamError.ConnectionTimeout)
        val session = session(audioOnly)
        session.frameSink.onFrame(Frames.audioConfig())
        session.start(media)
        runCurrent()
        assertEquals(StreamState.Reconnecting(1, 1_000, StreamError.ConnectionTimeout), callbacks.states.last())
        repeat(5) { session.audio(it * 21_333L) }
        assertEquals(0, session.queue.queuedChunks)

        advanceTimeBy(1_001)
        assertEquals(StreamState.Reconnecting(2, 2_000, StreamError.ConnectionTimeout), callbacks.states.last())
        assertEquals(5, callbacks.stats.last().droppedFrames)
        assertEquals(0L, callbacks.stats.last().durationMs)
        // Not connected: nobody may ask the transport for statistics.
        assertEquals(0, transport.statsCalls)

        advanceTimeBy(2_001)
        assertEquals(StreamState.Live(5_000), callbacks.states.last())
    }

    @Test
    fun `a non-recoverable link error is fatal`() = runTest {
        transport.connectScript += StreamError.WrongPassphrase
        session(audioOnly).start(media)
        runCurrent()
        assertEquals(listOf<StreamError>(StreamError.WrongPassphrase), callbacks.fatal)
        assertTrue(callbacks.states.isEmpty())
    }

    @Test
    fun `ticker reads transport stats once a second and applies bitrate changes`() = runTest {
        val session = session(video)
        session.start(media)
        runCurrent()
        transport.statsValue = SrtStats(rttMs = 35.0, packetsRetransmitted = 4)
        rate.lastLossPercent = 2.5f
        media.counters = MediaCounters(videoFrames = 30, videoBytes = 500_000, audioBytes = 16_000)
        clock.advanceMs(1_000)
        advanceTimeBy(1_001)
        assertEquals(1, transport.statsCalls)
        assertEquals(1, rate.updates)
        assertTrue(media.bitrates.isEmpty())
        with(callbacks.stats.single()) {
            assertEquals(4_000_000, videoBitrateBps)
            assertEquals(4_000_000, videoTargetBitrateBps)
            assertEquals(128_000, audioBitrateBps)
            assertEquals(30f, fps, 0.01f)
            assertEquals(35.0, rttMs, 0.0)
            assertEquals(2.5f, packetLossPercent, 0f)
            assertEquals(4, retransmittedPackets)
        }

        rate.next = 3_000_000
        recording = true
        elapsedMs += 2_000
        clock.advanceMs(1_000)
        advanceTimeBy(1_000)
        assertEquals(listOf(3_000_000), media.bitrates)
        assertEquals(listOf<StreamEvent>(StreamEvent.BitrateAdapted(3_000_000, lowered = true)), callbacks.events)
        assertEquals(3_000_000, callbacks.stats.last().videoTargetBitrateBps)
        assertEquals(2_000L, callbacks.stats.last().durationMs)
        assertTrue(callbacks.stats.last().isRecording)

        // Same answer again: the encoder is not touched and nothing is announced.
        clock.advanceMs(1_000)
        advanceTimeBy(1_000)
        assertEquals(3, transport.statsCalls)
        assertEquals(1, media.bitrates.size)
        assertEquals(1, callbacks.events.size)

        // Small raises follow quickly: applied, but not each one announced.
        rate.next = 3_150_000
        clock.advanceMs(1_000)
        advanceTimeBy(1_000)
        rate.next = 3_300_000
        clock.advanceMs(1_000)
        advanceTimeBy(1_000)
        assertEquals(listOf(3_000_000, 3_150_000, 3_300_000), media.bitrates)
        assertEquals(
            listOf<StreamEvent>(StreamEvent.BitrateAdapted(3_000_000, true), StreamEvent.BitrateAdapted(3_150_000, false)),
            callbacks.events,
        )
    }

    @Test
    fun `bitrate is left alone with adaptation off, in audio-only mode, and when the encoder refuses`() = runTest {
        rate.next = 2_000_000
        val off = session(video.copy(adaptiveBitrate = false))
        off.start(media)
        advanceTimeBy(1_001)
        assertEquals(1, rate.updates)
        assertTrue(media.bitrates.isEmpty())
        off.stop()

        val audio = session(audioOnly)
        audio.start(media)
        advanceTimeBy(1_001)
        assertTrue(media.bitrates.isEmpty())
        assertEquals(0, callbacks.stats.last().videoTargetBitrateBps)
        audio.stop()

        media.appliedBitrate = 0
        val refused = session(video)
        refused.start(media)
        advanceTimeBy(1_001)
        assertEquals(listOf(2_000_000), media.bitrates)
        assertTrue(callbacks.events.isEmpty())
        assertEquals(4_000_000, callbacks.stats.last().videoTargetBitrateBps)
    }

    @Test
    fun `stop returns although a send is stuck in the transport`() = runTest {
        val session = session(audioOnly)
        session.frameSink.onFrame(Frames.audioConfig())
        session.start(media)
        runCurrent()
        transport.blockSends = true
        session.audio(0)
        runCurrent()
        assertTrue(transport.isSendBlocked)

        session.stop()
        assertFalse(transport.isSendBlocked)
        assertEquals(1, transport.closeCalls)
        val ticks = callbacks.stats.size
        advanceTimeBy(5_000)
        assertEquals(ticks, callbacks.stats.size)
        assertEquals(1, transport.connectCalls)
    }

    @Test
    fun `stop while connecting cancels the attempt`() = runTest {
        transport.connectScript += ScriptedTransport.HANG
        val session = session(audioOnly)
        session.start(media)
        runCurrent()
        session.stop()
        advanceTimeBy(60_000)
        assertEquals(1, transport.connectCalls)
        assertTrue(callbacks.states.isEmpty())
        assertTrue(callbacks.fatal.isEmpty())
    }

    @Test
    fun `video waits for a keyframe after connecting and a queue overflow asks for one`() = runTest {
        val session = session(video)
        session.frameSink.onFrame(Frames.videoConfig())
        session.frameSink.onFrame(Frames.audioConfig())
        session.start(media)
        runCurrent()
        session.frameSink.onFrame(Frames.video(0, key = false))
        assertEquals(1, session.queue.droppedFrames)
        session.frameSink.onFrame(Frames.video(33_333, key = true))
        runCurrent()
        assertTrue(transport.sent.sumOf { it.size } > 600)

        // The sender stalls; two seconds later the queue gives up on what it holds.
        transport.blockSends = true
        session.frameSink.onFrame(Frames.video(66_666, key = false))
        runCurrent()
        session.frameSink.onFrame(Frames.video(100_000, key = false))
        clock.advanceMs(2_000)
        val requestsBefore = media.keyFrameRequests
        session.frameSink.onFrame(Frames.video(133_333, key = false))
        runCurrent()
        assertEquals(1, session.queue.overflows)
        assertEquals(requestsBefore + 1, media.keyFrameRequests)
        session.stop()
    }

    @Test
    fun `a recorder attached mid-stream gets the cached configs, a keyframe request and then every frame`() = runTest {
        val session = session(video)
        session.frameSink.onFrame(Frames.videoConfig())
        session.frameSink.onFrame(Frames.audioConfig())
        session.start(media)
        runCurrent()
        session.frameSink.onFrame(Frames.audio(0))

        val recorder = FakeRecorder()
        val requestsBefore = media.keyFrameRequests
        session.attachRecorder(recorder)
        assertEquals(listOf(TrackType.VIDEO, TrackType.AUDIO), recorder.frames.map { it.track })
        assertTrue(recorder.frames.all { it.isConfig })
        assertEquals(requestsBefore + 1, media.keyFrameRequests)

        session.frameSink.onFrame(Frames.video(33_333, key = true))
        session.frameSink.onFrame(Frames.audio(21_333))
        assertEquals(4, recorder.frames.size)
        // The recorder's copy is taken before the muxer reads the buffer and leaves it intact.
        assertEquals(600, recorder.frames[2].data.remaining())

        session.detachRecorder()
        session.frameSink.onFrame(Frames.audio(42_666))
        assertEquals(4, recorder.frames.size)
    }
}
