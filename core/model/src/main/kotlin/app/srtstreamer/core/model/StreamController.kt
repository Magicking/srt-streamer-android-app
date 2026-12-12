package app.srtstreamer.core.model

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the UI needs from the streaming engine, minus anything that touches Android types.
 * Camera preview and lens controls are exposed separately by the camera module.
 */
interface StreamController {
    val state: StateFlow<StreamState>
    val stats: StateFlow<StreamStats>
    val isMuted: StateFlow<Boolean>
    val events: SharedFlow<StreamEvent>

    /** Validates [settings] and starts streaming. Failures surface through [state]. */
    fun start(settings: AppSettings)

    fun stop()

    fun setMuted(muted: Boolean)
}
