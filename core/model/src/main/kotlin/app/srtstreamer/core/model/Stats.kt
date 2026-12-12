package app.srtstreamer.core.model

/** Snapshot of the SRT socket, sampled about once per second. Counters are totals since connect. */
data class SrtStats(
    val rttMs: Double = 0.0,
    val packetsSent: Long = 0,
    val packetsLost: Long = 0,
    val packetsRetransmitted: Long = 0,
    val packetsDropped: Long = 0,
    val bytesSent: Long = 0,
    /** Instantaneous send rate reported by SRT, bits per second. */
    val sendRateBps: Long = 0,
    /** Link capacity estimate from SRT, bits per second. 0 when unknown. */
    val estimatedBandwidthBps: Long = 0,
    /** Data waiting in the SRT send buffer, expressed as milliseconds of stream. */
    val sendBufferMs: Int = 0,
)

/** Peak and RMS of the last audio buffer, in dBFS (0 is full scale, -90 is silence). */
data class AudioLevel(val rmsDb: Float = SILENCE_DB, val peakDb: Float = SILENCE_DB) {
    companion object {
        const val SILENCE_DB = -90f
    }
}

/** Everything the stats overlay shows. */
data class StreamStats(
    val videoBitrateBps: Int = 0,
    /** Encoder target after adaptation. Equals the setting when ABR is idle. */
    val videoTargetBitrateBps: Int = 0,
    val audioBitrateBps: Int = 0,
    val fps: Float = 0f,
    val rttMs: Double = 0.0,
    /** Loss over the last sampling interval, 0 to 100. */
    val packetLossPercent: Float = 0f,
    val retransmittedPackets: Long = 0,
    val droppedFrames: Long = 0,
    val audioLevel: AudioLevel = AudioLevel(),
    /** Audio PTS minus video PTS at mux time, milliseconds. Positive means audio leads. */
    val avDriftMs: Float = 0f,
    val durationMs: Long = 0,
    val isRecording: Boolean = false,
)
