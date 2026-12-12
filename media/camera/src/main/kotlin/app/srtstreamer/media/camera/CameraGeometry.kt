package app.srtstreamer.media.camera

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class LensFacing {
    BACK,
    FRONT;

    fun opposite(): LensFacing = if (this == BACK) FRONT else BACK
}

/** Pixel dimensions. Plain value type so the geometry code runs in JVM unit tests. */
data class PixelSize(val width: Int, val height: Int) {
    val swapped: PixelSize get() = PixelSize(height, width)
}

/** Rectangle in pixels, right and bottom exclusive (same convention as android.graphics.Rect). */
data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class FpsRange(val min: Int, val max: Int) {
    val isFixed: Boolean get() = min == max
}

/** What the engine needs to produce an upright stream for one display rotation. */
data class StreamOrientation(
    /**
     * Clockwise rotation that makes the raw camera buffer upright. A MediaCodec surface fed
     * directly by the camera receives the raw buffer, so the direct path is upright only when
     * this is 0.
     */
    val bufferRotationDegrees: Int,
    /** Size of the buffers the camera produces (sensor orientation, always landscape). */
    val cameraBufferSize: PixelSize,
    /** Size of the upright picture: [cameraBufferSize], swapped when the rotation is 90 or 270. */
    val uprightSize: PixelSize,
    /**
     * Clockwise rotation to apply to a SurfaceTexture image after its transform matrix. The
     * matrix already contains the sensor orientation, which leaves only the display rotation.
     */
    val textureRotationDegrees: Int,
    /**
     * True when a SurfaceTexture image is mirrored by the camera service (front lens) and must be
     * flipped back horizontally so that viewers of the stream do not see a mirror image.
     */
    val textureNeedsUnmirror: Boolean,
)

/** Rotation maths. Angles are degrees, multiples of 90, clockwise. */
object CameraOrientation {

    /** Converts `Display.getRotation()` / `Surface.ROTATION_*` (0..3) to degrees. */
    fun surfaceRotationToDegrees(surfaceRotation: Int): Int {
        require(surfaceRotation in 0..3) { "not a Surface.ROTATION_* value: $surfaceRotation" }
        return surfaceRotation * 90
    }

    /**
     * Clockwise rotation that makes the (unmirrored) sensor image upright for a display rotated
     * by [displayRotationDegrees] from its natural orientation.
     */
    fun relativeRotation(sensorOrientation: Int, displayRotationDegrees: Int, facing: LensFacing): Int {
        checkAngle(sensorOrientation)
        checkAngle(displayRotationDegrees)
        return when (facing) {
            LensFacing.BACK -> (sensorOrientation - displayRotationDegrees + 360) % 360
            LensFacing.FRONT -> (sensorOrientation + displayRotationDegrees) % 360
        }
    }

    fun swapsDimensions(rotationDegrees: Int): Boolean = rotationDegrees % 180 != 0

    fun rotatedSize(size: PixelSize, rotationDegrees: Int): PixelSize =
        if (swapsDimensions(rotationDegrees)) size.swapped else size

    fun streamOrientation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        facing: LensFacing,
        cameraBufferSize: PixelSize,
    ): StreamOrientation {
        val relative = relativeRotation(sensorOrientation, displayRotationDegrees, facing)
        return StreamOrientation(
            bufferRotationDegrees = relative,
            cameraBufferSize = cameraBufferSize,
            uprightSize = rotatedSize(cameraBufferSize, relative),
            textureRotationDegrees = (360 - displayRotationDegrees) % 360,
            textureNeedsUnmirror = facing == LensFacing.FRONT,
        )
    }

    private fun checkAngle(degrees: Int) {
        require(degrees in 0..270 && degrees % 90 == 0) { "angle must be 0, 90, 180 or 270: $degrees" }
    }
}

/** Tap-to-focus coordinate mapping. */
object FocusMetering {
    /** Side of the metering square, as a fraction of the shorter side of the visible region. */
    const val DEFAULT_SIZE_FRACTION = 0.15f

