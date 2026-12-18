package app.srtstreamer.media.tsmux

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.VideoCodec

/**
 * Which tracks the stream carries and how its clock references are spaced.
 *
 * @param hasVideo carry a video track on [Ts.VIDEO_PID]; it is also the PCR PID.
 * @param videoCodec H.264 (stream type 0x1B) or H.265 (stream type 0x24).
 * @param hasAudio carry an AAC track on [Ts.AUDIO_PID]; in audio-only mode it is the PCR PID.
 * @param pcrLeadUs how far PTS/DTS run ahead of the PCR. The PCR follows the highest DTS seen on
 *   either track, so this must exceed the worst arrival skew between the audio and video encoders.
 * @param psiIntervalUs PAT/PMT are repeated with the first frame that arrives at least this long
 *   (on the frame timeline) after the previous PAT/PMT. Frames arrive every ~20 ms, which keeps the
 *   real interval at or below ~100 ms with the default.
 * @param pcrIntervalUs upper bound for the PCR spacing on the frame timeline.
 */
class TsMuxerConfig(
    val hasVideo: Boolean = true,
    val hasAudio: Boolean = true,
    val pcrLeadUs: Long = 200_000,
    val psiIntervalUs: Long = 80_000,
    val pcrIntervalUs: Long = 40_000,
    val videoCodec: VideoCodec = VideoCodec.H264,
) {
    init {
        require(hasVideo || hasAudio) { "At least one track is required" }
        require(pcrLeadUs >= 0 && psiIntervalUs > 0 && pcrIntervalUs > 0)
    }
}

/** Receives muxed output, one SRT payload per call. */
fun interface TsChunkSink {
    /**
     * [length] is a multiple of 188 and at most [Ts.MAX_CHUNK_BYTES]. [buffer] is reused by the
     * muxer as soon as this returns, so copy what must outlive the call. Called on whichever thread
     * delivered the frame, with the muxer lock held: do not block, do not call back into the muxer,
     * and do not throw (an exception here would leave a PES half written).
     */
    fun onChunk(buffer: ByteArray, offset: Int, length: Int)
}

/**
 * Live MPEG-TS muxer for one H.264 and/or one AAC-LC track.
 *
 * Thread-safe: [onFrame] and [forcePsi] may be called from any thread; calls are serialized, so the
 * sink sees whole PES packets of one track at a time. Every frame is packetized and flushed before
 * [onFrame] returns; nothing is held back waiting for more data.
 */
class TsMuxer(private val config: TsMuxerConfig, private val sink: TsChunkSink) : FrameSink {

    private val lock = Any()

    private val chunk = ByteArray(Ts.MAX_CHUNK_BYTES)
    private var chunkLength = 0
    private var scratch = ByteArray(64 * 1024)

    private val patPacket = Psi.patPacket()
    private val pmtPacket = Psi.pmtPacket(config.hasVideo, config.hasAudio, config.videoCodec)
    private val hevc = config.videoCodec == VideoCodec.H265
    private val aud = if (hevc) HEVC_AUD else AUD
    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0
    private var audioCc = 0

    private var videoConfig: ByteArray? = null
    private var adts: AdtsHeader? = null
    private var videoStarted = false

    /** Highest DTS seen on either track: the "now" that PCR and the PSI/PCR intervals run on. */
    private var timelineUs = 0L
    private var timelineValid = false
    private var lastPsiUs = 0L
    private var psiSent = false
    private var lastPcrUs = 0L
    private var pcrSent = false

    // Result of the last scanVideo() call.
    private var scanHasAud = false
    private var scanAudEnd = 0
    private var scanHasParameterSets = false
    private var scanIsIdr = false

    /**
     * Frames discarded instead of muxed: a track that is not configured, audio before its config,
     * video before the first keyframe, empty or oversized access units.
     */
    @Volatile
    var droppedFrames: Long = 0
        private set

