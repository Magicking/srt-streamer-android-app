package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.model.TransportState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectTest {
    private val settings = SrtSettings(host = "example.test", port = 9000)
    private val unreachable = StreamError.HostUnreachable("example.test", 9000)

    private fun policy() = BackoffPolicy(random = { 0.5 })

    @Test
    fun `connects at once without reporting anything`() = runTest {
        val transport = FakeTransport()
        val reports = mutableListOf<ReconnectAttempt>()

        connectWithRetry(transport, settings, policy()) { reports += it }

        assertEquals(1, transport.connectCalls)
        assertTrue(reports.isEmpty())
        assertEquals(0L, currentTime)
    }

    @Test
    fun `recovers after three failures and reports each one`() = runTest {
        val transport = FakeTransport(
            listOf(unreachable, StreamError.ConnectionTimeout, StreamError.ConnectionLost),
        )
        val policy = policy()
        val reports = mutableListOf<ReconnectAttempt>()

        connectWithRetry(transport, settings, policy) { reports += it }

        assertEquals(
            listOf(
                ReconnectAttempt(1, 1_000, unreachable),
                ReconnectAttempt(2, 2_000, StreamError.ConnectionTimeout),
                ReconnectAttempt(3, 4_000, StreamError.ConnectionLost),
            ),
            reports,
        )
        assertEquals(4, transport.connectCalls)
        assertEquals(7_000L, currentTime)
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
        assertEquals("policy is reset by the successful connection", 0, policy.attempt)
    }

    @Test
    fun `waits the reported delay before the next attempt`() = runTest {
        val transport = FakeTransport(listOf(unreachable, unreachable))
        val job = launch { connectWithRetry(transport, settings, policy()) }

        runCurrent()
        assertEquals(1, transport.connectCalls)
        advanceTimeBy(999)
        runCurrent()
        assertEquals(1, transport.connectCalls)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, transport.connectCalls)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(3, transport.connectCalls)
        assertTrue(job.isCompleted)
    }

    @Test
    fun `gives up at once on a non-recoverable error`() = runTest {
        val transport = FakeTransport(listOf(unreachable, StreamError.WrongPassphrase, unreachable))
        val reports = mutableListOf<ReconnectAttempt>()

        try {
            connectWithRetry(transport, settings, policy()) { reports += it }
            fail("expected TransportException")
        } catch (e: TransportException) {
            assertSame(StreamError.WrongPassphrase, e.error)
        }

        assertEquals(2, transport.connectCalls)
        assertEquals(listOf(ReconnectAttempt(1, 1_000, unreachable)), reports)
        assertEquals("no delay after the fatal error", 1_000L, currentTime)
    }

    @Test
    fun `rejected connection is not retried`() = runTest {
        val transport = FakeTransport(listOf(StreamError.ConnectionRejected))
        try {
            connectWithRetry(transport, settings, policy())
            fail("expected TransportException")
        } catch (e: TransportException) {
            assertSame(StreamError.ConnectionRejected, e.error)
        }
        assertEquals(1, transport.connectCalls)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `cancellation during the backoff delay stops retrying`() = runTest {
        val transport = FakeTransport(List(10) { unreachable })
        val reports = mutableListOf<ReconnectAttempt>()
        val job = launch { connectWithRetry(transport, settings, policy()) { reports += it } }

        advanceTimeBy(1_500) // first failure at 0, second at 1 s, now waiting out the 2 s delay
        runCurrent()
        assertEquals(2, transport.connectCalls)
        job.cancel()
        advanceTimeBy(60_000)
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(2, transport.connectCalls)
        assertEquals(2, reports.size)
    }

    @Test
    fun `cancellation during a pending connect propagates`() = runTest {
        val transport = FakeTransport(listOf(null))
        val job = launch { connectWithRetry(transport, settings, policy()) }

        runCurrent()
        assertEquals(TransportState.CONNECTING, transport.connectionState.value)
        job.cancel()
        runCurrent()

        assertTrue(job.isCancelled)
        assertEquals(1, transport.connectCalls)
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
    }

    @Test
    fun `backoff continues across calls until a connection succeeds`() = runTest {
        val policy = policy()
        val reports = mutableListOf<ReconnectAttempt>()
        val failing = FakeTransport(listOf(unreachable, StreamError.ConnectionRejected))
        try {
            connectWithRetry(failing, settings, policy) { reports += it }
            fail("expected TransportException")
        } catch (_: TransportException) {
        }
        assertFalse(policy.attempt == 0)

        connectWithRetry(FakeTransport(listOf(unreachable)), settings, policy) { reports += it }

        assertEquals(listOf(1, 2), reports.map { it.attempt })
        assertEquals(listOf(1_000L, 2_000L), reports.map { it.nextRetryInMs })
        assertEquals(0, policy.attempt)
    }
}
