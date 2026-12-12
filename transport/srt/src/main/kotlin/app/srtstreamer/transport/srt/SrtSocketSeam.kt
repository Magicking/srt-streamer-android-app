package app.srtstreamer.transport.srt

import java.net.InetSocketAddress

/**
 * The thin seam between [SrtTransport] and srtdroid. Every call may block and must run off the
 * main thread; failures are reported as [SrtSocketException]. [close] may be called from any
 * thread and unblocks a pending [connect], [rendezvous], [accept] or [send].
 */
internal interface SrtSocketSeam {
    fun configure(options: List<SrtOption>)

    fun connect(remote: InetSocketAddress)

    fun bindAndListen(local: InetSocketAddress)

    /** Blocks until one peer has completed the handshake. Options are inherited from the listener. */
    fun accept(): SrtSocketSeam

    fun rendezvous(local: InetSocketAddress, remote: InetSocketAddress)

    /** True when the connection is up but the peer cannot decrypt what this side sends. */
    fun keyExchangeFailed(): Boolean

    fun send(data: ByteArray, offset: Int, length: Int)

    /** Null once closed. Clears the interval counters, so rates cover the time since the last call. */
    fun stats(): RawSrtStats?

    /** Idempotent, never throws. */
    fun close()
}

internal fun interface SrtSocketFactory {
    fun create(): SrtSocketSeam
}
