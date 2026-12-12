package app.srtstreamer.ui.camera

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.srtstreamer.streaming.CameraUiState
import app.srtstreamer.ui.theme.StreamColors
import kotlinx.coroutines.delay

/** The live preview surface, kept so it can be handed to the engine again after a stop/start. */
class PreviewSurfaceRef {
    var current: Surface? = null
}

/**
 * The camera picture, letterboxed so the whole streamed frame is visible, with tap-to-focus and
 * pinch-to-zoom over the full area.
 *
 * [onSurface] receives the surface when it exists or changes and null from `surfaceDestroyed`,
 * synchronously, as the engine requires.
 */
@Composable
fun Viewfinder(
    camera: CameraUiState,
    surfaceRef: PreviewSurfaceRef,
    onSurface: (Surface?) -> Unit,
    onFocus: (NormalizedPoint) -> Unit,
    onPinch: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnSurface by rememberUpdatedState(onSurface)
    val currentOnFocus by rememberUpdatedState(onFocus)
    val currentOnPinch by rememberUpdatedState(onPinch)
    val canFocus by rememberUpdatedState(camera.canFocus)
    var focusMark by remember { mutableStateOf<FocusMark?>(null) }

    BoxWithConstraints(modifier = modifier.fillMaxSize().clipToBounds()) {
        val containerWidth = constraints.maxWidth.toFloat()
        val containerHeight = constraints.maxHeight.toFloat()
        val rect = pictureRect(containerWidth, containerHeight, camera.previewAspectRatio, ScaleMode.FIT)
        val currentRect by rememberUpdatedState(rect)

        val gestures = Modifier
            .pointerInput(Unit) {
                detectTapGestures { position ->
                    val point = tapToPicture(position.x, position.y, currentRect)
                    if (point != null && canFocus) {
                        focusMark = FocusMark(position, (focusMark?.serial ?: 0) + 1)
                        currentOnFocus(point)
                    }
                }
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ -> if (zoom != 1f) currentOnPinch(zoom) }
            }

        val density = LocalDensity.current
        val surfaceSize = with(density) { Modifier.requiredSize(rect.width.toDp(), rect.height.toDp()) }
        val bufferWidth = camera.previewBufferWidth
        val bufferHeight = camera.previewBufferHeight

        AndroidView(
            modifier = Modifier.align(Alignment.Center).then(surfaceSize),
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surfaceRef.current = holder.surface
                            currentOnSurface(holder.surface)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            surfaceRef.current = holder.surface
                            currentOnSurface(holder.surface)
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            surfaceRef.current = null
                            currentOnSurface(null)
                        }
                    })
                }
            },
            update = { view ->
                val wanted = bufferWidth to bufferHeight
                if (bufferWidth > 0 && bufferHeight > 0 && view.tag != wanted) {
                    view.tag = wanted
                    view.holder.setFixedSize(bufferWidth, bufferHeight)
                }
            },
        )

        FocusRing(focusMark, onFinished = { focusMark = null }, modifier = Modifier.fillMaxSize().then(gestures))
    }
}

private data class FocusMark(val position: Offset, val serial: Int)

/** A ring that closes in on the tap point and then disappears. Also carries the gesture input. */
@Composable
private fun FocusRing(mark: FocusMark?, onFinished: () -> Unit, modifier: Modifier) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(mark) {
        if (mark != null) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(durationMillis = 220))
            delay(700)
            onFinished()
        }
    }
    Canvas(modifier) {
        if (mark != null) {
            val radius = 34.dp.toPx() * (1.5f - 0.5f * progress.value)
            drawCircle(
                color = StreamColors.OnScrim.copy(alpha = 0.4f + 0.6f * progress.value),
                radius = radius,
                center = mark.position,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
    }
}