    /**
     * Muxes one frame and flushes it to the sink. Config frames are cached, not emitted.
     *
     * @throws IllegalArgumentException for an audio config that is not ADTS-compatible AAC.
     */
    override fun onFrame(frame: EncodedFrame) {
        synchronized(lock) {
            try {
                when (frame.track) {
                    TrackType.VIDEO -> when {
                        !config.hasVideo -> if (!frame.isConfig) droppedFrames++
                        frame.isConfig -> videoConfig = copyVideoConfig(frame)
                        else -> writeVideo(frame)
                    }
                    TrackType.AUDIO -> when {
                        !config.hasAudio -> if (!frame.isConfig) droppedFrames++
                        frame.isConfig -> adts = AdtsHeader.fromAudioSpecificConfig(frame.data)
                        else -> writeAudio(frame)
                    }
                }
                flushChunk()
            } finally {
                chunkLength = 0
            }
        }
    }

    /**
     * Emits PAT and PMT now and flushes them. Call after a reconnect so a receiver that joins
     * mid-stream can lock on without waiting for the next periodic repeat.
     */
    fun forcePsi() {
        synchronized(lock) {
            try {
                writePsi()
                flushChunk()
            } finally {
                chunkLength = 0
            }
        }
    }

    // ---------------------------------------------------------------- video

    private fun copyVideoConfig(frame: EncodedFrame): ByteArray? {
        val data = frame.data
        val n = data.remaining()
        if (n == 0) return videoConfig
        val out = ByteArray(n)
        val pos = data.position()
        data.get(out)
        data.position(pos)
        return out
    }

    private fun writeVideo(frame: EncodedFrame) {
        val data = frame.data
        val length = data.remaining()
        if (length == 0) {
            droppedFrames++
            return
        }
        val cfg = videoConfig
        // Room in front of the frame for everything that may be prepended, so it is copied once.
        val reserve = MAX_PES_HEADER + aud.size + (cfg?.size ?: 0)
        ensureScratch(reserve + length)
        val buf = scratch
        val pos = data.position()
        data.get(buf, reserve, length)
        data.position(pos)

        var start = reserve
        val end = reserve + length
        scanVideo(buf, start, end)
        val keyFrame = frame.isKeyFrame || scanIsIdr
        if (!videoStarted) {
            if (!keyFrame) {
                droppedFrames++
                return
            }
            videoStarted = true
        }

        var hasAud = scanHasAud
        if (keyFrame && cfg != null && !scanHasParameterSets) {
            if (hasAud) {
                // The delimiter must stay first: drop the encoder's and write ours before the
                // parameter sets.
                start = scanAudEnd
                hasAud = false
            }
            start -= cfg.size
            cfg.copyInto(buf, start)
        }
        if (!hasAud) {
            start -= aud.size
            aud.copyInto(buf, start)
        }
        if (start == end) {
            droppedFrames++
            return
        }

        val pts = TsTime.usTo90k(frame.ptsUs + config.pcrLeadUs)
        val dts = TsTime.usTo90k(frame.dtsUs + config.pcrLeadUs)
        val withDts = dts != pts
        start -= if (withDts) 19 else 14
        buf[start] = 0
        buf[start + 1] = 0
        buf[start + 2] = 1
        buf[start + 3] = Ts.VIDEO_STREAM_ID.toByte()
        buf[start + 4] = 0 // PES_packet_length 0: unbounded, allowed for video
        buf[start + 5] = 0
        buf[start + 6] = 0x84.toByte() // '10', data_alignment_indicator
        if (withDts) {
            buf[start + 7] = 0xC0.toByte()
            buf[start + 8] = 10
            TsTime.writePesTimestamp(buf, start + 9, 0x3, pts)
            TsTime.writePesTimestamp(buf, start + 14, 0x1, dts)
        } else {
            buf[start + 7] = 0x80.toByte()
            buf[start + 8] = 5
            TsTime.writePesTimestamp(buf, start + 9, 0x2, pts)
        }

        advanceTimeline(frame.dtsUs)
        if (keyFrame || psiDue()) writePsi()
        writePes(Ts.VIDEO_PID, buf, start, end - start, withPcr = true, randomAccess = keyFrame)
    }

