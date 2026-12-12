package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.model.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Drives [SrtTransport] through a fake socket seam on real threads; no native code involved. */
class SrtTransportTest {

    private class FakeSocket : SrtSocketSeam {
        val options = CopyOnWriteArrayList<SrtOption>()
        val sent = CopyOnWriteArrayList<ByteArray>()
        @Volatile var connectedTo: InetSocketAddress? = null
        @Volatile var boundTo: InetSocketAddress? = null
        @Volatile var connectFailure: SrtFailure? = null
        @Volatile var sendFailure: SrtFailure? = null
        @Volatile var blockUntilClosed = false
        @Volatile var badKey = false
        @Volatile var peer: FakeSocket? = null
        val blocked = CountDownLatch(1)
        val closed = CountDownLatch(1)

        val isClosed get() = closed.count == 0L

        fun awaitClosed() = assertTrue("socket was not closed", closed.await(5, TimeUnit.SECONDS))

        private fun blockIfAsked(phase: SrtPhase) {
            if (!blockUntilClosed) return
            blocked.countDown()
            closed.await()
            throw SrtSocketException(SrtFailure(phase, SrtErrorCode.ECONNSETUP, message = "closed"))
        }

        override fun configure(options: List<SrtOption>) {
            this.options += options
        }

        override fun connect(remote: InetSocketAddress) {
            connectedTo = remote
            blockIfAsked(SrtPhase.CONNECT)
            connectFailure?.let { throw SrtSocketException(it) }
        }

        override fun bindAndListen(local: InetSocketAddress) {
            boundTo = local
        }

        override fun accept(): SrtSocketSeam {
            blockIfAsked(SrtPhase.ACCEPT)
            return checkNotNull(peer)
        }

        override fun rendezvous(local: InetSocketAddress, remote: InetSocketAddress) {
            boundTo = local
            connect(remote)
        }

        override fun keyExchangeFailed() = badKey

        override fun send(data: ByteArray, offset: Int, length: Int) {
            sendFailure?.let { throw SrtSocketException(it) }
            sent += data.copyOfRange(offset, offset + length)
        }

        override fun stats(): RawSrtStats? =
            if (isClosed) null else RawSrtStats(msRtt = 12.0, pktSentTotal = sent.size.toLong(), mbpsSendRate = 2.0)

        override fun close() = closed.countDown()
    }

