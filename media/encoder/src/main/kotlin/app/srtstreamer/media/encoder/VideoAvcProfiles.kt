package app.srtstreamer.media.encoder

/**
 * AVC profile and level choices. Values are the `MediaCodecInfo.CodecProfileLevel` constants,
 * repeated here so the logic runs in JVM unit tests.
 */
object VideoAvcProfiles {
    const val PROFILE_BASELINE = 0x01
    const val PROFILE_MAIN = 0x02
    const val PROFILE_HIGH = 0x08

    const val LEVEL_3 = 0x100
    const val LEVEL_3_1 = 0x200
    const val LEVEL_3_2 = 0x400
    const val LEVEL_4 = 0x800
    const val LEVEL_4_1 = 0x1000
    const val LEVEL_4_2 = 0x2000
    const val LEVEL_5 = 0x4000
    const val LEVEL_5_1 = 0x8000
    const val LEVEL_5_2 = 0x10000

    private class Limit(val level: Int, val maxMbPerSec: Long, val maxFrameMbs: Long, val maxKbps: Long)

    // H.264 Table A-1; bitrates are for Baseline and Main, High gets 1.25 times as much.
    private val LIMITS = listOf(
        Limit(LEVEL_3, 40_500, 1_620, 10_000),
        Limit(LEVEL_3_1, 108_000, 3_600, 14_000),
        Limit(LEVEL_3_2, 216_000, 5_120, 20_000),
        Limit(LEVEL_4, 245_760, 8_192, 20_000),
        Limit(LEVEL_4_1, 245_760, 8_192, 50_000),
        Limit(LEVEL_4_2, 522_240, 8_704, 50_000),
        Limit(LEVEL_5, 589_824, 22_080, 135_000),
        Limit(LEVEL_5_1, 983_040, 36_864, 240_000),
        Limit(LEVEL_5_2, 2_073_600, 36_864, 240_000),
    )

    /** Profiles to try, best first: High, Main, Baseline, limited to what the codec lists. */
    fun preferenceOrder(supported: Collection<Int>): List<Int> =
        listOf(PROFILE_HIGH, PROFILE_MAIN, PROFILE_BASELINE).filter { it in supported }

    /** Lowest level that fits the stream. Tops out at 5.2. */
    fun requiredLevel(width: Int, height: Int, fps: Int, bitrateBps: Int, profile: Int): Int {
        val frameMbs = ((width + 15) / 16).toLong() * ((height + 15) / 16)
        val mbPerSec = frameMbs * fps
        val kbps = bitrateBps / 1000L
        return LIMITS.firstOrNull {
            val maxKbps = if (profile == PROFILE_HIGH) it.maxKbps * 5 / 4 else it.maxKbps
            frameMbs <= it.maxFrameMbs && mbPerSec <= it.maxMbPerSec && kbps <= maxKbps
        }?.level ?: LEVEL_5_2
    }

    /**
     * The level to configure: the required one, capped at the highest the codec lists for the
     * profile ([maxSupportedLevel], 0 when unknown).
     */
    fun levelToRequest(requiredLevel: Int, maxSupportedLevel: Int): Int =
        if (maxSupportedLevel in 1 until requiredLevel) maxSupportedLevel else requiredLevel
}

/** Geometry of the GL pass in [VideoSurfaceRotator]. */
object VideoRotationMath {
    /**
     * Column-major 4x4 matrix for the quad's clip-space positions: rotates the picture clockwise
     * by [rotationDegrees] (a multiple of 90) as seen by the viewer, then flips it horizontally
     * when [mirror] is set.
     */
    fun positionMatrix(rotationDegrees: Int, mirror: Boolean): FloatArray {
        require(rotationDegrees in 0..270 && rotationDegrees % 90 == 0) { "rotation must be 0, 90, 180 or 270" }
        val cos = floatArrayOf(1f, 0f, -1f, 0f)[rotationDegrees / 90]
        val sin = floatArrayOf(0f, 1f, 0f, -1f)[rotationDegrees / 90]
        val flip = if (mirror) -1f else 1f
        // Clip space has y up: clockwise is x' = x cos + y sin, y' = -x sin + y cos.
        return floatArrayOf(
            cos * flip, -sin, 0f, 0f,
            sin * flip, cos, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
    }

    /** Applies [matrix] to a clip-space point; for tests and debugging. */
    fun transform(matrix: FloatArray, x: Float, y: Float): Pair<Float, Float> =
        (matrix[0] * x + matrix[4] * y + matrix[12]) to (matrix[1] * x + matrix[5] * y + matrix[13])
}
