package app.srtstreamer.recording

import app.srtstreamer.core.model.VideoCodec

/**
 * The seam between the recording pipeline and Android: one output file plus its muxer.
 * All calls come from the single writer thread. Any method may throw; the pipeline then calls
 * [close] once and reports the failure.
 */
internal interface RecordingTarget {
    /** Name the user will see, which can differ from the requested one if it had to be made unique. */
    val displayName: String

    /**
     * [csd] is the codec-specific data from [AnnexB.trackCsd]: SPS and PPS for H.264, one
     * VPS+SPS+PPS buffer for H.265, each unit behind a 4-byte start code. Returns the track index.
     */
    fun addVideoTrack(codec: VideoCodec, csd: List<ByteArray>, width: Int, height: Int): Int

    /** [audioSpecificConfig] is the raw AAC AudioSpecificConfig. Returns the muxer track index. */
    fun addAudioTrack(audioSpecificConfig: ByteArray, sampleRate: Int, channelCount: Int): Int

    /** Starts the muxer. [rotationDegrees] is 0, 90, 180 or 270 and only matters with a video track. */
    fun start(rotationDegrees: Int)

    fun writeSample(trackIndex: Int, data: ByteArray, ptsUs: Long, keyFrame: Boolean)

    /** Free bytes on the volume being written to, or null when unknown. */
    fun freeSpaceBytes(): Long?

    /**
     * Stops and releases the muxer. With [keep] the file is finalized and published; without it
     * the file is removed. Throws if a kept file could not be finalized, in which case the file
     * has been removed.
     */
    fun close(keep: Boolean)
}

internal fun interface RecordingTargetFactory {
    /** Creates the output file. Called on the writer thread; may throw. */
    fun open(fileName: String, audioOnly: Boolean): RecordingTarget
}
