package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TransportException
import kotlinx.coroutines.delay

/**
 * One failed connection attempt that will be retried.
 *
 * Maps directly onto `StreamState.Reconnecting(attempt, nextRetryInMs, cause)`.
 */
data class ReconnectAttempt(
    /** 1-based count of consecutive failures since the policy was last reset. */
    val attempt: Int,
    /** Time the helper waits before trying again. */
    val nextRetryInMs: Long,
    /** Why this attempt failed. Always recoverable. */
    val cause: StreamError,
)

/**
 * Connects [transport], retrying with [policy] until it succeeds.
 *
 * Returns once connected, after resetting [policy]. Each recoverable failure is reported through
 * [onRetry] before the backoff delay starts. A [TransportException] whose error is not
 * recoverable is rethrown immediately, without a report and without a delay; so is any other
 * exception. Cancellation is honoured both while connecting and while waiting.
 *
 * The policy is not reset on entry, so a caller that reconnects after a short-lived connection
 * decides for itself whether the backoff continues or starts over.
 */
suspend fun connectWithRetry(
    transport: StreamTransport,
    settings: SrtSettings,
    policy: BackoffPolicy = BackoffPolicy(),
    onRetry: suspend (ReconnectAttempt) -> Unit = {},
) {
    while (true) {
        try {
            transport.connect(settings)
            policy.reset()
            return
        } catch (e: TransportException) {
            if (!e.error.recoverable) throw e
            val delayMs = policy.nextDelayMs()
            onRetry(ReconnectAttempt(policy.attempt, delayMs, e.error))
            delay(delayMs)
        }
    }
}
