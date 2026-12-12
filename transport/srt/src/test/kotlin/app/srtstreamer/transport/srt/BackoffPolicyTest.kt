package app.srtstreamer.transport.srt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class BackoffPolicyTest {
    private fun midpoint() = BackoffPolicy(random = { 0.5 })

    @Test
    fun `sequence doubles from one second`() {
        val policy = midpoint()
        val delays = List(5) { policy.nextDelayMs() }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L), delays)
        assertEquals(5, policy.attempt)
    }

    @Test
    fun `delay is capped at thirty seconds`() {
        val policy = midpoint()
        val delays = List(12) { policy.nextDelayMs() }
        assertEquals(30_000L, delays[5])
        assertTrue(delays.drop(5).all { it == 30_000L })
    }

    @Test
    fun `cap holds for very large attempt numbers`() {
        val policy = midpoint()
        assertEquals(30_000L, policy.nominalDelayMs(10_000))
        assertEquals(30_000L, policy.delayForAttempt(Int.MAX_VALUE))
    }

    @Test
    fun `jitter spans the configured ratio around the nominal delay`() {
        assertEquals(800L, BackoffPolicy(random = { 0.0 }).nextDelayMs())
        assertEquals(1_000L, BackoffPolicy(random = { 0.5 }).nextDelayMs())
        assertEquals(1_200L, BackoffPolicy(random = { 1.0 }).nextDelayMs())
        // Third attempt: 4 s nominal.
        assertEquals(3_200L, BackoffPolicy(random = { 0.0 }).delayForAttempt(3))
        assertEquals(4_800L, BackoffPolicy(random = { 1.0 }).delayForAttempt(3))
    }

    @Test
    fun `jitter never pushes the delay above the cap`() {
        val policy = BackoffPolicy(random = { 1.0 })
        assertEquals(30_000L, policy.delayForAttempt(20))
    }

    @Test
    fun `random jitter stays within bounds for every attempt`() {
        val rng = Random(42)
        val policy = BackoffPolicy(random = { rng.nextDouble() })
        for (attempt in 1..40) {
            val nominal = policy.nominalDelayMs(attempt)
            repeat(50) {
                val delay = policy.delayForAttempt(attempt)
                assertTrue("attempt $attempt gave $delay", delay >= (nominal * 0.8).toLong())
                assertTrue("attempt $attempt gave $delay", delay <= minOf((nominal * 1.2).toLong(), 30_000L))
            }
        }
    }

    @Test
    fun `zero jitter ignores the random source`() {
        val policy = BackoffPolicy(jitterRatio = 0.0, random = { 0.123 })
        assertEquals(listOf(1_000L, 2_000L, 4_000L), List(3) { policy.nextDelayMs() })
    }

    @Test
    fun `reset starts the sequence over`() {
        val policy = midpoint()
        repeat(4) { policy.nextDelayMs() }
        policy.reset()
        assertEquals(0, policy.attempt)
        assertEquals(1_000L, policy.nextDelayMs())
        assertEquals(1, policy.attempt)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects a cap below the base delay`() {
        BackoffPolicy(baseDelayMs = 1_000, maxDelayMs = 500)
    }
}