    /**
     * The part of [crop] that ends up in an output of aspect [aspectWidth]:[aspectHeight] (in
     * sensor orientation). The camera centre-crops the crop region to each output's aspect ratio.
     */
    fun visibleRegion(crop: PixelRect, aspectWidth: Int, aspectHeight: Int): PixelRect {
        require(aspectWidth > 0 && aspectHeight > 0) { "aspect must be positive" }
        val cropW = crop.width.toLong()
        val cropH = crop.height.toLong()
        return if (cropW * aspectHeight > cropH * aspectWidth) {
            val w = (cropH * aspectWidth / aspectHeight).toInt()
            val left = crop.left + (crop.width - w) / 2
            PixelRect(left, crop.top, left + w, crop.bottom)
        } else {
            val h = (cropW * aspectHeight / aspectWidth).toInt()
            val top = crop.top + (crop.height - h) / 2
            PixelRect(crop.left, top, crop.right, top + h)
        }
    }

    /**
     * Maps a point of the upright picture (0..1, origin top left) to normalized coordinates of the
     * sensor image. [rotationDegrees] is [CameraOrientation.relativeRotation]; [mirrored] says the
     * upright picture is shown mirrored (front camera preview).
     *
     * Returns `(u, v)` packed as a pair of floats in 0..1.
     */
    fun uprightToSensor(x: Float, y: Float, rotationDegrees: Int, mirrored: Boolean): Pair<Float, Float> {
        val px = (if (mirrored) 1f - x else x).coerceIn(0f, 1f)
        val py = y.coerceIn(0f, 1f)
        return when (rotationDegrees) {
            0 -> px to py
            90 -> py to 1f - px
            180 -> 1f - px to 1f - py
            270 -> 1f - py to px
            else -> throw IllegalArgumentException("angle must be 0, 90, 180 or 270: $rotationDegrees")
        }
    }

    /**
     * Metering square around a tapped point, in the coordinate system of [visible] (active array
     * pixels). The square is shifted to stay inside [visible].
     */
    fun meteringRect(
        x: Float,
        y: Float,
        rotationDegrees: Int,
        mirrored: Boolean,
        visible: PixelRect,
        sizeFraction: Float = DEFAULT_SIZE_FRACTION,
    ): PixelRect {
        require(visible.width > 0 && visible.height > 0) { "visible region is empty" }
        val (u, v) = uprightToSensor(x, y, rotationDegrees, mirrored)
        val side = max(1, (min(visible.width, visible.height) * sizeFraction.coerceIn(0.01f, 1f)).roundToInt())
        val centerX = visible.left + (u * visible.width).roundToInt()
        val centerY = visible.top + (v * visible.height).roundToInt()
        val left = (centerX - side / 2).coerceIn(visible.left, visible.right - side)
        val top = (centerY - side / 2).coerceIn(visible.top, visible.bottom - side)
        return PixelRect(left, top, left + side, top + side)
    }
}

object ZoomMath {
    fun clampRatio(ratio: Float, minRatio: Float, maxRatio: Float): Float =
        if (ratio.isNaN()) minRatio else ratio.coerceIn(minRatio, max(minRatio, maxRatio))

    /**
     * Centred crop region for a digital zoom [ratio] (1 or more) on an active array of size
     * [activeArray]. Coordinates are relative to the top left of the active array, which is what
     * `SCALER_CROP_REGION` expects.
     */
    fun cropRegion(activeArray: PixelSize, ratio: Float): PixelRect {
        val r = if (ratio.isNaN() || ratio < 1f) 1f else ratio
        val w = max(1, (activeArray.width / r).roundToInt()).coerceAtMost(activeArray.width)
        val h = max(1, (activeArray.height / r).roundToInt()).coerceAtMost(activeArray.height)
        val left = (activeArray.width - w) / 2
        val top = (activeArray.height - h) / 2
        return PixelRect(left, top, left + w, top + h)
    }
}

/** Picks the offset between two clocks from the pair of readings taken closest together. */
object ClockOffsetSampler {
    /**
     * Returns the nanoseconds to add to a [sourceClock] time to land on [sessionClock]. Reads the
     * session clock before and after each source reading and keeps the round with the smallest
     * window, which bounds the error by half that window.
     */
    fun sample(sessionClock: () -> Long, sourceClock: () -> Long, rounds: Int = 5): Long {
        require(rounds > 0) { "rounds must be positive" }
        var bestWindow = Long.MAX_VALUE
        var bestOffset = 0L
        repeat(rounds) {
            val before = sessionClock()
            val source = sourceClock()
            val after = sessionClock()
            val window = after - before
            if (window in 0 until bestWindow) {
                bestWindow = window
                bestOffset = before + window / 2 - source
            }
        }
        return bestOffset
    }
}
