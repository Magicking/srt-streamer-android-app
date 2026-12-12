package app.srtstreamer.transport.abr

import app.srtstreamer.core.model.SrtStats

enum class BitrateDecision { HOLD, CUT, RAISE }

/**
 * Adaptive video bitrate. Feed [update] about once per second with the socket's cumulative
 * statistics and the current monotonic time; it returns the bitrate the video encoder should use.
 *
 * Deterministic: no clock, no randomness, no I/O. Thread-safe; no allocation in [update].
 *
 * A new connection restarts SRT's counters from zero. Call [onReconnect] when that happens. As a
 * safety net, a snapshot in which any counter went backwards is also treated as a new connection:
 * it only re-bases the counters and never produces a cut or a raise.
 */
class BitrateController(
    targetBitrateBps: Int,
    private val config: BitrateConfig = BitrateConfig(),
) {
    private var target = targetBitrateBps
    private var floor = floorFor(targetBitrateBps)
    private var current = targetBitrateBps

    private var hasPrev = false
    private var prevSent = 0L
    private var prevLost = 0L
    private var prevRetransmitted = 0L
    private var prevDropped = 0L

    private var rttBaselineMs = 0.0

    private var hasHold = false
    private var holdStartNs = 0L
    private var hasCut = false
    private var lastCutNs = 0L
    private var hasRaise = false
    private var lastRaiseNs = 0L
    private var isClean = false
    private var cleanSinceNs = 0L

    private var decision = BitrateDecision.HOLD
    private var lossPercent = 0f

    init {
        require(targetBitrateBps > 0) { "targetBitrateBps must be positive" }
    }

    /** Bitrate the encoder should currently use. */
    val currentBitrateBps: Int @Synchronized get() = current

    val targetBitrateBps: Int @Synchronized get() = target

    val floorBitrateBps: Int @Synchronized get() = floor

    /** What the last [update] did. */
    val lastDecision: BitrateDecision @Synchronized get() = decision

    /** (lost + dropped) / sent over the last interval, 0 to 100. For the stats overlay. */
    val lastLossPercent: Float @Synchronized get() = lossPercent

    /** RTT the controller currently regards as normal for this connection; 0 when unknown. */
    val currentRttBaselineMs: Double @Synchronized get() = rttBaselineMs

    /** Processes one statistics snapshot and returns the bitrate to use. */
    @Synchronized
    fun update(stats: SrtStats, nowNs: Long): Int {
        decision = BitrateDecision.HOLD

        val restarted = hasPrev && (
            stats.packetsSent < prevSent ||
                stats.packetsLost < prevLost ||
                stats.packetsRetransmitted < prevRetransmitted ||
                stats.packetsDropped < prevDropped
            )
        if (restarted) startConnection(nowNs)
        if (!hasPrev) {
            remember(stats)
            lossPercent = 0f
            if (stats.rttMs > 0.0) rttBaselineMs = stats.rttMs
            return current
        }

        val sent = stats.packetsSent - prevSent
        val lost = (stats.packetsLost - prevLost) + (stats.packetsDropped - prevDropped)
        val retransmitted = stats.packetsRetransmitted - prevRetransmitted
        remember(stats)

        var pressure = 0.0
        var severity = 0.0

        if (sent >= config.minPacketsForRatio) {
            val lossRatio = lost.toDouble() / sent
            lossPercent = (lossRatio * 100.0).coerceAtMost(100.0).toFloat()
            pressure = maxOf(pressure, lossRatio / config.lossCutRatio)
            severity = maxOf(severity, severity(lossRatio, config.lossCutRatio, config.lossSevereRatio))

            val retransmitRatio = retransmitted.toDouble() / sent
            pressure = maxOf(pressure, retransmitRatio / config.retransmitCutRatio)
            severity = maxOf(severity, severity(retransmitRatio, config.retransmitCutRatio, config.retransmitSevereRatio))
        } else {
            lossPercent = 0f
        }

        if (stats.rttMs > 0.0) {
            if (rttBaselineMs <= 0.0 || stats.rttMs < rttBaselineMs) {
                rttBaselineMs = stats.rttMs
            } else if (stats.rttMs - rttBaselineMs >= config.rttMinIncreaseMs) {
                val growth = stats.rttMs / rttBaselineMs - 1.0
                pressure = maxOf(pressure, growth / (config.rttCutRatio - 1.0))
                severity = maxOf(severity, severity(growth, config.rttCutRatio - 1.0, config.rttSevereRatio - 1.0))
            }
            rttBaselineMs += (stats.rttMs - rttBaselineMs) * config.rttBaselineAdaptRate
        }

        val buffer = stats.sendBufferMs.toDouble()
        pressure = maxOf(pressure, buffer / config.sendBufferCutMs)
        severity = maxOf(severity, severity(buffer, config.sendBufferCutMs.toDouble(), config.sendBufferSevereMs.toDouble()))

        if (pressure >= 1.0) {
            isClean = false
            if (!hasCut || nowNs - lastCutNs >= config.minCutIntervalMs * NS_PER_MS) {
                val cut = config.minCutFraction + severity * (config.maxCutFraction - config.minCutFraction)
                val lowered = maxOf(floor, Math.round(current * (1.0 - cut)).toInt())
                hasCut = true
                lastCutNs = nowNs
                hasHold = true
                holdStartNs = nowNs
                if (lowered < current) {
                    current = lowered
                    decision = BitrateDecision.CUT
                }
            }
        } else if (pressure < config.raisePressureLimit) {
            if (!isClean) {
                isClean = true
                cleanSinceNs = nowNs
            }
            if (current < target &&
                nowNs - cleanSinceNs >= config.stablePeriodMs * NS_PER_MS &&
                (!hasHold || nowNs - holdStartNs >= config.holdAfterCutMs * NS_PER_MS) &&
                (!hasRaise || nowNs - lastRaiseNs >= config.raiseIntervalMs * NS_PER_MS)
            ) {
                val step = maxOf(1, (current * config.raiseFraction).toInt())
                current = if (target - current <= step) target else current + step
                hasRaise = true
                lastRaiseNs = nowNs
                decision = BitrateDecision.RAISE
            }
        } else {
            isClean = false
        }
        return current
    }

    /**
     * Tells the controller the socket was re-established: counters and the RTT baseline start
     * over, the bitrate is kept, and raises are held off as after a cut.
     */
    @Synchronized
    fun onReconnect(nowNs: Long) {
        startConnection(nowNs)
        decision = BitrateDecision.HOLD
    }

    /**
     * Changes the user's target. An unadapted controller (current == old target) follows the new
     * target; an adapted one keeps its bitrate, limited to the new floor and target.
     */
    @Synchronized
    fun setTarget(targetBitrateBps: Int) {
        require(targetBitrateBps > 0) { "targetBitrateBps must be positive" }
        val wasAtTarget = current == target
        target = targetBitrateBps
        floor = floorFor(targetBitrateBps)
        current = if (wasAtTarget) target else current.coerceIn(floor, target)
    }

    /** Back to the target with no history, as for a new streaming session. */
    @Synchronized
    fun reset() {
        current = target
        hasPrev = false
        rttBaselineMs = 0.0
        hasHold = false
        hasCut = false
        hasRaise = false
        isClean = false
        decision = BitrateDecision.HOLD
        lossPercent = 0f
    }

    private fun startConnection(nowNs: Long) {
        hasPrev = false
        rttBaselineMs = 0.0
        isClean = false
        hasHold = true
        holdStartNs = nowNs
        lossPercent = 0f
    }

    private fun remember(stats: SrtStats) {
        hasPrev = true
        prevSent = stats.packetsSent
        prevLost = stats.packetsLost
        prevRetransmitted = stats.packetsRetransmitted
        prevDropped = stats.packetsDropped
    }

    private fun severity(value: Double, cut: Double, severe: Double): Double =
        ((value - cut) / (severe - cut)).coerceIn(0.0, 1.0)

    private fun floorFor(targetBps: Int): Int =
        minOf(targetBps, maxOf(config.floorBps, (targetBps * config.floorFractionOfTarget).toInt()))

    private companion object {
        const val NS_PER_MS = 1_000_000L
    }
}
