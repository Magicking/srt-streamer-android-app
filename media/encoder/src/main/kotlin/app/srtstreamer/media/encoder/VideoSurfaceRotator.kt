package app.srtstreamer.media.encoder

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * GL pass between the camera and the encoder for streams that are not in sensor orientation.
 *
 * The camera cannot rotate what it writes into a MediaCodec surface, so for a portrait (or
 * upside-down landscape) stream the camera renders into [start]'s surface instead; each frame is
 * drawn rotated, and optionally flipped, into the encoder's input surface with its sensor
 * timestamp carried over, so the encoder's timestamps are the same as on the direct path.
 *
 * The camera service already applies the sensor orientation to a SurfaceTexture's transform
 * matrix, and mirrors the front lens. What is left for this class is the display rotation and
 * undoing that mirror: pass `StreamOrientation.textureRotationDegrees` and
 * `textureNeedsUnmirror` from the camera module.
 *
 * Release it before the encoder. Methods are safe from any thread.
 *
 * @param output the encoder's input surface; not released here.
 * @param inputWidth size of the camera buffers (sensor orientation, for example 1280x720).
 * @param outputWidth size the encoder was configured with (for example 720x1280).
 * @param onError called on the GL thread when drawing fails; the rotator stops drawing.
 */
class VideoSurfaceRotator(
    private val output: Surface,
    private val inputWidth: Int,
    private val inputHeight: Int,
    private val outputWidth: Int,
    private val outputHeight: Int,
    rotationDegrees: Int,
    mirror: Boolean,
    private val onError: (VideoEncoderException) -> Unit,
) {
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var released = false

    @Volatile
    private var positionMatrix = VideoRotationMath.positionMatrix(rotationDegrees, mirror)

    // GL thread only.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var positionHandle = 0
    private var texCoordHandle = 0
    private var positionMatrixHandle = 0
    private var texMatrixHandle = 0
    private val texMatrix = FloatArray(16)
    private var lastTimestampNs = Long.MIN_VALUE
    private var failed = false

    /**
     * Sets up GL on the rotator's own thread and returns the surface for the camera. Blocks for
     * the setup (a few milliseconds).
     *
     * @throws VideoEncoderException when EGL or the shaders cannot be set up.
     */
    fun start(): Surface {
        val glHandler: Handler
        synchronized(lock) {
            check(!released) { "rotator is released" }
            check(thread == null) { "rotator already started" }
            val glThread = HandlerThread("VideoSurfaceRotator").apply { start() }
            thread = glThread
            glHandler = Handler(glThread.looper)
            handler = glHandler
        }
        var failure: Throwable? = null
        var result: Surface? = null
        val done = CountDownLatch(1)
        glHandler.post {
            try {
                result = setUp(glHandler)
            } catch (e: RuntimeException) {
                failure = e
                tearDown()
            } finally {
                done.countDown()
            }
        }
        if (!done.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) failure = IllegalStateException("GL setup timed out")
        val surface = result
        if (failure != null || surface == null) {
            release()
            throw VideoEncoderException("video rotator could not start: $failure", failure)
        }
        return surface
    }

    /** Changes the rotation and mirroring from the next frame on, for example on a lens switch. */
    fun setTransform(rotationDegrees: Int, mirror: Boolean) {
        positionMatrix = VideoRotationMath.positionMatrix(rotationDegrees, mirror)
    }

    /** Frees the GL resources, the camera-facing surface and the thread. Idempotent. */
    fun release() {
        val glThread: HandlerThread
        val glHandler: Handler
        synchronized(lock) {
            if (released) return
            released = true
            glThread = thread ?: return
            glHandler = handler ?: return
            thread = null
            handler = null
        }
        if (Thread.currentThread() === glThread) {
            tearDown()
            glThread.quitSafely()
            return
        }
        val done = CountDownLatch(1)
        val posted = glHandler.post {
            try {
                tearDown()
            } finally {
                done.countDown()
            }
        }
        if (posted && !done.await(START_TIMEOUT_MS, TimeUnit.MILLISECONDS)) Log.w(TAG, "GL thread is busy; teardown continues in the background")
        glThread.quitSafely()
    }

    // ---- GL thread ----

    private fun setUp(glHandler: Handler): Surface {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no recordable EGL config"
        }
        val config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed: ${EGL14.eglGetError()}" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed: ${EGL14.eglGetError()}" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed: ${EGL14.eglGetError()}" }

        program = linkProgram()
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        positionMatrixHandle = GLES20.glGetUniformLocation(program, "uPositionMatrix")
        texMatrixHandle = GLES20.glGetUniformLocation(program, "uTexMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val texture = SurfaceTexture(textureId)
        texture.setDefaultBufferSize(inputWidth, inputHeight)
        texture.setOnFrameAvailableListener({ drawFrame() }, glHandler)
        surfaceTexture = texture
        return Surface(texture).also { inputSurface = it }
    }

    private fun drawFrame() {
        val texture = surfaceTexture ?: return
        if (failed) return
        try {
            texture.updateTexImage()
            val timestampNs = texture.timestamp
            // One callback per queued frame, but updateTexImage jumps to the newest: when the
            // encoder made us wait, later callbacks find nothing new.
            if (timestampNs == lastTimestampNs) return
            lastTimestampNs = timestampNs
            texture.getTransformMatrix(texMatrix)

            GLES20.glViewport(0, 0, outputWidth, outputHeight)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(positionMatrixHandle, 1, false, positionMatrix, 0)
            GLES20.glUniformMatrix4fv(texMatrixHandle, 1, false, texMatrix, 0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, POSITIONS)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, TEX_COORDS)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            EGLExt.eglPresentationTimeANDROID(display, eglSurface, timestampNs)
            if (!EGL14.eglSwapBuffers(display, eglSurface)) {
                error("eglSwapBuffers failed: ${EGL14.eglGetError()}")
            }
        } catch (e: RuntimeException) {
            failed = true
            Log.e(TAG, "drawing failed", e)
            onError(VideoEncoderException("video rotator failed: $e", e))
        }
    }

    private fun tearDown() {
        surfaceTexture?.setOnFrameAvailableListener(null)
        inputSurface?.release()
        inputSurface = null
        surfaceTexture?.release()
        surfaceTexture = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        program = 0
    }

    private fun linkProgram(): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val id = GLES20.glCreateProgram()
        check(id != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(id, vertex)
        GLES20.glAttachShader(id, fragment)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "program link failed: ${GLES20.glGetProgramInfoLog(id)}" }
        return id
    }

    private fun compileShader(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        check(id != 0) { "glCreateShader failed" }
        GLES20.glShaderSource(id, source)
        GLES20.glCompileShader(id)
        val status = IntArray(1)
        GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "shader compile failed: ${GLES20.glGetShaderInfoLog(id)}" }
        return id
    }

    private companion object {
        const val TAG = "VideoSurfaceRotator"
        const val START_TIMEOUT_MS = 3_000L
        const val EGL_RECORDABLE_ANDROID = 0x3142

        const val VERTEX_SHADER = """
            uniform mat4 uPositionMatrix;
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uPositionMatrix * aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        val POSITIONS: FloatBuffer = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val TEX_COORDS: FloatBuffer = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }
    }
}
