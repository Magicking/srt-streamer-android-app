package app.srtstreamer.ui.settings

import app.srtstreamer.core.model.Resolution
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing

/** Which of the device's lenses can capture each resolution and frame rate. */
data class ModeSupportTable(private val lenses: Map<LensFacing, LensCapabilities>) {
    val lensCount: Int get() = lenses.size

    fun supportingLenses(resolution: Resolution, fps: Int): Set<LensFacing> =
        lenses.filterValues { it.isSupported(resolution, fps) }.keys

    /** Supported when any lens can do it. With no lens data nothing is ruled out. */
    fun isSupported(resolution: Resolution, fps: Int): Boolean =
        lenses.isEmpty() || supportingLenses(resolution, fps).isNotEmpty()

    /** The single lens that supports the mode when the device has others that do not; else null. */
    fun onlyLens(resolution: Resolution, fps: Int): LensFacing? {
        val supporting = supportingLenses(resolution, fps)
        return if (lenses.size > 1 && supporting.size == 1) supporting.first() else null
    }
}