    /**
     * Looks at the NAL units in front of the first slice: is the first one an access unit
     * delimiter, are all parameter sets present, is the first slice a random access point (IDR
     * for H.264, IRAP for H.265). Stops at the first slice so the cost does not grow with the
     * frame size.
     */
    private fun scanVideo(buf: ByteArray, start: Int, end: Int) {
        scanHasAud = false
        scanAudEnd = end
        scanHasParameterSets = false
        scanIsIdr = false
        var paramsSeen = 0
        var sc = findStartCode(buf, start, end)
        var first = true
        while (sc >= 0 && sc + 3 < end) {
            val header = buf[sc + 3].toInt()
            val type = if (hevc) (header shr 1) and 0x3F else header and 0x1F
            if (if (hevc) type <= 31 else type in 1..5) {
                scanIsIdr = if (hevc) type in 16..23 else type == 5
                return
            }
            paramsSeen = paramsSeen or when {
                hevc && type == 32 -> 1
                hevc && type == 33 -> 2
                hevc && type == 34 -> 4
                !hevc && type == 7 -> 2
                !hevc && type == 8 -> 4
                else -> 0
            }
            scanHasParameterSets = paramsSeen == (if (hevc) 7 else 6)
            val next = findStartCode(buf, sc + 3, end)
            if (first && type == (if (hevc) 35 else 9)) {
                scanHasAud = true
                scanAudEnd = if (next >= 0) next else end
            }
            first = false
            sc = next
        }
    }

