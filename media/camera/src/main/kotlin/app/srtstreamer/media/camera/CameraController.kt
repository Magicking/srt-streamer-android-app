package app.srtstreamer.media.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.StreamError
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface CameraState {
    /** No camera is held. Initial state, and the state after [CameraController.stop]. */
    data object Closed : CameraState

    data class Opening(val facing: LensFacing) : CameraState

    /**
     * The device is open. Frames flow to the attached targets; with neither attached the device is
     * held open but idle.
     */
    data class Opened(
        val lens: LensCapabilities,
        /** The AE range in use, or null when the lens offers none for the requested rate. */
        val fpsRange: FpsRange?,
        val previewAttached: Boolean,
        val encoderAttached: Boolean,
    ) : CameraState

    /**
     * The camera could not be opened or was lost. With [waitingForCamera] the controller reopens
     * by itself once the camera service reports the camera available again.
     */
    data class Failed(val error: StreamError, val waitingForCamera: Boolean) : CameraState
}

/**
 * Camera2 front end for the streaming engine: one camera, a repeating request to an optional
 * preview surface and an optional encoder surface.
 *
 * Every method may be called from any thread and returns at once; the work runs on the
 * controller's own camera thread and results arrive through [state], [errors], [zoomRatio] and
 * [torchEnabled]. No Activity or lifecycle owner is involved, so it can live in a service.
 *
 * Surfaces are owned by the caller. A preview surface that dies is dropped and capture continues
 * with the encoder alone; the UI still has to call [setPreviewSurface] with null from
 * `surfaceDestroyed`, since that is the only way to stop the camera queueing into it promptly.
 */
