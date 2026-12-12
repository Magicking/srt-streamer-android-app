package app.srtstreamer.media.encoder

/**
 * The two-byte AudioSpecificConfig of plain AAC-LC (ISO/IEC 14496-3): 5 bits object type, 4 bits
 * sampling frequency index, 4 bits channel configuration, 3 bits GASpecificConfig (all zero:
 * 1024-sample frames, no core coder dependency, no extension).
 */
object AudioAacConfig {
    const val OBJECT_TYPE_AAC_LC = 2
    const val SAMPLES_PER_FRAME = 1024

    private val SAMPLE_RATES = intArrayOf(
        96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350,
    )

    data class Info(val objectType: Int, val sampleRate: Int, val channelCount: Int)

    /** Index of [sampleRate] in the standard table, or -1 when it is not a standard rate. */
    fun sampleRateIndex(sampleRate: Int): Int = SAMPLE_RATES.indexOf(sampleRate)

    /** Builds the config for AAC-LC at a standard [sampleRate] with 1 to 6 channels. */
    fun build(sampleRate: Int, channelCount: Int): ByteArray {
        val index = sampleRateIndex(sampleRate)
        require(index >= 0) { "not a standard AAC sample rate: $sampleRate" }
        require(channelCount in 1..6) { "unsupported channel count: $channelCount" }
        val bits = (OBJECT_TYPE_AAC_LC shl 11) or (index shl 7) or (channelCount shl 3)
        return byteArrayOf((bits shr 8).toByte(), bits.toByte())
    }

    /**
     * Reads the leading fields of a config. Returns null when it is too short or uses a form this
     * app never produces (escaped object type, explicit sample rate).
     */
    fun parse(config: ByteArray): Info? {
        if (config.size < 2) return null
        val bits = ((config[0].toInt() and 0xFF) shl 8) or (config[1].toInt() and 0xFF)
        val objectType = bits shr 11
        val index = (bits shr 7) and 0x0F
        val channels = (bits shr 3) and 0x0F
        if (objectType == 31 || index >= SAMPLE_RATES.size) return null
        return Info(objectType, SAMPLE_RATES[index], channels)
    }
}

/**
 * Presentation times of the PCM buffers handed to the encoder, in order, waiting for their access
 * units to come out. Fixed capacity; when full the oldest entry is dropped. Thread-safe; no
 * allocation after construction.
 */
class AudioPtsQueue(capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0)
    }

    private val values = LongArray(capacity)
    private var head = 0
    private var count = 0

    val size: Int @Synchronized get() = count

    @Synchronized
    fun push(ptsUs: Long) {
        if (count == values.size) {
            head = (head + 1) % values.size
            count--
        }
        values[(head + count) % values.size] = ptsUs
        count++
    }

    /** Removes and returns the oldest entry, or [EMPTY] when there is none. */
    @Synchronized
    fun poll(): Long {
        if (count == 0) return EMPTY
        val value = values[head]
        head = (head + 1) % values.size
        count--
        return value
    }

    /** Takes back the newest entry (the buffer it belonged to was not queued after all). */
    @Synchronized
    fun removeNewest() {
        if (count > 0) count--
    }

    @Synchronized
    fun clear() {
        head = 0
        count = 0
    }

    companion object {
        const val EMPTY = Long.MIN_VALUE
        const val DEFAULT_CAPACITY = 128
    }
}
