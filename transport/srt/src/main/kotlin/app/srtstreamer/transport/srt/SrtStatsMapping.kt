package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtStats
import kotlin.math.roundToLong

/** The libsrt performance counters the app uses, in libsrt's own units. */
internal data class RawSrtStats(
    /** Smoothed round-trip time, milliseconds. */
    val msRtt: Double = 0.0,
    /** Data packets sent since connect, retransmissions included. */
    val pktSentTotal: Long = 0,
    /** Packets reported lost by the receiver since connect. */
    val pktSndLossTotal: Int = 0,
    /** Packets retransmitted since connect. */
    val pktRetransTotal: Int = 0,
    /** Packets dropped by the sender as too late since connect. */
    val pktSndDropTotal: Int = 0,
    /** Bytes sent since connect, retransmissions included. */
    val byteSentTotal: Long = 0,
    /** Send rate over the interval since the counters were last cleared, megabits per second. */
    val mbpsSendRate: Double = 0.0,
    /** Estimated link capacity, megabits per second. */
    val mbpsBandwidth: Double = 0.0,
    /** Timespan of unacknowledged data in the send buffer, milliseconds. */
    val msSndBuf: Int = 0,
)

private const val BITS_PER_MEGABIT = 1_000_000.0

private fun mbpsToBps(mbps: Double): Long =
    if (mbps.isNaN() || mbps <= 0.0) 0 else (mbps * BITS_PER_MEGABIT).roundToLong()

internal fun RawSrtStats.toSrtStats(): SrtStats = SrtStats(
    rttMs = msRtt,
    packetsSent = pktSentTotal,
    packetsLost = pktSndLossTotal.toLong(),
    packetsRetransmitted = pktRetransTotal.toLong(),
    packetsDropped = pktSndDropTotal.toLong(),
    bytesSent = byteSentTotal,
    sendRateBps = mbpsToBps(mbpsSendRate),
    estimatedBandwidthBps = mbpsToBps(mbpsBandwidth),
    sendBufferMs = msSndBuf.coerceAtLeast(0),
)