    private val address: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 10))
    private val caller = SrtSettings(host = "example.test", port = 9000, streamId = "cam1")

    private val sockets = CopyOnWriteArrayList<FakeSocket>()
    private var prepare: (FakeSocket) -> Unit = {}

    private fun transport(resolve: (String) -> InetAddress = { address }) = SrtTransport(
        socketFactory = { FakeSocket().also(prepare).also { sockets += it } },
        ioDispatcher = Dispatchers.IO,
        resolveHost = resolve,
    )

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000) { block() } }

    private suspend fun connectError(transport: SrtTransport, settings: SrtSettings): StreamError =
        try {
            transport.connect(settings)
            fail("expected TransportException")
            throw AssertionError()
        } catch (e: TransportException) {
            e.error
        }

    @Test
    fun `caller configures, connects and reports state and stats`() = test {
        val transport = transport()
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
        assertNull(transport.stats())

        transport.connect(caller)

        val socket = sockets.single()
        assertEquals(caller.toSocketOptions(), socket.options.toList())
        assertEquals(InetSocketAddress(address, 9000), socket.connectedTo)
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)

        transport.send(ByteArray(1316) { 0x47 })
        val framed = ByteArray(400) { it.toByte() }
        transport.send(framed, offset = 12, length = 188)
        assertEquals(listOf(1316, 188), socket.sent.map { it.size })
        assertEquals(12.toByte(), socket.sent[1][0])

        val stats = assertNotNullAnd(transport.stats())
        assertEquals(12.0, stats.rttMs, 0.0)
        assertEquals(2L, stats.packetsSent)
        assertEquals(2_000_000L, stats.sendRateBps)
    }

    private fun <T : Any> assertNotNullAnd(value: T?): T {
        assertNotNull(value)
        return value!!
    }

    @Test
    fun `close is idempotent and safe in every state`() = test {
        val transport = transport()
        transport.close()
        transport.connect(caller)
        transport.close()
        transport.close()

        assertTrue(sockets.single().isClosed)
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
        assertNull(transport.stats())
        try {
            transport.send(ByteArray(188))
            fail("expected TransportException")
        } catch (e: TransportException) {
            assertSame(StreamError.ConnectionLost, e.error)
        }
    }

    @Test
    fun `transport can reconnect after close`() = test {
        val transport = transport()
        transport.connect(caller)
        transport.close()
        transport.connect(caller)

        assertEquals(2, sockets.size)
        assertTrue(sockets[0].isClosed)
        assertFalse(sockets[1].isClosed)
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
    }

    @Test
    fun `handshake timeout maps to ConnectionTimeout and closes the socket`() = test {
        prepare = { it.connectFailure = SrtFailure(SrtPhase.CONNECT, SrtErrorCode.ENOSERVER) }
        val transport = transport()

        assertSame(StreamError.ConnectionTimeout, connectError(transport, caller))

        sockets.single().awaitClosed()
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
    }

    @Test
    fun `passphrase rejection maps to WrongPassphrase`() = test {
        prepare = {
            it.connectFailure = SrtFailure(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ, SrtRejectReason.BADSECRET)
        }
        assertSame(StreamError.WrongPassphrase, connectError(transport(), caller.copy(passphrase = "0123456789")))
    }

    @Test
    fun `failed key exchange after connect maps to WrongPassphrase`() = test {
        prepare = { it.badKey = true }
        val transport = transport()

        assertSame(StreamError.WrongPassphrase, connectError(transport, caller.copy(passphrase = "0123456789")))

        sockets.single().awaitClosed()
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
    }

    @Test
    fun `key state is ignored when no passphrase is configured`() = test {
        prepare = { it.badKey = true }
        val transport = transport()
        transport.connect(caller)
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
    }

    @Test
    fun `unresolved host maps to HostUnreachable without opening a socket`() = test {
        val transport = transport(resolve = { throw UnknownHostException(it) })

        assertEquals(StreamError.HostUnreachable("example.test", 9000), connectError(transport, caller))

        assertTrue(sockets.isEmpty())
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
    }

    @Test
    fun `empty host maps to HostUnreachable`() = test {
        assertEquals(StreamError.HostUnreachable("", 9000), connectError(transport(), caller.copy(host = "")))
    }

    @Test
    fun `listener accepts one peer then stops listening`() = test {
        val peer = FakeSocket()
        prepare = { it.peer = peer }
        val transport = transport()

        transport.connect(SrtSettings(mode = SrtMode.LISTENER, port = 9100))

        val listener = sockets.single()
        assertEquals(9100, listener.boundTo?.port)
        assertTrue(listener.boundTo!!.address.isAnyLocalAddress)
        assertTrue(listener.isClosed)
        assertFalse(peer.isClosed)

        transport.send(ByteArray(188))
        assertEquals(1, peer.sent.size)
        transport.close()
        assertTrue(peer.isClosed)
    }

    @Test
    fun `rendezvous binds the same port locally and connects to the peer`() = test {
        val transport = transport()
        transport.connect(caller.copy(mode = SrtMode.RENDEZVOUS, port = 9200))

        val socket = sockets.single()
        assertEquals(9200, socket.boundTo?.port)
        assertTrue(socket.boundTo!!.address.isAnyLocalAddress)
        assertEquals(InetSocketAddress(address, 9200), socket.connectedTo)
        assertNull(socket.options.firstOrNull { it.key == SrtOptionKey.IPV6ONLY })
    }

    @Test
    fun `cancelling a pending accept closes the listener and unblocks it`() = test {
        prepare = { it.blockUntilClosed = true }
        val transport = transport()
        val job = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            transport.connect(SrtSettings(mode = SrtMode.LISTENER, port = 9100))
        }

        while (sockets.isEmpty()) Thread.sleep(5)
        val listener = sockets.single()
        assertTrue(listener.blocked.await(5, TimeUnit.SECONDS))
        assertEquals(TransportState.CONNECTING, transport.connectionState.value)

        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
        listener.awaitClosed()
    }

    @Test
    fun `cancelling a pending connect closes the socket`() = test {
        prepare = { it.blockUntilClosed = true }
        val transport = transport()
        val job = async(Dispatchers.Default) { transport.connect(caller) }

        while (sockets.isEmpty()) Thread.sleep(5)
        assertTrue(sockets.single().blocked.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()

        sockets.single().awaitClosed()
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)

        // The transport is reusable afterwards.
        prepare = {}
        transport.connect(caller)
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
    }

    @Test
    fun `close during a pending connect fails it with a non-recoverable error`() = test {
        prepare = { it.blockUntilClosed = true }
        val transport = transport()
        val pending = async(Dispatchers.Default) { connectError(transport, caller) }

        while (sockets.isEmpty()) Thread.sleep(5)
        assertTrue(sockets.single().blocked.await(5, TimeUnit.SECONDS))
        transport.close()

        val error = pending.await()
        assertTrue(error.toString(), error is StreamError.Unknown)
        assertFalse(error.recoverable)
        assertTrue(sockets.single().isClosed)
        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
    }

    @Test
    fun `a failed send drops the connection`() = test {
        val transport = transport()
        transport.connect(caller)
        val socket = sockets.single()
        socket.sendFailure = SrtFailure(SrtPhase.SEND, SrtErrorCode.ECONNLOST)

        try {
            transport.send(ByteArray(188))
            fail("expected TransportException")
        } catch (e: TransportException) {
            assertSame(StreamError.ConnectionLost, e.error)
        }

        assertEquals(TransportState.DISCONNECTED, transport.connectionState.value)
        assertTrue(socket.isClosed)
        assertNull(transport.stats())
        transport.close()
    }

    @Test
    fun `oversized payloads are refused before reaching the socket`() = test {
        val transport = transport()
        transport.connect(caller)
        try {
            transport.send(ByteArray(1317))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(sockets.single().sent.isEmpty())
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
    }

    @Test
    fun `works with the reconnect helper`() = test {
        var failures = 2
        prepare = {
            if (failures-- > 0) it.connectFailure = SrtFailure(SrtPhase.CONNECT, SrtErrorCode.ENOSERVER)
        }
        val transport = transport()
        val reports = mutableListOf<ReconnectAttempt>()
        val policy = BackoffPolicy(baseDelayMs = 1, maxDelayMs = 4, random = { 0.5 })

        connectWithRetry(transport, caller, policy) { reports += it }

        assertEquals(listOf(1, 2), reports.map { it.attempt })
        assertTrue(reports.all { it.cause == StreamError.ConnectionTimeout })
        assertEquals(TransportState.CONNECTED, transport.connectionState.value)
        assertEquals(3, sockets.size)
    }
}
