package app.srtstreamer.media.encoder

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPtsQueueTest {
    @Test
    fun emptyQueue() {
        val q = AudioPtsQueue()
        assertEquals(0, q.size)
        assertEquals(AudioPtsQueue.EMPTY, q.poll())
    }

    @Test
    fun firstInFirstOut() {
        val q = AudioPtsQueue(4)
        q.push(10)
        q.push(20)
        q.push(30)
        assertEquals(3, q.size)
        assertEquals(10L, q.poll())
        assertEquals(20L, q.poll())
        q.push(40)
        q.push(50)
        q.push(60)
        assertEquals(30L, q.poll())
        assertEquals(40L, q.poll())
        assertEquals(50L, q.poll())
        assertEquals(60L, q.poll())
        assertEquals(AudioPtsQueue.EMPTY, q.poll())
    }

    @Test
    fun overflowDropsTheOldest() {
        val q = AudioPtsQueue(3)
        for (v in 1L..5L) q.push(v)
        assertEquals(3, q.size)
        assertEquals(3L, q.poll())
        assertEquals(4L, q.poll())
        assertEquals(5L, q.poll())
    }

    @Test
    fun removeNewestTakesBackTheLastPush() {
        val q = AudioPtsQueue(4)
        q.push(1)
        q.push(2)
        q.removeNewest()
        q.push(3)
        assertEquals(1L, q.poll())
        assertEquals(3L, q.poll())
        q.removeNewest() // nothing to remove
        assertEquals(0, q.size)
    }

    @Test
    fun clearEmpties() {
        val q = AudioPtsQueue(4)
        q.push(1)
        q.push(2)
        q.clear()
        assertEquals(0, q.size)
        q.push(7)
        assertEquals(7L, q.poll())
    }

    @Test
    fun wrapsAroundManyTimes() {
        val q = AudioPtsQueue(5)
        var next = 0L
        var expected = 0L
        repeat(1000) {
            q.push(next++)
            q.push(next++)
            assertEquals(expected++, q.poll())
            assertEquals(expected++, q.poll())
        }
        assertEquals(0, q.size)
    }
}
