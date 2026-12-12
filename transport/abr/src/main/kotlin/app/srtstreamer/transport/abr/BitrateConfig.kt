package app.srtstreamer.transport.abr

/**
 * Thresholds for [BitrateController]. Each congestion signal has a "cut" level, where the smallest
 * cut applies, and a "severe" level, where the largest applies; in between the cut is interpolated.
 * Ratios are fractions (0.02 is 2 %) of the packets sent in the sampling interval.
 */
data class BitrateConfig(
    /** (lost + sender-dropped) / sent. */
    val lossCutRatio: Double = 0.02,
    val lossSevereRatio: Double = 0.10,
    /** retransmitted / sent. */
    val retransmitCutRatio: Double = 0.05,
    val retransmitSevereRatio: Double = 0.20,
    /** RTT divided by the baseline RTT of this connection. */
    val rttCutRatio: Double = 1.5,
    val rttSevereRatio: Double = 3.0,
    /** RTT growth below this many milliseconds is ignored whatever the ratio (low-RTT links). */
    val rttMinIncreaseMs: Double = 40.0,
    /** Fraction of the gap by which the baseline follows a higher RTT each sample (route changes). */
    val rttBaselineAdaptRate: Double = 0.02,
    /** Send-buffer backlog, milliseconds of stream. */
    val sendBufferCutMs: Int = 250,
    val sendBufferSevereMs: Int = 750,
    /** Intervals with fewer packets than this are not judged on loss or retransmission ratio. */
    val minPacketsForRatio: Int = 20,

    val minCutFraction: Double = 0.15,
    val maxCutFraction: Double = 0.30,
    val raiseFraction: Double = 0.05,
    /** A raise needs every signal below this fraction of its cut level. */
    val raisePressureLimit: Double = 0.5,

    /** No raise for this long after a cut or a reconnect. */
    val holdAfterCutMs: Long = 5_000,
    /** Minimum spacing of consecutive cuts, so the previous one can take effect first. */
    val minCutIntervalMs: Long = 2_000,
    /** The link must have been clean for this long before a raise. */
    val stablePeriodMs: Long = 3_000,
    /** Minimum spacing of consecutive raises. */
    val raiseIntervalMs: Long = 2_000,

    /** Floor is max([floorBps], [floorFractionOfTarget] x target), but never above the target. */
    val floorBps: Int = 300_000,
    val floorFractionOfTarget: Double = 0.15,
) {
    init {
        require(lossSevereRatio > lossCutRatio && lossCutRatio > 0.0)
        require(retransmitSevereRatio > retransmitCutRatio && retransmitCutRatio > 0.0)
        require(rttSevereRatio > rttCutRatio && rttCutRatio > 1.0)
        require(sendBufferSevereMs > sendBufferCutMs && sendBufferCutMs > 0)
        require(minCutFraction > 0.0 && maxCutFraction >= minCutFraction && maxCutFraction < 1.0)
        require(raiseFraction > 0.0)
        require(minPacketsForRatio >= 1)
        require(raisePressureLimit > 0.0 && raisePressureLimit <= 1.0)
        require(floorBps > 0 && floorFractionOfTarget >= 0.0 && floorFractionOfTarget <= 1.0)
    }
}
