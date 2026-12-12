package app.srtstreamer.ui

import app.srtstreamer.core.model.OrientationLock

/** What the activity should ask the system for; mapped to `ActivityInfo` constants by the activity. */
enum class OrientationRequest {
    /** Follow the sensor and the user's auto-rotate setting. */
    FOLLOW_SYSTEM,
    PORTRAIT,

    /** Either landscape direction. */
    LANDSCAPE,

    /** Stay exactly as the screen is now. */
    LOCK_CURRENT,
}

/**
 * A stream's orientation is fixed when it starts, so while one is active the activity stays as it
 * is whatever the setting says; otherwise the setting decides.
 */
fun orientationRequest(lock: OrientationLock, streamActive: Boolean): OrientationRequest = when {
    streamActive -> OrientationRequest.LOCK_CURRENT
    else -> when (lock) {
        OrientationLock.AUTO -> OrientationRequest.FOLLOW_SYSTEM
        OrientationLock.PORTRAIT -> OrientationRequest.PORTRAIT
        OrientationLock.LANDSCAPE -> OrientationRequest.LANDSCAPE
    }
}

/** `Surface.ROTATION_*` (0..3) to the degrees the engine expects. */
fun surfaceRotationToDegrees(rotation: Int): Int = when (rotation) {
    1 -> 90
    2 -> 180
    3 -> 270
    else -> 0
}
