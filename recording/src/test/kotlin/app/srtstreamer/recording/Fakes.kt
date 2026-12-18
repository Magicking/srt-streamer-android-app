package app.srtstreamer.recording

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.TrackType
import java.io.IOException
import java.nio.ByteBuffer

internal fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

internal val SC4 = bytes(0, 0, 0, 1)
internal val SC3 = bytes(0, 0, 1)
internal val SPS = bytes(0x67, 0x42, 0xC0, 0x1F, 0xDA)
internal val PPS = bytes(0x68, 0xCE, 0x3C, 0x80)
internal val SEI = bytes(0x06, 0x05, 0x04, 0xAA, 0x80)
internal val AUD = bytes(0x09, 0xF0)
internal val IDR = bytes(0x65, 0x88, 0x84, 0x21, 0xA0)
internal val SLICE = bytes(0x41, 0x9A, 0x24, 0x6C)
internal val ASC = bytes(0x11, 0x90)

internal fun videoConfig() = QueuedFrame(TrackType.VIDEO, SC4 + SPS + SC4 + PPS, 0, isKeyFrame = false, isConfig = true)
internal fun audioConfig() = QueuedFrame(TrackType.AUDIO, ASC, 0, isKeyFrame = false, isConfig = true)
internal fun key(ptsUs: Long, data: ByteArray = SC4 + IDR) = QueuedFrame(TrackType.VIDEO, data, ptsUs, true, false)
internal fun delta(ptsUs: Long, data: ByteArray = SC4 + SLICE) = QueuedFrame(TrackType.VIDEO, data, ptsUs, false, false)
internal fun audio(ptsUs: Long) = QueuedFrame(TrackType.AUDIO, bytes(0x21, 0x10, 0x04), ptsUs, true, false)

internal fun QueuedFrame.encoded() = EncodedFrame(track, ByteBuffer.wrap(data), ptsUs, ptsUs, isKeyFrame, isConfig)

internal class FakeTarget(override val displayName: String = "SRT_test.mp4") : RecordingTarget {
    data class Sample(val track: Int, val data: ByteArray, val ptsUs: Long, val keyFrame: Boolean)

    val samples = ArrayList<Sample>()
    val calls = ArrayList<String>()
    var videoFormat: List<Any>? = null
    var audioFormat: List<Any>? = null
    var rotation: Int? = null
    var closedKeep: Boolean? = null
    var closeCount = 0
    var freeBytes: Long? = null
    var failOnWriteNumber = -1
    var failOnClose = false

    @Volatile var writeGate: java.util.concurrent.CountDownLatch? = null

    var videoCodec: app.srtstreamer.core.model.VideoCodec? = null
    val videoTrack = 0
    val audioTrack = 1

    override fun addVideoTrack(codec: app.srtstreamer.core.model.VideoCodec, csd: List<ByteArray>, width: Int, height: Int): Int {
        calls += "addVideo"
        videoCodec = codec
        videoFormat = csd.map { it.toList() } + listOf(width, height)
        return videoTrack
    }

    override fun addAudioTrack(audioSpecificConfig: ByteArray, sampleRate: Int, channelCount: Int): Int {
        calls += "addAudio"
        audioFormat = listOf(audioSpecificConfig.toList(), sampleRate, channelCount)
        return audioTrack
    }

    override fun start(rotationDegrees: Int) {
        calls += "start"
        rotation = rotationDegrees
    }

    override fun writeSample(trackIndex: Int, data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        check("start" in calls) { "write before start" }
        writeGate?.await()
        if (samples.size + 1 == failOnWriteNumber) throw IOException("disk error")
        samples.lastOrNull { it.track == trackIndex }?.let {
            check(ptsUs > it.ptsUs) { "non-increasing timestamp on track $trackIndex" }
        }
        check(ptsUs >= 0) { "negative timestamp" }
        samples += Sample(trackIndex, data, ptsUs, keyFrame)
    }

    override fun freeSpaceBytes(): Long? = freeBytes

    override fun close(keep: Boolean) {
        closeCount++
        closedKeep = keep
        if (failOnClose) throw IOException("stop failed")
    }

    fun pts(track: Int) = samples.filter { it.track == track }.map { it.ptsUs }
}