    /** Index of the next 00 00 01 in [from, end), or -1. A 4-byte start code is found at its second byte. */
    private fun findStartCode(buf: ByteArray, from: Int, end: Int): Int {
        var i = from
        val last = end - 3
        while (i <= last) {
            val b2 = buf[i + 2].toInt()
            if (b2 > 1 || b2 < 0) {
                i += 3
            } else if (b2 == 1) {
                if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) return i
                i += 3
            } else {
                i++
            }
        }
        return -1
    }

    // ---------------------------------------------------------------- audio

    private fun writeAudio(frame: EncodedFrame) {
        val header = adts
        val data = frame.data
        val length = data.remaining()
        if (header == null || length == 0 || length > AdtsHeader.MAX_PAYLOAD) {
            droppedFrames++
            return
        }
        val total = AUDIO_PES_HEADER + AdtsHeader.SIZE + length
        ensureScratch(total)
        val buf = scratch
        val pesLength = total - 6
        buf[0] = 0
        buf[1] = 0
        buf[2] = 1
        buf[3] = Ts.AUDIO_STREAM_ID.toByte()
        buf[4] = (pesLength shr 8).toByte()
        buf[5] = pesLength.toByte()
        buf[6] = 0x84.toByte() // '10', data_alignment_indicator
        buf[7] = 0x80.toByte() // PTS only
        buf[8] = 5
        TsTime.writePesTimestamp(buf, 9, 0x2, TsTime.usTo90k(frame.ptsUs + config.pcrLeadUs))
        header.write(buf, AUDIO_PES_HEADER, length)
        val pos = data.position()
        data.get(buf, AUDIO_PES_HEADER + AdtsHeader.SIZE, length)
        data.position(pos)

        advanceTimeline(frame.dtsUs)
        if (psiDue()) writePsi()
        if (config.hasVideo) {
            // The PCR lives on the video PID. Audio arrives more regularly than video, so it is the
            // audio path that fills in a PCR whenever waiting one more audio frame would be too long.
            if (!pcrSent || timelineUs - lastPcrUs + header.frameDurationUs > config.pcrIntervalUs) {
                writePcrOnlyPacket()
            }
            writePes(Ts.AUDIO_PID, buf, 0, total, withPcr = false, randomAccess = true)
        } else {
            writePes(Ts.AUDIO_PID, buf, 0, total, withPcr = true, randomAccess = true)
        }
    }

    // ---------------------------------------------------------------- TS layer

    private fun advanceTimeline(dtsUs: Long) {
        if (!timelineValid || dtsUs > timelineUs) {
            timelineUs = dtsUs
            timelineValid = true
        }
    }

    private fun psiDue(): Boolean = !psiSent || timelineUs - lastPsiUs >= config.psiIntervalUs

    private fun writePsi() {
        var p = nextPacket()
        patPacket.copyInto(chunk, p)
        chunk[p + 3] = (0x10 or patCc).toByte()
        patCc = (patCc + 1) and 0x0F
        packetDone()
        p = nextPacket()
        pmtPacket.copyInto(chunk, p)
        chunk[p + 3] = (0x10 or pmtCc).toByte()
        pmtCc = (pmtCc + 1) and 0x0F
        packetDone()
        lastPsiUs = timelineUs
        psiSent = true
    }

    /** Adaptation-field-only packet on the video PID; it carries no payload, so the counter stays. */
    private fun writePcrOnlyPacket() {
        val p = nextPacket()
        val out = chunk
        out[p] = Ts.SYNC_BYTE.toByte()
        out[p + 1] = (Ts.VIDEO_PID shr 8).toByte()
        out[p + 2] = Ts.VIDEO_PID.toByte()
        out[p + 3] = (0x20 or ((videoCc - 1) and 0x0F)).toByte()
        out[p + 4] = 183.toByte()
        out[p + 5] = 0x10 // PCR flag
        TsTime.writePcr(out, p + 6, timelineUs)
        java.util.Arrays.fill(out, p + 12, p + Ts.PACKET_SIZE, 0xFF.toByte())
        packetDone()
        lastPcrUs = timelineUs
        pcrSent = true
    }

    private fun writePes(pid: Int, data: ByteArray, offset: Int, length: Int, withPcr: Boolean, randomAccess: Boolean) {
        var cc = if (pid == Ts.VIDEO_PID) videoCc else audioCc
        var pos = offset
        var remaining = length
        var first = true
        val out = chunk
        while (remaining > 0) {
            val p = nextPacket()
            var flags = 0
            if (first) {
                if (randomAccess) flags = flags or 0x40
                if (withPcr) flags = flags or 0x10
            }
            // Adaptation field: [length byte][flags byte][PCR][stuffing]. afBody counts flags + PCR.
            var hasAf = flags != 0
            var afBody = if (hasAf) 1 + (if (withPcr) 6 else 0) else 0
            var stuffing = 0
            val capacity = 184 - (if (hasAf) 1 + afBody else 0)
            if (remaining < capacity) {
                stuffing = capacity - remaining
                if (!hasAf) {
                    hasAf = true
                    stuffing-- // the length byte itself
                    if (stuffing > 0) {
                        afBody = 1
                        stuffing--
                    }
                }
            }
            out[p] = Ts.SYNC_BYTE.toByte()
            out[p + 1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            out[p + 2] = pid.toByte()
            out[p + 3] = ((if (hasAf) 0x30 else 0x10) or cc).toByte()
            cc = (cc + 1) and 0x0F
            var w = p + 4
            if (hasAf) {
                out[w++] = (afBody + stuffing).toByte()
                if (afBody > 0) {
                    out[w++] = flags.toByte()
                    if (flags and 0x10 != 0) {
                        TsTime.writePcr(out, w, timelineUs)
                        w += 6
                    }
                }
                if (stuffing > 0) {
                    java.util.Arrays.fill(out, w, w + stuffing, 0xFF.toByte())
                    w += stuffing
                }
            }
            val n = p + Ts.PACKET_SIZE - w
            System.arraycopy(data, pos, out, w, n)
            pos += n
            remaining -= n
            first = false
            // Stored before the flush so the counters match what was emitted even if the sink throws.
            if (pid == Ts.VIDEO_PID) videoCc = cc else audioCc = cc
            packetDone()
        }
        if (withPcr) {
            lastPcrUs = timelineUs
            pcrSent = true
        }
    }

    /** Offset in [chunk] of the next packet to fill. There is always room: full chunks are flushed in [packetDone]. */
    private fun nextPacket(): Int = chunkLength

    private fun packetDone() {
        chunkLength += Ts.PACKET_SIZE
        if (chunkLength == Ts.MAX_CHUNK_BYTES) flushChunk()
    }

    private fun flushChunk() {
        val n = chunkLength
        if (n == 0) return
        chunkLength = 0
        sink.onChunk(chunk, 0, n)
    }

    private fun ensureScratch(size: Int) {
        if (scratch.size < size) scratch = ByteArray(maxOf(size, scratch.size * 2))
    }

    private companion object {
        const val MAX_PES_HEADER = 19
        const val AUDIO_PES_HEADER = 14

        /** Access unit delimiter, primary_pic_type 7 (any slice type). */
        val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

        /** H.265 access unit delimiter (NAL type 35), pic_type 2 (any slice type). */
        val HEVC_AUD = byteArrayOf(0, 0, 0, 1, 0x46, 0x01, 0x50)
    }
}
