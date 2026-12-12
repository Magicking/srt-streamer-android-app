package app.srtstreamer.transport.abr

import app.srtstreamer.core.model.SrtStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BitrateControllerTest {
    private val target = 4_000_000
    private val floor = 600_000 // 15 % of target

    /** One SRT connection: accumulates the cumulative counters the way the socket does. */
    private class Link(val packetsPerTick: Long = 400) {
        var sent = 0L
        var lost = 0L
        var retransmitted = 0L
        var dropped = 0L

        fun tick(
            loss: Double = 0.0,
            retransmit: Double = 0.0,
            drop: Double = 0.0,
            rttMs: Double = 20.0,
            sendBufferMs: Int = 0,
            packets: Long = packetsPerTick,
        ): SrtStats {
            sent += packets
            lost += Math.round(packets * loss)
            retransmitted += Math.round(packets * retransmit)
            dropped += Math.round(packets * drop)
            return SrtStats(
                rttMs = rttMs,
                packetsSent = sent,
                packetsLost = lost,
                packetsRetransmitted = retransmitted,
                packetsDropped = dropped,
                sendBufferMs = sendBufferMs,
            )
        }
    }

    /** Controller plus a one-second tick counter. */
    private inner class Rig(targetBps: Int = target, config: BitrateConfig = BitrateConfig()) {
        val controller = BitrateController(targetBps, config)
        var link = Link()
        var second = 0L
        val nowNs get() = second * 1_000_000_000L

        fun feed(stats: SrtStats): Int {
            val out = controller.update(stats, nowNs)
            second++
            return out
        }

        fun clean(ticks: Int): Int {
            var out = controller.currentBitrateBps
            repeat(ticks) { out = feed(link.tick()) }
            return out
        }
    }

    private fun assertNear(expected: Double, actual: Int) = assertEquals(expected, actual.toDouble(), 1.0)

    @Test
    fun `clean network holds the target`() {
        val rig = Rig()
        repeat(120) {
            assertEquals(target, rig.feed(rig.link.tick(loss = 0.002, retransmit = 0.002, rttMs = 20.0 + it % 5)))
            assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        }
    }

    @Test
    fun `a loss burst cuts by 15 to 30 percent`() {
        val rig = Rig()
        rig.clean(5)
        val out = rig.feed(rig.link.tick(loss = 0.05))
        assertEquals(BitrateDecision.CUT, rig.controller.lastDecision)
        assertEquals(5f, rig.controller.lastLossPercent, 0.01f)
        assertTrue("cut to $out", out in (target * 0.70).toInt()..(target * 0.85).toInt())
        // 5 % loss sits 3/8 of the way from the 2 % threshold to the 10 % severe level.
        assertNear(target * (1 - (0.15 + 0.375 * 0.15)), out)
    }

    @Test
    fun `worse congestion cuts harder, within the configured bounds`() {
        fun cutFor(loss: Double): Int {
            val rig = Rig()
            rig.clean(5)
            return rig.feed(rig.link.tick(loss = loss))
        }
        val mild = cutFor(0.02)
        val medium = cutFor(0.06)
        val severe = cutFor(0.10)
        val extreme = cutFor(0.60)
        assertNear(target * 0.85, mild)
        assertTrue(medium < mild)
        assertTrue(severe < medium)
        assertNear(target * 0.70, severe)
        assertEquals(severe, extreme)
        assertEquals(target, cutFor(0.0175))
    }

    @Test
    fun `sustained loss keeps cutting down to the floor and no further`() {
        val rig = Rig()
        rig.clean(5)
        var previous = target
        var cuts = 0
        repeat(60) {
            val out = rig.feed(rig.link.tick(loss = 0.12))
            assertTrue(out <= previous)
            assertTrue(out >= floor)
            if (out < previous) cuts++
            previous = out
        }
        assertEquals(floor, previous)
        assertEquals(floor, rig.controller.floorBitrateBps)
        assertTrue("took $cuts cuts", cuts >= 5)
        assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
    }

    @Test
    fun `consecutive cuts are spaced by the minimum cut interval`() {
        val rig = Rig()
        rig.clean(5)
        val first = rig.feed(rig.link.tick(loss = 0.12))
        assertTrue(first < target)
        assertEquals(first, rig.feed(rig.link.tick(loss = 0.12))) // 1 s later: too soon
        assertTrue(rig.feed(rig.link.tick(loss = 0.12)) < first) // 2 s later
    }

    @Test
    fun `recovery climbs back in steps of about 5 percent and stops at the target`() {
        val rig = Rig()
        rig.clean(5)
        repeat(60) { rig.feed(rig.link.tick(loss = 0.12)) }
        assertEquals(floor, rig.controller.currentBitrateBps)

        var previous = floor
        var raises = 0
        var reachedAt = -1
        for (i in 0 until 200) {
            val out = rig.feed(rig.link.tick())
            assertTrue(out >= previous)
            assertTrue(out <= target)
            if (out > previous) {
                raises++
                assertEquals(BitrateDecision.RAISE, rig.controller.lastDecision)
                assertTrue("step from $previous to $out", out - previous <= previous * 0.05 + 1)
            }
            if (out == target && reachedAt < 0) reachedAt = i
            previous = out
        }
        assertEquals(target, previous)
        assertTrue("raises: $raises", raises in 35..45)
        assertTrue("reached target at tick $reachedAt", reachedAt in 60..120)
        repeat(30) {
            assertEquals(target, rig.feed(rig.link.tick()))
            assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        }
    }

    @Test
    fun `no raise during the hold period after a cut`() {
        val rig = Rig()
        rig.clean(2) // seconds 0 and 1
        val cut = rig.feed(rig.link.tick(loss = 0.05)) // second 2
        assertTrue(cut < target)
        // Seconds 3 to 6 are clean but inside the 5 s hold.
        repeat(4) {
            assertEquals(cut, rig.feed(rig.link.tick()))
            assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        }
        // Second 7: hold over, link clean for more than the stable period.
        val raised = rig.feed(rig.link.tick())
        assertEquals(cut + (cut * 0.05).toInt(), raised)
        assertEquals(BitrateDecision.RAISE, rig.controller.lastDecision)
        // Raises are themselves spaced out.
        assertEquals(raised, rig.feed(rig.link.tick()))
        assertTrue(rig.feed(rig.link.tick()) > raised)
    }

    @Test
    fun `a custom hold period is respected`() {
        val rig = Rig(config = BitrateConfig(holdAfterCutMs = 12_000))
        rig.clean(2)
        val cut = rig.feed(rig.link.tick(loss = 0.05)) // second 2
        repeat(11) { assertEquals(cut, rig.feed(rig.link.tick())) } // seconds 3 to 13
        assertTrue(rig.feed(rig.link.tick()) > cut) // second 14
    }

    @Test
    fun `borderline congestion neither cuts nor raises and restarts the stable period`() {
        val rig = Rig()
        rig.clean(2)
        val cut = rig.feed(rig.link.tick(loss = 0.05))
        // 1.5 % loss: under the cut threshold, over the raise limit.
        repeat(30) { assertEquals(cut, rig.feed(rig.link.tick(loss = 0.015))) }
        // The link has to be properly clean for the stable period before the first raise.
        assertEquals(cut, rig.feed(rig.link.tick()))
        assertEquals(cut, rig.feed(rig.link.tick()))
        assertEquals(cut, rig.feed(rig.link.tick()))
        assertTrue(rig.feed(rig.link.tick()) > cut)
    }

    @Test
    fun `counters restarting from zero are not read as loss or as negative loss`() {
        val rig = Rig()
        // First connection: plenty of traffic, 1 % loss (below the cut threshold).
        repeat(50) { assertEquals(target, rig.feed(rig.link.tick(loss = 0.01, retransmit = 0.01))) }
        assertTrue(rig.link.lost > 100)

        // Reconnected without telling the controller: every counter is now lower than before.
        rig.link = Link()
        assertEquals(target, rig.feed(rig.link.tick(loss = 0.03)))
        assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        assertEquals(0f, rig.controller.lastLossPercent, 0f)

        // Deltas are measured against the new connection from here on.
        assertEquals(target, rig.feed(rig.link.tick()))
        assertEquals(0f, rig.controller.lastLossPercent, 0f)
        assertTrue(rig.feed(rig.link.tick(loss = 0.05)) < target)
        assertEquals(5f, rig.controller.lastLossPercent, 0.01f)
    }

    @Test
    fun `a restart is detected even when only one counter went backwards`() {
        val rig = Rig()
        repeat(5) { rig.feed(rig.link.tick(loss = 0.01)) } // sent 2000, lost 20
        // New connection that already sent more packets than the old one, with less loss.
        val stats = SrtStats(rttMs = 20.0, packetsSent = 5_000, packetsLost = 3)
        assertEquals(target, rig.feed(stats))
        assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        assertEquals(0f, rig.controller.lastLossPercent, 0f)
    }

    @Test
    fun `onReconnect rebases counters, keeps the bitrate and holds off raises`() {
        val rig = Rig()
        rig.clean(2)
        val cut = rig.feed(rig.link.tick(loss = 0.05)) // second 2
        rig.clean(4) // seconds 3 to 6, next would raise

        rig.controller.onReconnect(rig.nowNs) // second 7
        assertEquals(cut, rig.controller.currentBitrateBps)
        // First snapshot of the new socket has larger counters than the old one and a higher RTT;
        // it must only become the new baseline.
        val first = SrtStats(rttMs = 90.0, packetsSent = 100_000, packetsLost = 40_000, packetsRetransmitted = 40_000)
        assertEquals(cut, rig.feed(first))
        assertEquals(BitrateDecision.HOLD, rig.controller.lastDecision)
        assertEquals(90.0, rig.controller.currentRttBaselineMs, 0.0)

        // Seconds 8 to 11: clean on the new link, still inside the post-reconnect hold.
        fun next(n: Int) = first.copy(packetsSent = first.packetsSent + 400L * n)
        for (n in 1..4) assertEquals(cut, rig.feed(next(n)))
        // Second 12: 5 s after the reconnect.
        assertTrue(rig.feed(next(5)) > cut)
    }

    @Test
    fun `retransmission rate alone triggers a cut`() {
        val rig = Rig()
        rig.clean(5)
        assertEquals(target, rig.feed(rig.link.tick(retransmit = 0.04)))
        val out = rig.feed(rig.link.tick(retransmit = 0.10))
        assertTrue(out < target)
        assertNear(target * 0.80, out) // 10 % is a third of the way from 5 % to 20 %
    }

    @Test
    fun `sender drops count as loss`() {
        val rig = Rig()
        rig.clean(5)
        assertTrue(rig.feed(rig.link.tick(drop = 0.05)) < target)
        assertEquals(5f, rig.controller.lastLossPercent, 0.01f)
    }

    @Test
    fun `rtt growth over the baseline triggers a cut scaled by the growth`() {
        fun cutFor(baselineMs: Double, rttMs: Double): Int {
            val rig = Rig()
            repeat(10) { rig.feed(rig.link.tick(rttMs = baselineMs)) }
            assertEquals(baselineMs, rig.controller.currentRttBaselineMs, 0.001)
            return rig.feed(rig.link.tick(rttMs = rttMs))
        }
        assertEquals(target, cutFor(100.0, 139.0)) // under 1.5x
        assertEquals(target, cutFor(20.0, 45.0)) // over 1.5x but under 40 ms of growth
        val mild = cutFor(100.0, 160.0)
        val severe = cutFor(100.0, 400.0)
        assertTrue(mild < target)
        assertTrue(mild > (target * 0.80).toInt())
        assertNear(target * 0.70, severe)
    }

    @Test
    fun `rtt noise on a low latency link is ignored`() {
        val rig = Rig()
        repeat(60) { assertEquals(target, rig.feed(rig.link.tick(rttMs = if (it % 3 == 0) 9.0 else 1.0))) }
    }

    @Test
    fun `a permanently higher rtt becomes the new baseline and the bitrate recovers`() {
        val rig = Rig()
        rig.clean(10)
        var lowest = target
        var last = target
        repeat(300) {
            last = rig.feed(rig.link.tick(rttMs = 70.0))
            lowest = minOf(lowest, last)
        }
        assertTrue(lowest < target)
        assertTrue(lowest >= floor)
        assertEquals(target, last)
    }

    @Test
    fun `send buffer backlog triggers a cut scaled by its size`() {
        fun cutFor(bufferMs: Int): Int {
            val rig = Rig()
            rig.clean(5)
            return rig.feed(rig.link.tick(sendBufferMs = bufferMs))
        }
        assertEquals(target, cutFor(200))
        val mild = cutFor(300)
        val severe = cutFor(900)
        assertTrue(mild < target)
        assertTrue(mild > (target * 0.80).toInt())
        assertNear(target * 0.70, severe)
    }

    @Test
    fun `intervals with almost no traffic are not judged on ratios`() {
        val rig = Rig()
        rig.clean(5)
        assertEquals(target, rig.feed(rig.link.tick(loss = 0.5, retransmit = 0.5, packets = 10)))
        assertEquals(target, rig.feed(rig.link.tick(packets = 0)))
        assertEquals(0f, rig.controller.lastLossPercent, 0f)
    }

    @Test
    fun `floor is the larger of 300 kbps and 15 percent of target, capped by the target`() {
        assertEquals(600_000, BitrateController(4_000_000).floorBitrateBps)
        assertEquals(3_000_000, BitrateController(20_000_000).floorBitrateBps)
        assertEquals(300_000, BitrateController(1_000_000).floorBitrateBps)
        assertEquals(300_000, BitrateController(300_000).floorBitrateBps)
        assertEquals(200_000, BitrateController(200_000).floorBitrateBps)

        val rig = Rig(targetBps = 300_000)
        rig.clean(5)
        repeat(20) { assertEquals(300_000, rig.feed(rig.link.tick(loss = 0.3))) }
    }

    @Test
    fun `output always stays between floor and target`() {
        val rig = Rig()
        val random = java.util.Random(7)
        repeat(5_000) {
            if (random.nextInt(200) == 0) rig.link = Link()
            if (random.nextInt(300) == 0) rig.controller.onReconnect(rig.nowNs)
            val bad = random.nextInt(4) == 0
            val out = rig.feed(
                rig.link.tick(
                    loss = if (bad) random.nextDouble() * 0.2 else 0.0,
                    retransmit = if (bad) random.nextDouble() * 0.3 else 0.0,
                    rttMs = 20.0 + if (bad) random.nextInt(300) else random.nextInt(5),
                    sendBufferMs = if (bad) random.nextInt(1_500) else 0,
                    packets = random.nextInt(800).toLong(),
                ),
            )
            assertTrue(out in floor..target)
            assertTrue(rig.controller.lastLossPercent in 0f..100f)
        }
    }

    @Test
    fun `same inputs give the same outputs`() {
        fun run(): List<Int> {
            val rig = Rig()
            val random = java.util.Random(99)
            return List(500) { rig.feed(rig.link.tick(loss = if (random.nextInt(5) == 0) 0.08 else 0.0)) }
        }
        assertEquals(run(), run())
    }

    @Test
    fun `changing the target follows when unadapted and clamps when adapted`() {
        val unadapted = Rig()
        unadapted.clean(5)
        unadapted.controller.setTarget(6_000_000)
        assertEquals(6_000_000, unadapted.controller.currentBitrateBps)
        assertEquals(900_000, unadapted.controller.floorBitrateBps)

        val adapted = Rig()
        adapted.clean(5)
        val cut = adapted.feed(adapted.link.tick(loss = 0.12)) // 2.8 Mbps
        adapted.controller.setTarget(8_000_000)
        assertEquals(cut, adapted.controller.currentBitrateBps)
        adapted.controller.setTarget(30_000_000) // new floor, 4.5 Mbps, is above the current bitrate
        assertEquals(4_500_000, adapted.controller.currentBitrateBps)
        adapted.controller.setTarget(2_000_000)
        assertEquals(2_000_000, adapted.controller.currentBitrateBps)
    }

    @Test
    fun `reset returns to the target with no history`() {
        val rig = Rig()
        rig.clean(5)
        rig.feed(rig.link.tick(loss = 0.12))
        rig.controller.reset()
        assertEquals(target, rig.controller.currentBitrateBps)
        assertEquals(0.0, rig.controller.currentRttBaselineMs, 0.0)
        // The first snapshot after a reset is a baseline even though counters are large.
        assertEquals(target, rig.feed(SrtStats(packetsSent = 9_000_000, packetsLost = 4_000_000)))
    }
}
