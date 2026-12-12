package app.srtstreamer.streaming

import app.srtstreamer.core.model.TrackType
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SendQueueTest {
    private val clock = FakeClock()
    private var overflowCalls = 0

    private fun queue(hasVideo: Boolean = true, maxBytes: Int = 10 * 188) =
        SendQueue(hasVideo, clock, maxBytes, maxAgeNs = 1_000_000_000L, onOverflow = { overflowCalls++ })

    private fun SendQueue.frame(track: TrackType, key: Boolean, chunks: Int = 1, fill: Byte = 1): Boolean {
        val admitted = beginFrame(track, key)
        if (admitted) repeat(chunks) { onChunk(ByteArray(188) { fill }, 0, 188) }
        endFrame()
        return admitted
    }

    @Test
    fun `frames are dropped and counted while the link is down`() {
        val q = queue()
        assertFalse(q.frame(TrackType.AUDIO, true))
        assertFalse(q.frame(TrackType.VIDEO, true))
        // A chunk the muxer produces anyway is not queued either.
        q.onChunk(ByteArray(188), 0, 188)
        // Only video counts as a dropped frame; the audio frame was refused but not counted.
        assertEquals(1, q.droppedFrames)
        assertEquals(0, q.queuedChunks)
    }

    @Test
    fun `after open audio flows at once and video starts at a keyframe`() {
        val q = queue()
        q.open()
        assertTrue(q.frame(TrackType.AUDIO, true))
        assertFalse(q.frame(TrackType.VIDEO, false))
        assertTrue(q.frame(TrackType.VIDEO, true))
        assertTrue(q.frame(TrackType.VIDEO, false))
        assertEquals(1, q.droppedFrames)
        assertEquals(3, q.queuedChunks)
    }

    @Test
    fun `chunks are copied because the muxer reuses its buffer`() = runTest {
        val q = queue(hasVideo = false)
        q.open()
        val buffer = ByteArray(1316) { 7 }
        q.beginFrame(TrackType.AUDIO, true)
        q.onChunk(buffer, 188, 376)
        q.endFrame()
        buffer.fill(9)
        val chunk = q.take()
        assertEquals(376, chunk.length)
        assertTrue(chunk.data.take(376).all { it == 7.toByte() })
    }

    @Test
    fun `byte bound flushes the whole queue, requests a keyframe and holds video until it`() {
        val q = queue(maxBytes = 4 * 188)
        q.open()
        q.frame(TrackType.VIDEO, true, chunks = 3)
        q.frame(TrackType.AUDIO, true, chunks = 1)
        // An admitted frame is queued whole even when that passes the bound.
        assertTrue(q.frame(TrackType.VIDEO, false, chunks = 3))
        assertEquals(7 * 188, q.queuedBytes)
        assertEquals(0, overflowCalls)

        // The next frame finds the queue over the bound: all three queued frames go.
        assertFalse(q.frame(TrackType.VIDEO, false))
        assertEquals(1, overflowCalls)
        assertEquals(1, q.overflows)
        assertEquals(0, q.queuedChunks)
        // Two queued video frames flushed plus the refused one; the flushed audio frame is not counted.
        assertEquals(2 + 1L, q.droppedFrames)

        assertTrue(q.frame(TrackType.AUDIO, true))
        assertFalse(q.frame(TrackType.VIDEO, false))
        assertTrue(q.frame(TrackType.VIDEO, true))
        assertEquals(1, overflowCalls)
    }

    @Test
    fun `age bound flushes when the sender has stalled`() {
        val q = queue(hasVideo = false)
        q.open()
        q.frame(TrackType.AUDIO, true)
        clock.advanceMs(900)
        q.frame(TrackType.AUDIO, true)
        assertEquals(2, q.queuedChunks)
        clock.advanceMs(200) // The oldest chunk is now 1.1 s old.
        assertTrue(q.frame(TrackType.AUDIO, true))
        assertEquals(1, q.queuedChunks)
        assertEquals(2, q.droppedFrames)
        assertEquals(1, overflowCalls)
    }

    @Test
    fun `a consumer that keeps up never triggers the bounds`() = runTest {
        val q = queue(hasVideo = false, maxBytes = 2 * 188)
        q.open()
        repeat(50) {
            q.frame(TrackType.AUDIO, true)
            q.recycle(q.take())
            clock.advanceMs(100)
        }
        assertEquals(0, q.overflows)
        assertEquals(0, q.droppedFrames)
    }

    @Test
    fun `tables outside a frame pass only while open`() {
        val q = queue()
        q.onChunk(ByteArray(376), 0, 376)
        assertEquals(0, q.queuedChunks)
        q.open()
        q.onChunk(ByteArray(376), 0, 376)
        assertEquals(1, q.queuedChunks)
    }

    @Test
    fun `close discards what is queued and counts its frames`() {
        val q = queue(hasVideo = false)
        q.open()
        q.frame(TrackType.AUDIO, true, chunks = 2)
        q.frame(TrackType.AUDIO, true, chunks = 2)
        q.close()
        assertEquals(0, q.queuedBytes)
        assertEquals(2, q.droppedFrames)
    }

    @Test
    fun `take suspends until a chunk arrives and recycled chunks are reused`() = runTest {
        val q = queue(hasVideo = false)
        q.open()
        val taken = ArrayList<TsChunk>()
        val consumer = launch { while (true) taken += q.take() }
        runCurrent()
        assertEquals(0, taken.size)
        q.frame(TrackType.AUDIO, true)
        runCurrent()
        assertEquals(1, taken.size)
        q.recycle(taken[0])
        q.frame(TrackType.AUDIO, true)
        runCurrent()
        assertSame(taken[0], taken[1])
        consumer.cancel()
    }

    @Test
    fun `capacity is about two seconds of stream with a floor`() {
        assertEquals(256 * 1024, SendQueue.maxBytesFor(0, 128_000))
        assertEquals(1_135_200, SendQueue.maxBytesFor(4_000_000, 128_000))
    }
}
