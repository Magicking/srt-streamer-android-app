package app.srtstreamer.streaming

import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.transport.srt.BackoffPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkSupervisorTest {
    private val clock = FakeClock()
    private val transport = ScriptedTransport()
    private val queue = SendQueue(hasVideo = false, clock = clock, maxBytes = 1 shl 20)
    private val log = ArrayList<String>()
    private var thrown: Throwable? = null

    private val listener = object : LinkSupervisor.Listener {
        override fun onConnected(reconnected: Boolean) {
            log += "connected($reconnected)"
        }

        override fun onRetryScheduled(attempt: Int, delayMs: Long, cause: StreamError) {
            log += "retry($attempt,$delayMs,${cause::class.simpleName})"
        }
    }

    private val supervisor = LinkSupervisor(
        transport, SrtSettings(host = "h"), queue,
        BackoffPolicy(baseDelayMs = 1_000, jitterRatio = 0.0), clock, listener,
    )

    private fun TestScope.launchSupervisor(): Job = backgroundScope.launch {
        try {
            supervisor.run()
        } catch (e: TransportException) {
            thrown = e
        }
    }

    private fun offerFrame() {
        queue.beginFrame(TrackType.AUDIO, true)
        queue.onChunk(ByteArray(188), 0, 188)
        queue.endFrame()
    }

    @Test
    fun `connects, opens the queue and pumps chunks`() = runTest {
        launchSupervisor()
        runCurrent()
        assertEquals(listOf("connected(false)"), log)
        offerFrame()
        offerFrame()
        runCurrent()
        assertEquals(2, transport.sent.size)
    }

    @Test
    fun `recoverable connect failures back off exponentially`() = runTest {
        transport.connectScript += listOf(StreamError.ConnectionTimeout, StreamError.HostUnreachable("h", 1), StreamError.ConnectionTimeout)
        launchSupervisor()
        runCurrent()
        assertEquals(listOf("retry(1,1000,ConnectionTimeout)"), log)
        advanceTimeBy(999)
        assertEquals(1, transport.connectCalls)
        advanceTimeBy(2)
        assertEquals("retry(2,2000,HostUnreachable)", log.last())
        advanceTimeBy(2_001)
        assertEquals("retry(3,4000,ConnectionTimeout)", log.last())
        advanceTimeBy(4_001)
        assertEquals("connected(false)", log.last())
        assertEquals(4, transport.connectCalls)
    }

    @Test
    fun `a non-recoverable connect failure ends the loop without a retry`() = runTest {
        transport.connectScript += StreamError.WrongPassphrase
        launchSupervisor()
        runCurrent()
        assertEquals(StreamError.WrongPassphrase, (thrown as TransportException).error)
        assertTrue(log.isEmpty())
    }

    @Test
    fun `a failed send on a stable link reconnects at once and drops frames meanwhile`() = runTest {
        launchSupervisor()
        runCurrent()
        clock.advanceMs(60_000)
        transport.connectScript += ScriptedTransport.HANG
        transport.failNextSend = StreamError.ConnectionLost
        offerFrame()
        runCurrent()
        assertEquals("retry(1,0,ConnectionLost)", log.last())
        assertEquals(2, transport.connectCalls)
        // The reconnect is in flight: frames are counted as dropped, not queued.
        offerFrame()
        assertEquals(0, queue.queuedChunks)
        assertEquals(1, queue.droppedFrames)
    }

    @Test
    fun `reconnect is reported as such and sending resumes`() = runTest {
        launchSupervisor()
        runCurrent()
        clock.advanceMs(60_000)
        transport.failNextSend = StreamError.ConnectionLost
        offerFrame()
        runCurrent()
        assertEquals(listOf("connected(false)", "retry(1,0,ConnectionLost)", "connected(true)"), log)
        offerFrame()
        runCurrent()
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun `a link that dies young does not reset the backoff`() = runTest {
        transport.connectScript += StreamError.ConnectionTimeout
        launchSupervisor()
        advanceTimeBy(1_001)
        assertEquals("connected(false)", log.last())
        clock.advanceMs(2_000) // Up for two seconds only.
        transport.failNextSend = StreamError.ConnectionLost
        offerFrame()
        runCurrent()
        assertEquals("retry(1,2000,ConnectionLost)", log.last())
        assertEquals(2, transport.connectCalls)
        advanceTimeBy(2_001)
        assertEquals("connected(true)", log.last())
    }

    @Test
    fun `retryNow cuts the backoff wait short`() = runTest {
        transport.connectScript += StreamError.ConnectionTimeout
        launchSupervisor()
        runCurrent()
        assertEquals(1, transport.connectCalls)
        supervisor.retryNow()
        runCurrent()
        assertEquals(2, transport.connectCalls)
        assertEquals("connected(false)", log.last())
    }

    @Test
    fun `a retry signal from before the wait does not skip it`() = runTest {
        supervisor.retryNow()
        transport.connectScript += StreamError.ConnectionTimeout
        launchSupervisor()
        runCurrent()
        assertEquals(1, transport.connectCalls)
        advanceTimeBy(1_001)
        assertEquals(2, transport.connectCalls)
    }

    @Test
    fun `a non-recoverable send failure is thrown`() = runTest {
        launchSupervisor()
        runCurrent()
        transport.failNextSend = StreamError.ConnectionRejected
        offerFrame()
        runCurrent()
        assertEquals(StreamError.ConnectionRejected, (thrown as TransportException).error)
        assertEquals(1, transport.connectCalls)
    }
}
