package app.srtstreamer.recording

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.TrackType
import java.io.IOException
import java.nio.ByteBuffer
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp4RecorderTest {
    private val events = CopyOnWriteArrayList<StreamEvent>()
    private val targets = CopyOnWriteArrayList<FakeTarget>()
    private val requested = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private var openError: Throwable? = null
    private var configureTarget: (FakeTarget) -> Unit = {}

    private val factory = RecordingTargetFactory { name, audioOnly ->
        requested += name to audioOnly
        openError?.let { throw it }
        FakeTarget(name).also(configureTarget).also { targets += it }
    }

    private fun recorder(maxFrames: Int = 1024) = Mp4Recorder(
        factory,
        onEvent = { events += it },
        nowMillis = { 1_797_097_501_000L }, // 2026-12-12 17:45:01 UTC
        zone = { ZoneOffset.UTC },
        maxQueuedFrames = maxFrames,
    )

    private val config = RecordingConfig(width = 1280, height = 720)
    private val name = "SRT_20261212_174501.mp4"

    private fun Mp4Recorder.feed(vararg frames: QueuedFrame) = frames.forEach { onFrame(it.encoded()) }

    private fun awaitIdle(r: Mp4Recorder) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (r.isRecording && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse(r.isRecording)
    }

    @Test(timeout = 10_000) fun `records and reports started then saved`() {
        val r = recorder()
        assertEquals(RecorderState.Idle, r.state.value)
        assertTrue(r.start(config))
        assertEquals(RecorderState.Recording(name), r.state.value)
        r.feed(videoConfig(), audioConfig(), delta(10), key(43), audio(50), delta(76))
        r.stopBlocking()
        assertEquals(RecorderState.Idle, r.state.value)
        assertEquals(listOf(StreamEvent.RecordingStarted(name), StreamEvent.RecordingSaved(name)), events)
        assertEquals(listOf(name to false), requested)
        val t = targets.single()
        assertEquals(listOf(0L, 33L), t.pts(t.videoTrack))
        assertEquals(listOf(7L), t.pts(t.audioTrack))
        assertEquals(true, t.closedKeep)
        assertEquals(RecordingStats(), r.stats)
    }

    @Test(timeout = 10_000) fun `suspending stop returns after the file is finalized`() = runBlocking {
        val r = recorder()
        r.start(config)
        r.feed(videoConfig(), audioConfig(), key(0))
        r.stop()
        assertEquals(StreamEvent.RecordingSaved(name), events.last())
        assertEquals(1, targets.single().closeCount)
    }

    @Test(timeout = 10_000) fun `audio-only session asks for an m4a`() {
        val r = recorder()
        r.start(RecordingConfig(hasVideo = false))
        r.feed(audioConfig(), audio(100), audio(121))
        r.stopBlocking()
        assertEquals(listOf("SRT_20261212_174501.m4a" to true), requested)
        assertEquals(StreamEvent.RecordingSaved("SRT_20261212_174501.m4a"), events.last())
        assertEquals(2, targets.single().samples.size)
    }

    @Test(timeout = 10_000) fun `start and stop are idempotent`() = runBlocking {
        val r = recorder()
        r.stop() // idle: nothing happens
        r.stopBlocking()
        assertTrue(events.isEmpty())
        assertTrue(r.start(config))
        assertFalse(r.start(config))
        r.feed(videoConfig(), audioConfig(), key(0))
        List(4) { async { r.stop() } }.awaitAll()
        r.stop()
        assertEquals(1, targets.size)
        assertEquals(1, targets.single().closeCount)
        assertEquals(1, events.count { it is StreamEvent.RecordingSaved })
    }

    @Test(timeout = 10_000) fun `can record again after stopping`() {
        val r = recorder()
        repeat(2) {
            assertTrue(r.start(config))
            r.feed(videoConfig(), audioConfig(), key(1000L * it))
            r.stopBlocking()
        }
        assertEquals(2, targets.size)
        assertEquals(2, events.count { it is StreamEvent.RecordingSaved })
        assertEquals(listOf(0L), targets[1].pts(0))
    }

    @Test(timeout = 10_000) fun `config with no track is refused`() {
        val r = recorder()
        assertFalse(r.start(RecordingConfig(hasVideo = false, hasAudio = false)))
        assertEquals(RecorderState.Idle, r.state.value)
        assertTrue(requested.isEmpty())
    }

    @Test(timeout = 10_000) fun `frames while idle are ignored`() {
        val r = recorder()
        r.feed(videoConfig(), key(0))
        assertTrue(targets.isEmpty())
        assertEquals(RecordingStats(), r.stats)
    }

    @Test(timeout = 10_000) fun `stop with nothing recorded reports failure and discards the file`() {
        val r = recorder()
        r.start(config)
        r.feed(videoConfig(), audioConfig(), delta(0))
        r.stopBlocking()
        assertEquals(StreamEvent.RecordingFailed(RecordingPipeline.NOTHING_RECORDED), events.last())
        assertEquals(false, targets.single().closedKeep)
    }

    @Test(timeout = 10_000) fun `file creation failure is reported and the recorder returns to idle`() {
        openError = IOException("no storage")
        val r = recorder()
        assertTrue(r.start(config))
        awaitIdle(r)
        r.stopBlocking()
        assertEquals(listOf<StreamEvent>(StreamEvent.RecordingFailed("no storage")), events)
        r.feed(key(0)) // must stay harmless
        openError = null
        assertTrue(r.start(config))
        r.stopBlocking()
    }

    @Test(timeout = 10_000) fun `write failure ends the recording on its own and later frames are harmless`() {
        configureTarget = { it.failOnWriteNumber = 2 }
        val r = recorder()
        r.start(config)
        r.feed(videoConfig(), audioConfig(), key(0), delta(33))
        awaitIdle(r)
        r.feed(delta(66), key(99))
        assertEquals(RecorderState.Idle, r.state.value)
        assertEquals(
            StreamEvent.RecordingFailed("disk error (partial recording kept as $name)"),
            events.last(),
        )
        assertEquals(1, targets.single().samples.size)
        assertEquals(1, targets.single().closeCount)
        r.stopBlocking() // no second event
        assertEquals(2, events.size)
    }

    @Test(timeout = 10_000) fun `onFrame never throws`() {
        val r = recorder()
        r.start(config)
        // A zero-length frame, and a buffer that is already exhausted.
        r.onFrame(EncodedFrame(TrackType.VIDEO, ByteBuffer.allocate(0), 0, isKeyFrame = true))
        r.onFrame(EncodedFrame(TrackType.AUDIO, ByteBuffer.allocate(4).apply { position(4) }, 0))
        r.onFrame(EncodedFrame(TrackType.VIDEO, ByteBuffer.wrap(bytes(1, 2, 3)), 0, isConfig = true))
        r.stopBlocking()
        assertTrue(events.last() is StreamEvent.RecordingFailed)
    }

    @Test(timeout = 20_000) fun `slow storage never blocks onFrame and drops whole groups of pictures`() {
        val gate = CountDownLatch(1)
        configureTarget = { it.writeGate = gate }
        val r = Mp4Recorder(factory, onEvent = { events += it }, maxQueuedFrames = 8)
        r.start(RecordingConfig(hasAudio = false, width = 1280, height = 720))
        r.feed(videoConfig())
        val started = System.nanoTime()
        // 10 GOPs of 30 frames against a writer that is stuck on its first write.
        for (i in 0 until 300) r.feed(if (i % 30 == 0) key(i * 33L) else delta(i * 33L))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("onFrame blocked for $elapsedMs ms", elapsedMs < 2000)
        assertTrue(r.stats.droppedVideoFrames > 250)
        gate.countDown()
        r.stopBlocking()
        val t = targets.single()
        assertTrue(t.samples.first().keyFrame)
        assertEquals(300L, t.samples.size + r.stats.droppedVideoFrames)
        // Every kept delta frame directly follows the frame before it: no gap inside a GOP.
        for ((a, b) in t.samples.zipWithNext()) if (!b.keyFrame) assertEquals(33L, b.ptsUs - a.ptsUs)
        assertTrue(events.last() is StreamEvent.RecordingSaved)
    }

    @Test(timeout = 10_000) fun `stop from the event callback does not deadlock`() {
        lateinit var r: Mp4Recorder
        val seen = CopyOnWriteArrayList<StreamEvent>()
        r = Mp4Recorder(factory, onEvent = { seen += it; if (it is StreamEvent.RecordingStarted) r.stopBlocking() })
        r.start(config)
        awaitIdle(r)
        assertTrue(seen.last() is StreamEvent.RecordingFailed) // stopped before anything was written
    }

    @Test(timeout = 20_000) fun `concurrent start, stop and frames from many threads stay consistent`() {
        val r = recorder()
        val feeders = List(2) { n ->
            thread {
                repeat(2000) { i ->
                    if (n == 0) r.feed(videoConfig(), key(i * 10L)) else r.feed(audioConfig(), audio(i * 10L))
                }
            }
        }
        val togglers = List(3) {
            thread {
                repeat(40) {
                    r.start(config)
                    Thread.sleep(1)
                    r.stopBlocking()
                }
            }
        }
        (feeders + togglers).forEach { it.join() }
        r.stopBlocking()
        awaitIdle(r)
        assertEquals(RecorderState.Idle, r.state.value)
        assertTrue(targets.all { it.closeCount == 1 })
        val started = events.count { it is StreamEvent.RecordingStarted }
        val ended = events.count { it is StreamEvent.RecordingSaved || it is StreamEvent.RecordingFailed }
        assertEquals(started, ended)
        assertEquals(targets.size, started)
    }
}
