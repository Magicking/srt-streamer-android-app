package app.srtstreamer.streaming

import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.transport.srt.BackoffPolicy
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the connection for one session: connect, pump the [SendQueue] into the transport, and on a
 * failed send go round again with exponential backoff.
 *
 * It is the transport's only user apart from the statistics ticker. It replaces the lower
 * module's `connectWithRetry` with the same loop plus two things that helper cannot do: a backoff
 * wait that [retryNow] can cut short (network came back), and a backoff that is not reset by a
 * connection that dies again within [stableLinkNs] (a peer that accepts and then drops us would
 * otherwise be hammered without any delay).
 */
internal class LinkSupervisor(
    private val transport: StreamTransport,
    private val settings: SrtSettings,
    private val queue: SendQueue,
    private val policy: BackoffPolicy,
    private val clock: Clock,
    private val listener: Listener,
    private val stableLinkNs: Long = DEFAULT_STABLE_LINK_NS,
) {
    interface Listener {
        /**
         * The link is up and the queue is open. [reconnected] is false for the first connection
         * of the session.
         */
        fun onConnected(reconnected: Boolean)

        /**
         * Opens [queue] for sending. Overridden so the opening and the PAT/PMT that must precede
         * every frame happen atomically with respect to the encoder threads.
         */
        fun openQueue(queue: SendQueue) = queue.open()

        /**
         * The link is down (or never came up) and retry number [attempt] (1-based since the link
         * was last up) starts in [delayMs].
         */
        fun onRetryScheduled(attempt: Int, delayMs: Long, cause: StreamError)
    }

    private val retrySignal = Channel<Unit>(Channel.CONFLATED)

    /** Ends a backoff wait early. No effect while connected or connecting. */
    fun retryNow() {
        retrySignal.trySend(Unit)
    }

    /**
     * Runs until cancelled. Throws [TransportException] when the transport reports an error that
     * retrying cannot fix. A send blocked in the transport only returns once the transport is
     * closed, so whoever cancels this must also close the transport.
     */
    suspend fun run(): Nothing {
        var connectedBefore = false
        var retry = 0
        while (true) {
            while (true) {
                try {
                    transport.connect(settings)
                    break
                } catch (e: TransportException) {
                    if (!e.error.recoverable) throw e
                    retry++
                    val delayMs = policy.nextDelayMs()
                    listener.onRetryScheduled(retry, delayMs, e.error)
                    awaitRetry(delayMs)
                }
            }
            val upSinceNs = clock.nanoTime()
            listener.openQueue(queue)
            listener.onConnected(reconnected = connectedBefore)
            connectedBefore = true

            val lost = pump()
            queue.close()
            if (!lost.recoverable) throw TransportException(lost)
            val delayMs = if (clock.nanoTime() - upSinceNs >= stableLinkNs) {
                policy.reset()
                0L
            } else {
                policy.nextDelayMs()
            }
            retry = 1
            listener.onRetryScheduled(retry, delayMs, lost)
            awaitRetry(delayMs)
        }
    }

    /** Sends until the transport fails; returns why. */
    private suspend fun pump(): StreamError {
        while (true) {
            val chunk = queue.take()
            try {
                transport.send(chunk.data, 0, chunk.length)
            } catch (e: TransportException) {
                return e.error
            }
            queue.recycle(chunk)
        }
    }

    private suspend fun awaitRetry(delayMs: Long) {
        // A signal from before this wait (the network callback fires on registration, and while
        // an attempt is in flight) must not cancel it.
        retrySignal.tryReceive()
        if (delayMs > 0) withTimeoutOrNull(delayMs) { retrySignal.receive() }
    }

    companion object {
        const val DEFAULT_STABLE_LINK_NS = 10_000_000_000L
    }
}
