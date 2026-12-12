package app.srtstreamer.recording

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.TrackType
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameQueueTest {
    private fun drain(q: FrameQueue) = generateSequence { q.poll() }.toList()

    @Test fun `copies the buffer and leaves its position alone`() {
        val q = FrameQueue(10, 1000)
        val backing = bytes(9, 9, 1, 2, 3, 9)
        val buf = ByteBuffer.wrap(backing, 2, 3)
        assertTrue(q.offer(EncodedFrame(TrackType.AUDIO, buf, 42)))
        assertEquals(3, buf.remaining())
        backing.fill(0) // encoder reuses the buffer after the call
        val f = q.poll()!!
        assertArrayEquals(bytes(1, 2, 3), f.data)
        assertEquals(42, f.ptsUs)
    }

    @Test fun `works with direct buffers`() {
        val q = FrameQueue(10, 1000)
        val buf = ByteBuffer.allocateDirect(4).put(bytes(1, 2, 3, 4)).apply { flip() }
        assertTrue(q.offer(EncodedFrame(TrackType.VIDEO, buf, 0, isKeyFrame = true)))
        assertArrayEquals(bytes(1, 2, 3, 4), q.poll()!!.data)
    }

    @Test fun `overflow drops video until the next keyframe`() {
        val q = FrameQueue(maxFrames = 3, maxBytes = 1000)
        assertTrue(q.offer(key(0).encoded()))
        assertTrue(q.offer(delta(1).encoded()))
        assertTrue(q.offer(delta(2).encoded()))
        assertFalse(q.offer(delta(3).encoded())) // full
        assertEquals(3, drain(q).size) // storage caught up
        assertFalse(q.offer(delta(4).encoded())) // room again, but its reference frame is gone
        assertFalse(q.offer(delta(5).encoded()))
        assertTrue(q.offer(key(6).encoded()))
        assertTrue(q.offer(delta(7).encoded()))
        assertEquals(listOf(6L, 7L), drain(q).map { it.ptsUs })
        assertEquals(3, q.droppedVideoFrames)
        assertEquals(0, q.droppedAudioFrames)
    }

    @Test fun `a keyframe that does not fit is dropped and the wait continues`() {
        val q = FrameQueue(maxFrames = 1, maxBytes = 1000)
        assertTrue(q.offer(key(0).encoded()))
        assertFalse(q.offer(key(1).encoded()))
        q.poll()
        assertFalse(q.offer(delta(2).encoded()))
        assertTrue(q.offer(key(3).encoded()))
        assertEquals(2, q.droppedVideoFrames)
    }

    @Test fun `byte limit applies as well as frame limit`() {
        val q = FrameQueue(maxFrames = 100, maxBytes = 12)
        assertTrue(q.offer(key(0, ByteArray(8)).encoded()))
        assertFalse(q.offer(delta(1, ByteArray(8)).encoded()))
        assertEquals(1, q.droppedVideoFrames)
    }

    @Test fun `audio overflow drops only that frame and does not disturb video`() {
        val q = FrameQueue(maxFrames = 2, maxBytes = 1000)
        assertTrue(q.offer(key(0).encoded()))
        assertTrue(q.offer(audio(0).encoded()))
        assertFalse(q.offer(audio(1).encoded()))
        q.poll()
        assertTrue(q.offer(delta(2).encoded()))
        q.poll()
        assertTrue(q.offer(audio(3).encoded()))
        assertEquals(1, q.droppedAudioFrames)
        assertEquals(0, q.droppedVideoFrames)
    }

    @Test fun `audio keeps flowing while video waits for a keyframe`() {
        val q = FrameQueue(maxFrames = 1, maxBytes = 1000)
        assertTrue(q.offer(key(0).encoded()))
        assertFalse(q.offer(delta(1).encoded()))
        q.poll()
        assertTrue(q.offer(audio(2).encoded()))
    }

    @Test fun `config frames are accepted even when full`() {
        val q = FrameQueue(maxFrames = 1, maxBytes = 1000)
        assertTrue(q.offer(key(0).encoded()))
        assertTrue(q.offer(videoConfig().encoded()))
        assertTrue(q.offer(audioConfig().encoded()))
        assertEquals(3, q.size)
        assertEquals(0, q.droppedVideoFrames)
    }

    @Test fun `closed queue rejects without counting and still drains`() {
        val q = FrameQueue(10, 1000)
        q.offer(key(0).encoded())
        q.close()
        assertFalse(q.offer(delta(1).encoded()))
        assertEquals(0, q.droppedVideoFrames)
        assertEquals(0L, q.take()!!.ptsUs)
        assertNull(q.take())
    }

    @Test fun `close can discard what is pending`() {
        val q = FrameQueue(10, 1000)
        q.offer(key(0).encoded())
        q.close(discardPending = true)
        assertNull(q.take())
    }

    @Test(timeout = 5000) fun `take blocks until a frame or close arrives`() {
        val q = FrameQueue(10, 1000)
        val got = ArrayList<Long?>()
        val t = thread {
            got += q.take()?.ptsUs
            got += q.take()?.ptsUs
        }
        Thread.sleep(50)
        q.offer(audio(7).encoded())
        Thread.sleep(50)
        q.close()
        t.join()
        assertEquals(listOf(7L, null), got)
    }
}