class CameraController(
    context: Context,
    private val clock: Clock = Clock.SYSTEM,
) : AutoCloseable {

    private val appContext: Context = context.applicationContext
    private val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("CameraController").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val closed = AtomicBoolean(false)

    private val _state = MutableStateFlow<CameraState>(CameraState.Closed)
    private val _errors = MutableSharedFlow<StreamError>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _zoomRatio = MutableStateFlow(1f)
    private val _torchEnabled = MutableStateFlow(false)
    private val dropped = AtomicLong()

    val state: StateFlow<CameraState> = _state.asStateFlow()

    /** Every failure, including repeats that leave [state] unchanged. */
    val errors: SharedFlow<StreamError> = _errors.asSharedFlow()

    /** The zoom ratio applied to the active lens. Resets to 1 when the lens changes. */
    val zoomRatio: StateFlow<Float> = _zoomRatio.asStateFlow()

    /** True while the torch is lit: requested, and the active lens has a flash. */
    val torchEnabled: StateFlow<Boolean> = _torchEnabled.asStateFlow()

    /** Frames the camera reported as lost for the encoder target since construction. */
    val droppedFrames: Long get() = dropped.get()

    // Everything below is confined to the camera thread.
    private var wantOpen = false
    private var facing = LensFacing.BACK
    private var targetFps = 30
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var requestedZoom = 1f
    private var torchRequested = false

    private var lens: LensCapabilities? = null
    private var deviceCallback: DeviceCallback? = null
    private var device: CameraDevice? = null
    private var sessionCallback: SessionCallback? = null
    private var session: CameraCaptureSession? = null
    private var sessionSurfaces: List<Surface> = emptyList()
    private var waitingForCamera = false
    private var deviceErrorRetries = 0
    private var focusRect: PixelRect? = null
    private var focusToken = 0
    private var availabilityRegistered = false

    // ---- Public API ----

    /**
     * Capabilities per facing, usable before [start] and without the camera permission. Binder
     * calls on the calling thread: keep off the main thread. A facing the device lacks is absent;
     * the map is empty when the camera service cannot be reached.
     */
    fun queryCapabilities(): Map<LensFacing, LensCapabilities> = try {
        CameraCapabilitiesReader.readAll(manager)
    } catch (e: CameraAccessException) {
        Log.w(TAG, "capabilities query failed", e)
        emptyMap()
    }

    /**
     * Opens the [facing] camera at [fps] and keeps it running until [stop]. Calling it again
     * changes the rate in place, or switches lens when [facing] differs (the attached surfaces
     * stay; expect a gap of a few hundred milliseconds in the frames).
     */
    fun start(facing: LensFacing, fps: Int) = post {
        val lensChanges = facing != this.facing
        this.facing = facing
        targetFps = fps
        wantOpen = true
        if (!lensChanges && device == null && deviceCallback != null) {
            return@post // Still opening this lens; the new rate is picked up when it opens.
        }
        if (lensChanges || device == null) {
            if (lensChanges) {
                requestedZoom = 1f
                _zoomRatio.value = 1f
            }
            closeDevice()
            deviceErrorRetries = 0
            openDevice()
        } else {
            publishOpened()
            applyRepeating()
        }
    }

    /** Switches to the other lens. No-op unless started. */
    fun switchCamera() = post {
        if (wantOpen) start(facing.opposite(), targetFps)
    }

    /** Tries to open again after a failure. No-op unless started and currently without a device. */
    fun retry() = post {
        if (wantOpen && device == null && deviceCallback == null) {
            deviceErrorRetries = 0
            openDevice()
        }
    }

    /**
     * Attaches or detaches (null) the preview target. Reconfigures the capture session, which
     * interrupts the encoder target for the duration of one session configuration. The surface's
     * buffers must have a size the camera supports (see [LensCapabilities.recommendedPreviewSize]).
     */
    fun setPreviewSurface(surface: Surface?) = post {
        if (previewSurface === surface) return@post
        previewSurface = surface
        if (device != null) configureSession()
    }

    /** Attaches or detaches (null) the encoder input target. Same cost as [setPreviewSurface]. */
    fun setEncoderSurface(surface: Surface?) = post {
        if (encoderSurface === surface) return@post
        encoderSurface = surface
        if (device != null) configureSession()
    }

    /**
     * Focuses and meters on a tapped point, then returns to continuous focus after
     * [FOCUS_HOLD_MS]. [x] and [y] are 0..1 in the upright camera picture as the user sees it
     * (the whole picture, not the view: undo any centre-crop the view applies first).
     * [displayRotation] is `Display.getRotation()`. [previewMirrored] defaults to true for the
     * front lens. No-op when the lens has no AF regions or nothing is being captured.
     */
    fun focusAt(x: Float, y: Float, displayRotation: Int, previewMirrored: Boolean? = null) = post {
        val caps = lens ?: return@post
        val activeSession = session ?: return@post
        val activeDevice = device ?: return@post
        if (!caps.supportsTapToFocus || caps.activeArraySize.width <= 0 || caps.activeArraySize.height <= 0) return@post
        if (displayRotation !in 0..3) return@post
        val rotation = CameraOrientation.relativeRotation(
            caps.sensorOrientation, CameraOrientation.surfaceRotationToDegrees(displayRotation), caps.facing,
        )
        // With CONTROL_ZOOM_RATIO the regions are relative to the zoomed field of view, which
        // spans the whole active array; with crop-region zoom they are absolute.
        val full = PixelRect(0, 0, caps.activeArraySize.width, caps.activeArraySize.height)
        val crop = if (usesZoomRatio(caps)) full else ZoomMath.cropRegion(caps.activeArraySize, requestedZoom)
        val visible = FocusMetering.visibleRegion(crop, STREAM_ASPECT_WIDTH, STREAM_ASPECT_HEIGHT)
        focusRect = FocusMetering.meteringRect(
            x, y, rotation, previewMirrored ?: (caps.facing == LensFacing.FRONT), visible,
        )
        val token = ++focusToken
        if (!applyRepeating()) {
            focusRect = null
            return@post
        }
        captureOnce(activeDevice, activeSession, CameraMetadata.CONTROL_AF_TRIGGER_START)
        handler.postDelayed({ if (token == focusToken && focusRect != null) endFocus(resume = true) }, FOCUS_HOLD_MS)
    }

    /** Sets the zoom ratio, clamped to the active lens's range (see [LensCapabilities]). */
    fun setZoom(ratio: Float) = post {
        val caps = lens
        requestedZoom = if (caps != null) ZoomMath.clampRatio(ratio, caps.minZoomRatio, caps.maxZoomRatio) else ratio
        if (caps != null) {
            _zoomRatio.value = requestedZoom
            applyRepeating()
        }
    }

    /** Requests the torch. The request is remembered across lens switches; see [torchEnabled]. */
    fun setTorch(enabled: Boolean) = post {
        torchRequested = enabled
        publishTorch()
        applyRepeating()
    }

    /**
     * Offset to add to sensor timestamps (nanoseconds) of [lens] to land on the session clock
     * given at construction. Sampled on each call; take [lens] from [CameraState.Opened] and call
     * again after every lens switch.
     */
    fun timestampOffsetNs(lens: LensCapabilities): Long = CameraTimestamps.offsetToSessionClockNs(lens.timestampSource, clock)

    /** Closes the camera and stops reopening. The controller can be started again. */
    fun stop() = post {
        wantOpen = false
        waitingForCamera = false
        closeDevice()
        lens = null
        publishTorch()
        _state.value = CameraState.Closed
    }

    /** Releases the camera, the surfaces' references and the thread. Idempotent; terminal. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Queued messages are left alone: they include camera callbacks such as onOpened, which
        // must still run to close a device that arrives late. Our own tasks check `closed`.
        handler.post {
            wantOpen = false
            waitingForCamera = false
            closeDevice()
            if (availabilityRegistered) {
                manager.unregisterAvailabilityCallback(availabilityCallback)
                availabilityRegistered = false
            }
            previewSurface = null
            encoderSurface = null
            lens = null
            _torchEnabled.value = false
            _state.value = CameraState.Closed
            thread.quitSafely()
        }
    }

    // ---- Camera thread ----

    private fun post(block: () -> Unit) {
        if (closed.get()) return
        if (Thread.currentThread() === thread) {
            block()
        } else {
            handler.post { if (!closed.get()) block() }
        }
    }

    private fun openDevice() {
        if (!wantOpen || device != null || deviceCallback != null) return
        if (!availabilityRegistered) {
            manager.registerAvailabilityCallback(availabilityCallback, handler)
            availabilityRegistered = true
        }
        if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail(StreamError.PermissionDenied)
            return
        }
        val caps = try {
            CameraCapabilitiesReader.read(manager, facing)
        } catch (e: CameraAccessException) {
            fail(CameraErrorMapper.fromAccessExceptionReason(e.reason))
            return
        }
        if (caps == null) {
            fail(StreamError.CameraUnavailable)
            return
        }
        lens = caps
        requestedZoom = ZoomMath.clampRatio(requestedZoom, caps.minZoomRatio, caps.maxZoomRatio)
        _zoomRatio.value = requestedZoom
        val callback = DeviceCallback()
        deviceCallback = callback
        _state.value = CameraState.Opening(facing)
        try {
            manager.openCamera(caps.cameraId, callback, handler)
        } catch (e: CameraAccessException) {
            deviceCallback = null
            fail(CameraErrorMapper.fromAccessExceptionReason(e.reason))
        } catch (e: SecurityException) {
            deviceCallback = null
            fail(StreamError.PermissionDenied)
        } catch (e: IllegalArgumentException) {
            deviceCallback = null
            fail(StreamError.CameraUnavailable)
        }
    }

    private fun closeDevice() {
        focusRect = null
        focusToken++
        sessionCallback = null
        session = null
        sessionSurfaces = emptyList()
        deviceCallback = null
        val d = device
        device = null
        try {
            d?.close()
        } catch (e: RuntimeException) {
            Log.w(TAG, "closing camera failed", e)
        }
    }

    private fun fail(error: StreamError) {
        // An eviction ends when the other client lets go; the availability callback tells us.
        waitingForCamera = wantOpen && error == StreamError.CameraInUse
        publishTorch()
        _state.value = CameraState.Failed(error, waitingForCamera)
        _errors.tryEmit(error)
    }

    private fun onDeviceLost(error: StreamError) {
        closeDevice()
        fail(error)
    }

    private fun publishOpened() {
        val caps = lens ?: return
        if (device == null) return
        _state.value = CameraState.Opened(
            lens = caps,
            fpsRange = chooseFpsRange(caps),
            previewAttached = previewSurface?.let { it in sessionSurfaces } == true,
            encoderAttached = encoderSurface?.let { it in sessionSurfaces } == true,
        )
        publishTorch()
    }

    private fun publishTorch() {
        _torchEnabled.value = torchRequested && device != null && lens?.hasFlash == true
    }

    /**
     * The range from the capability table, else the narrowest range that contains the rate (the
     * camera may then deliver faster than asked), else null to keep the template's default.
     */
    private fun chooseFpsRange(caps: LensCapabilities): FpsRange? =
        CapabilityFilter.selectFpsRange(caps.aeFpsRanges, targetFps)
            ?: caps.aeFpsRanges.filter { targetFps in it.min..it.max }
                .minWithOrNull(compareBy<FpsRange> { it.max }.thenByDescending { it.min })

    private fun dropDeadSurfaces() {
        if (previewSurface?.isValid == false) {
            Log.w(TAG, "preview surface is gone; detaching it")
            previewSurface = null
        }
    }

    private fun configureSession() {
        val d = device ?: return
        dropDeadSurfaces()
        val targets = listOfNotNull(previewSurface, encoderSurface?.takeIf { it.isValid })
        if (targets == sessionSurfaces && (session != null || targets.isEmpty())) {
            publishOpened()
            applyRepeating()
            return
        }
        if (session == null && sessionCallback?.targets == targets) return // Already being created.
        endFocus(resume = false)
        if (targets.isEmpty()) {
            val old = session
            sessionCallback = null
            session = null
            sessionSurfaces = emptyList()
            try {
                old?.close()
            } catch (e: RuntimeException) {
                Log.w(TAG, "closing session failed", e)
            }
            publishOpened()
            return
        }
        // Creating a session replaces the previous one; closing the old one first would only
        // lengthen the gap on the encoder target.
        val callback = SessionCallback(targets)
        sessionCallback = callback
        session = null
        sessionSurfaces = emptyList()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, targets.map { OutputConfiguration(it) }, executor, callback,
                )
                config.sessionParameters = buildRequest(d, targets).build()
                d.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSession(targets, callback, handler)
            }
        } catch (e: CameraAccessException) {
            sessionCallback = null
            onDeviceLost(CameraErrorMapper.fromAccessExceptionReason(e.reason))
        } catch (e: IllegalStateException) {
            // The device closed under us; its state callback reports why.
            sessionCallback = null
            Log.w(TAG, "session creation on a closed device", e)
        } catch (e: IllegalArgumentException) {
            sessionCallback = null
            onSessionRejected(targets, e)
        }
    }

    /** A set of targets the camera would not take: a dead surface or an unsupported size. */
    private fun onSessionRejected(targets: List<Surface>, cause: Throwable?) {
        Log.w(TAG, "capture session rejected for ${targets.size} target(s)", cause)
        val preview = previewSurface
        if (preview != null && preview in targets) {
            // The preview is the dispensable target: drop it and keep the encoder fed.
            previewSurface = null
            configureSession()
        } else {
            onDeviceLost(StreamError.CameraUnavailable)
        }
    }

    private fun usesZoomRatio(caps: LensCapabilities): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (caps.minZoomRatio < 1f || caps.maxZoomRatio > 1f)

    private fun buildRequest(d: CameraDevice, targets: List<Surface>): CaptureRequest.Builder {
        val caps = checkNotNull(lens)
        val recording = encoderSurface?.let { it in targets } == true
        val builder = d.createCaptureRequest(if (recording) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        targets.forEach(builder::addTarget)
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        chooseFpsRange(caps)?.let {
            val scale = caps.fpsRangeUnitScale
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.min * scale, it.max * scale))
        }

        val focusing = focusRect
        val afMode = when {
            focusing != null && CameraMetadata.CONTROL_AF_MODE_AUTO in caps.afModes -> CameraMetadata.CONTROL_AF_MODE_AUTO
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in caps.afModes -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in caps.afModes -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            CameraMetadata.CONTROL_AF_MODE_AUTO in caps.afModes -> CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> null
        }
        if (afMode != null) builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        if (focusing != null) {
            val regions = arrayOf(
                MeteringRectangle(
                    focusing.left, focusing.top, focusing.width, focusing.height, MeteringRectangle.METERING_WEIGHT_MAX,
                ),
            )
            if (caps.maxAfRegions > 0) builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
            if (caps.maxAeRegions > 0) builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
        }

        if (usesZoomRatio(caps)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, requestedZoom)
            }
        } else if (caps.activeArraySize.width > 0 && caps.activeArraySize.height > 0) {
            val crop = ZoomMath.cropRegion(caps.activeArraySize, requestedZoom)
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(crop.left, crop.top, crop.right, crop.bottom))
        }

        if (torchRequested && caps.hasFlash) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        }
        return builder
    }

    /** Rebuilds the repeating request from the current zoom, torch, focus and rate. */
    private fun applyRepeating(): Boolean {
        val d = device ?: return false
        val s = session ?: return false
        return try {
            s.setRepeatingRequest(buildRequest(d, sessionSurfaces).build(), captureCallback, handler)
            true
        } catch (e: CameraAccessException) {
            onDeviceLost(CameraErrorMapper.fromAccessExceptionReason(e.reason))
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "repeating request on a closed session", e)
            false
        } catch (e: IllegalArgumentException) {
            // A target died after the session was configured.
            val targets = sessionSurfaces
            session = null
            sessionSurfaces = emptyList()
            onSessionRejected(targets, e)
            false
        }
    }

    private fun captureOnce(d: CameraDevice, s: CameraCaptureSession, afTrigger: Int) {
        try {
            val builder = buildRequest(d, sessionSurfaces)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, afTrigger)
            s.capture(builder.build(), null, handler)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "AF trigger failed", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "AF trigger failed", e)
        }
    }

    private fun endFocus(resume: Boolean) {
        if (focusRect == null) return
        focusRect = null
        focusToken++
        if (!resume) return
        val d = device ?: return
        val s = session ?: return
        captureOnce(d, s, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        applyRepeating()
    }

    private inner class DeviceCallback : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (deviceCallback !== this || !wantOpen || closed.get()) {
                camera.close()
                return
            }
            device = camera
            waitingForCamera = false
            publishOpened()
            configureSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            // Evicted by a higher-priority client, or camera access was taken away.
            if (deviceCallback !== this || device == null) camera.close()
            if (deviceCallback !== this) return
            onDeviceLost(StreamError.CameraInUse)
        }

        override fun onError(camera: CameraDevice, error: Int) {
            if (deviceCallback !== this) {
                camera.close()
                return
            }
            Log.w(TAG, "camera device error $error")
            if (device == null) {
                // Failed while opening: close() has to happen here, closeDevice() has no handle.
                camera.close()
            }
            val mapped = CameraErrorMapper.fromDeviceError(error)
            if (error == ERROR_CAMERA_DEVICE && wantOpen && deviceErrorRetries < MAX_DEVICE_ERROR_RETRIES) {
                // Typically a target that died mid-stream. Drop what is dead and open once more.
                deviceErrorRetries++
                closeDevice()
                dropDeadSurfaces()
                openDevice()
            } else {
                onDeviceLost(mapped)
            }
        }
    }

    private inner class SessionCallback(val targets: List<Surface>) : CameraCaptureSession.StateCallback() {
        override fun onConfigured(configured: CameraCaptureSession) {
            if (sessionCallback !== this) return // Superseded; its replacement closes it.
            session = configured
            sessionSurfaces = targets
            deviceErrorRetries = 0
            publishOpened()
            applyRepeating()
        }

        override fun onConfigureFailed(failed: CameraCaptureSession) {
            if (sessionCallback !== this) return
            sessionCallback = null
            onSessionRejected(targets, null)
        }

        override fun onClosed(closedSession: CameraCaptureSession) {
            if (session === closedSession) {
                session = null
                sessionSurfaces = emptyList()
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
            if (s !== session) return
            if (!failure.wasImageCaptured() && encoderSurface?.let { it in sessionSurfaces } == true) {
                dropped.incrementAndGet()
            }
            checkPreviewAlive()
        }

        override fun onCaptureBufferLost(s: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            if (s !== session) return
            if (target === encoderSurface) dropped.incrementAndGet()
            checkPreviewAlive()
        }
    }

    private fun checkPreviewAlive() {
        if (previewSurface?.isValid == false && device != null) configureSession()
    }

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            val wanted = lens?.cameraId
            if (wanted == null || wanted == cameraId) reopenIfWaiting()
        }

        override fun onCameraAccessPrioritiesChanged() = reopenIfWaiting()
    }

    private fun reopenIfWaiting() {
        if (waitingForCamera && wantOpen && device == null && deviceCallback == null && !closed.get()) {
            deviceErrorRetries = 0
            openDevice()
        }
    }

    companion object {
        private const val TAG = "CameraController"

        /** How long a tap-to-focus region is held before continuous focus resumes. */
        const val FOCUS_HOLD_MS = 3_000L

        private const val MAX_DEVICE_ERROR_RETRIES = 1
        private const val ERROR_CAMERA_DEVICE = CameraDevice.StateCallback.ERROR_CAMERA_DEVICE

        // Every stream resolution the app offers is 16:9 in sensor orientation.
        private const val STREAM_ASPECT_WIDTH = 16
        private const val STREAM_ASPECT_HEIGHT = 9
    }
}
