package app.srtstreamer.transport.srt

import kotlin.math.pow
import kotlin.random.Random

/**
 * Exponential backoff with jitter for reconnect attempts.
 *
 * The nominal delay for attempt n (1-based) is `baseDelayMs * factor^(n-1)`, capped at
 * [maxDelayMs]. Jitter spreads it uniformly over `nominal * (1 ± jitterRatio)`; the result never
 * exceeds [maxDelayMs]. [random] must return values in [0, 1) and is injectable so tests are
 * deterministic (0.5 yields exactly the nominal delay).
 *
 * Not thread-safe: use from one coroutine at a time.
 */
class BackoffPolicy(
    val baseDelayMs: Long = 1_000,
    val factor: Double = 2.0,
    val maxDelayMs: Long = 30_000,
    val jitterRatio: Double = 0.2,
    private val random: () -> Double = { Random.nextDouble() },
) {
    init {
        require(baseDelayMs > 0) { "baseDelayMs must be positive" }
        require(factor >= 1.0) { "factor must be at least 1" }
        require(maxDelayMs >= baseDelayMs) { "maxDelayMs must not be below baseDelayMs" }
        require(jitterRatio in 0.0..1.0) { "jitterRatio must be within 0..1" }
    }

    /** Number of failed attempts since the last [reset]. */
    var attempt: Int = 0
        private set

    /** Records one more failed attempt and returns the delay to wait before the next try. */
    fun nextDelayMs(): Long {
        if (attempt < Int.MAX_VALUE) attempt++
        return delayForAttempt(attempt)
    }

    /** Call after a successful connection: the next failure starts again from [baseDelayMs]. */
    fun reset() {
        attempt = 0
    }

    /** Delay without jitter for the given 1-based attempt number. */
    fun nominalDelayMs(attempt: Int): Long {
        require(attempt >= 1) { "attempt is 1-based" }
        val raw = baseDelayMs * factor.pow(attempt - 1)
        return if (raw.isNaN() || raw >= maxDelayMs) maxDelayMs else raw.toLong()
    }

    /** Jittered delay for the given 1-based attempt number. Draws once from the random source. */
    fun delayForAttempt(attempt: Int): Long {
        val nominal = nominalDelayMs(attempt)
        val unit = random().coerceIn(0.0, 1.0)
        val scale = 1.0 - jitterRatio + 2.0 * jitterRatio * unit
        return (nominal * scale).toLong().coerceIn(0L, maxDelayMs)
    }
}
