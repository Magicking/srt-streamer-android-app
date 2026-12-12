package app.srtstreamer.ui.camera

/** Where the upright picture is drawn, in container pixels. May extend past the container (crop). */
data class PictureRect(val left: Float, val top: Float, val width: Float, val height: Float)

data class NormalizedPoint(val x: Float, val y: Float)

enum class ScaleMode {
    /** Whole picture visible, bars on two sides. */
    FIT,

    /** Container filled, picture cut on two sides. */
    CROP,
}

/**
 * Centres a picture of [aspectRatio] (width over height) in the container. With an unknown ratio
 * (0 or less) or an empty container the picture is taken to fill the container.
 */
fun pictureRect(containerWidth: Float, containerHeight: Float, aspectRatio: Float, mode: ScaleMode): PictureRect {
    if (containerWidth <= 0f || containerHeight <= 0f || aspectRatio <= 0f || aspectRatio.isNaN()) {
        return PictureRect(0f, 0f, containerWidth.coerceAtLeast(0f), containerHeight.coerceAtLeast(0f))
    }
    val containerRatio = containerWidth / containerHeight
    val widthBound = when (mode) {
        ScaleMode.FIT -> aspectRatio >= containerRatio
        ScaleMode.CROP -> aspectRatio <= containerRatio
    }
    val width: Float
    val height: Float
    if (widthBound) {
        width = containerWidth
        height = containerWidth / aspectRatio
    } else {
        height = containerHeight
        width = containerHeight * aspectRatio
    }
    return PictureRect((containerWidth - width) / 2f, (containerHeight - height) / 2f, width, height)
}

/**
 * A tap in container pixels as 0..1 across the whole picture, undoing the letterbox or crop that
 * [rect] describes. Null when the tap is outside the picture (on a letterbox bar).
 */
fun tapToPicture(tapX: Float, tapY: Float, rect: PictureRect): NormalizedPoint? {
    if (rect.width <= 0f || rect.height <= 0f) return null
    val x = (tapX - rect.left) / rect.width
    val y = (tapY - rect.top) / rect.height
    if (x < 0f || x > 1f || y < 0f || y > 1f) return null
    return NormalizedPoint(x, y)
}

/** Zoom after a pinch step of [factor], kept inside the lens range. */
fun nextZoom(current: Float, factor: Float, minZoom: Float, maxZoom: Float): Float {
    val high = maxOf(minZoom, maxZoom)
    if (factor.isNaN() || factor <= 0f) return current.coerceIn(minZoom, high)
    return (current * factor).coerceIn(minZoom, high)
}
