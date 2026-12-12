package app.srtstreamer.ui.camera

/** Bottom of the meter scale. Anything quieter shows as an empty bar. */
const val METER_FLOOR_DB = -60f

/** From here up the bar is drawn in the warning colour. */
const val METER_WARN_DB = -12f

/** From here up the bar is drawn in the clipping colour. */
const val METER_CLIP_DB = -3f

/** Labelled marks on the scale. */
val METER_TICKS_DB = listOf(-48f, -36f, -24f, -12f, -3f)

/** Position on the meter, 0..1, linear in dB between [floorDb] and full scale. */
fun dbToMeterFraction(db: Float, floorDb: Float = METER_FLOOR_DB): Float {
    if (db.isNaN() || floorDb >= 0f) return 0f
    return ((db - floorDb) / -floorDb).coerceIn(0f, 1f)
}

/**
 * Peak marker that stays at the highest recent peak for [holdMs], then falls at
 * [decayDbPerSecond], so short peaks stay readable.
 */
class PeakHold(private val holdMs: Long = 1_000, private val decayDbPerSecond: Float = 20f) {
    private var heldDb = Float.NEGATIVE_INFINITY
    private var heldAtMs = 0L

    fun update(peakDb: Float, nowMs: Long): Float {
        val current = current(nowMs)
        if (peakDb >= current) {
            heldDb = peakDb
            heldAtMs = nowMs
            return peakDb
        }
        return current
    }

    private fun current(nowMs: Long): Float {
        val falling = nowMs - heldAtMs - holdMs
        return if (falling <= 0) heldDb else heldDb - decayDbPerSecond * falling / 1000f
    }
}
