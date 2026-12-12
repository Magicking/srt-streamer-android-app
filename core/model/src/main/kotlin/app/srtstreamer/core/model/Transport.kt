package app.srtstreamer.core.model

import kotlinx.coroutines.flow.StateFlow

/**
 * Byte transport for the muxed stream. One instance handles one connection attempt at a time;
 * reconnect policy lives above it.
 */
interface StreamTransport {
    val connectionState: StateFlow<TransportState>

    /** Suspends until connected. Throws [TransportException] on failure. */
    suspend fun connect(settings: SrtSettings)

    /**
     * Sends one payload. [packet] must be a whole number of 188-byte TS packets and at most
     * [MAX_PAYLOAD_BYTES]. Throws [TransportException] when the link is down.
     */
    suspend fun send(packet: ByteArray, offset: Int = 0, length: Int = packet.size)

    /** Current socket statistics, or null when not connected. */
    fun stats(): SrtStats?

    /** Closes the socket. Safe to call repeatedly and from any state. */
    suspend fun close()

    companion object {
        /** 7 TS packets: the standard SRT live payload size. */
        const val MAX_PAYLOAD_BYTES = 1316
    }
}

enum class TransportState { DISCONNECTED, CONNECTING, CONNECTED }

class TransportException(val error: StreamError, cause: Throwable? = null) :
    Exception(error.toString(), cause)
