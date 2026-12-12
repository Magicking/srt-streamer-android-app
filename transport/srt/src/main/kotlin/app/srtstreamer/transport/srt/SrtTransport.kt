package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.model.TransportState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * [StreamTransport] over SRT (libsrt through srtdroid's blocking socket API).
 *
 * Threading: no method blocks its caller. Connection setup runs on [ioDispatcher]; sends run one
 * at a time, in call order, on a single-threaded view of it. [stats] is a short native call made
 * on the calling thread.
 *
 * In listener mode [connect] waits for a peer for as long as it takes; cancel it to stop waiting.
 */
class SrtTransport internal constructor(
    private val socketFactory: SrtSocketFactory,
    private val ioDispatcher: CoroutineDispatcher,
    private val resolveHost: (String) -> InetAddress,
) : StreamTransport {

    constructor() : this(SrtSocketFactory { SrtdroidSocket() }, Dispatchers.IO, InetAddress::getByName)

    /** Sockets opened by one [connect] call, so that abandoning the call can close them all. */
    private class Attempt {
        val sockets = ArrayList<SrtSocketSeam>(2)
        var abandoned = false
    }

    private val lock = Any()
    private var attempt: Attempt? = null
    private var connected: SrtSocketSeam? = null
    private var connectedTo: SrtSettings = SrtSettings()

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val sendDispatcher = ioDispatcher.limitedParallelism(1)

    private val _connectionState = MutableStateFlow(TransportState.DISCONNECTED)
    override val connectionState: StateFlow<TransportState> = _connectionState.asStateFlow()

    /**
     * Opens the connection described by [settings], replacing any previous one.
     *
     * Throws [TransportException] on failure. Cancelling the caller closes the socket, which
     * unblocks the native connect or accept. If [close] is called meanwhile, this fails with a
     * non-recoverable [StreamError.Unknown].
     */
    override suspend fun connect(settings: SrtSettings) {
        val mine = Attempt()
        val stale = synchronized(lock) {
            val previous = detachLocked()
            attempt = mine
            _connectionState.value = TransportState.CONNECTING
            previous
        }
        closeInBackground(stale)

        val opening = scope.async { open(settings, mine) }
        val socket = try {
            opening.await()
        } catch (t: Throwable) {
            val callerCancelled = !currentCoroutineContext().isActive
            val closedByOwner = abandon(mine)
            throw when {
                // The caller was cancelled: report that even if the attempt had already failed, so
                // a retry loop above does not announce another attempt after a stop.
                callerCancelled ->
                    t as? CancellationException ?: CancellationException("connect cancelled").apply { initCause(t) }
                // The attempt was ended by close() or a newer connect(), not by this caller.
                closedByOwner || t is CancellationException -> closedDuringConnect(t)
                t is SrtSocketException ->
                    TransportException(mapSrtFailure(t.failure, settings.host, settings.port), t)
                else -> TransportException(StreamError.Unknown(t.toString()), t)
            }
        }

        val accepted = synchronized(lock) {
            if (mine.abandoned) {
                false
            } else {
                attempt = null
                connected = socket
                connectedTo = settings
                _connectionState.value = TransportState.CONNECTED
                true
            }
        }
        if (!accepted) {
            closeInBackground(listOf(socket))
            throw closedDuringConnect(null)
        }
    }

    /**
     * Sends one SRT message. Suspends while libsrt's send buffer is full. Any failure means the
     * link is gone: the socket is closed, the state drops to DISCONNECTED and
     * [StreamError.ConnectionLost] is thrown.
     *
     * A send that is blocked inside libsrt is not interrupted by cancellation alone; [close]
     * unblocks it.
     */
    override suspend fun send(packet: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= packet.size - length) {
            "offset $offset and length $length are outside an array of ${packet.size} bytes"
        }
        require(length <= StreamTransport.MAX_PAYLOAD_BYTES) {
            "payload of $length bytes exceeds ${StreamTransport.MAX_PAYLOAD_BYTES}"
        }
        if (length == 0) return
        withContext(sendDispatcher) {
            val socket = synchronized(lock) { connected }
                ?: throw TransportException(StreamError.ConnectionLost)
            try {
                socket.send(packet, offset, length)
            } catch (e: SrtSocketException) {
                val (host, port) = synchronized(lock) {
                    if (connected === socket) {
                        connected = null
                        _connectionState.value = TransportState.DISCONNECTED
                    }
                    connectedTo.host to connectedTo.port
                }
                socket.close()
                throw TransportException(mapSrtFailure(e.failure, host, port), e)
            }
        }
    }

    /**
     * Counters are totals since connect. The send rate covers the time since the previous call,
     * so there should be a single periodic caller.
     */
    override fun stats(): SrtStats? {
        val socket = synchronized(lock) { connected } ?: return null
        return socket.stats()?.toSrtStats()
    }

    override suspend fun close() {
        val sockets = synchronized(lock) { detachLocked() }
        if (sockets.isEmpty()) return
        withContext(NonCancellable + ioDispatcher) { sockets.forEach { it.close() } }
    }

    /** Blocking. Runs on [ioDispatcher]; every socket it creates is registered with [mine]. */
    private fun open(settings: SrtSettings, mine: Attempt): SrtSocketSeam {
        val options = settings.toSocketOptions()
        return when (settings.mode) {
            SrtMode.CALLER -> {
                val remote = resolve(settings)
                val socket = create(mine)
                socket.configure(options)
                socket.connect(remote)
                verifyKeyExchange(socket, settings)
                socket
            }
            SrtMode.RENDEZVOUS -> {
                val remote = resolve(settings)
                val ipv6 = remote.address is Inet6Address
                val socket = create(mine)
                // libsrt refuses to bind the IPv6 wildcard until IPV6ONLY is set explicitly.
                socket.configure(if (ipv6) options + SrtOption(SrtOptionKey.IPV6ONLY, 1) else options)
                socket.rendezvous(wildcard(ipv6, settings.port), remote)
                verifyKeyExchange(socket, settings)
                socket
            }
            SrtMode.LISTENER -> {
                val listener = create(mine)
                listener.configure(options)
                listener.bindAndListen(wildcard(ipv6 = false, settings.port))
                val peer = listener.accept()
                register(mine, peer)
                // One peer only: stop listening as soon as it is in.
                listener.close()
                synchronized(lock) { mine.sockets.remove(listener) }
                peer
            }
        }
    }

    private fun resolve(settings: SrtSettings): InetSocketAddress {
        val address = try {
            if (settings.host.isBlank()) throw IllegalArgumentException("empty host")
            resolveHost(settings.host)
        } catch (e: Exception) {
            throw SrtSocketException(SrtFailure(SrtPhase.RESOLVE, message = e.message), e)
        }
        return InetSocketAddress(address, settings.port)
    }

    private fun wildcard(ipv6: Boolean, port: Int) =
        InetSocketAddress(InetAddress.getByName(if (ipv6) "::" else "0.0.0.0"), port)

    /**
     * With enforced encryption off at the peer, a wrong passphrase still connects but the peer
     * cannot decrypt. The sender's key state shows it, so fail the same way as a rejection would.
     */
    private fun verifyKeyExchange(socket: SrtSocketSeam, settings: SrtSettings) {
        if (settings.passphrase.isNotEmpty() && socket.keyExchangeFailed()) {
            throw SrtSocketException(
                SrtFailure(
                    phase = SrtPhase.CONNECT,
                    code = SrtErrorCode.SUCCESS,
                    rejectReason = SrtRejectReason.BADSECRET,
                    message = "key exchange failed after connect",
                ),
            )
        }
    }

    private fun create(mine: Attempt): SrtSocketSeam {
        // Do not load the native library for an attempt that is already over.
        synchronized(lock) { if (mine.abandoned) throw CancellationException("connect abandoned") }
        return socketFactory.create().also { register(mine, it) }
    }

    private fun register(mine: Attempt, socket: SrtSocketSeam) {
        val alive = synchronized(lock) {
            if (!mine.abandoned) mine.sockets.add(socket)
            !mine.abandoned
        }
        if (!alive) {
            socket.close()
            throw CancellationException("connect abandoned")
        }
    }

    /**
     * Ends [mine] and closes its sockets off the calling thread. Returns true when someone else
     * (a [close] or a newer [connect]) had already ended it.
     */
    private fun abandon(mine: Attempt): Boolean {
        val (alreadyAbandoned, sockets) = synchronized(lock) {
            val already = mine.abandoned
            mine.abandoned = true
            val sockets = mine.sockets.toList()
            mine.sockets.clear()
            if (attempt === mine) {
                attempt = null
                _connectionState.value = TransportState.DISCONNECTED
            }
            already to sockets
        }
        closeInBackground(sockets)
        return alreadyAbandoned
    }

    /** Clears all state and returns the sockets that now need closing. Caller holds [lock]. */
    private fun detachLocked(): List<SrtSocketSeam> {
        val sockets = ArrayList<SrtSocketSeam>(3)
        attempt?.let {
            it.abandoned = true
            sockets += it.sockets
            it.sockets.clear()
        }
        attempt = null
        connected?.let { sockets += it }
        connected = null
        _connectionState.value = TransportState.DISCONNECTED
        return sockets
    }

    private fun closeInBackground(sockets: List<SrtSocketSeam>) {
        if (sockets.isEmpty()) return
        scope.launch { sockets.forEach { it.close() } }
    }

    private fun closedDuringConnect(cause: Throwable?) =
        TransportException(StreamError.Unknown("transport closed while connecting"), cause)
}
