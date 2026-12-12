package app.srtstreamer.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.hardware.display.DisplayManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.srtstreamer.AppContainer
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.camera.CameraRoute
import app.srtstreamer.ui.camera.CameraViewModel
import app.srtstreamer.ui.permissions.rememberPermissionController
import app.srtstreamer.ui.settings.SettingsRoute
import app.srtstreamer.ui.settings.SettingsViewModel
import android.view.Display

private const val ROUTE_CAMERA = "camera"
private const val ROUTE_SETTINGS = "settings"

@Composable
fun AppRoot(container: AppContainer) {
    val engine = container.engine
    val settings by container.settingsStore.settings.collectAsStateWithLifecycle(initialValue = null)
    val streamState by engine.state.collectAsStateWithLifecycle()

    OrientationEffect(settings, streamState.isActive)
    DisplayRotationEffect(engine)
    KeepScreenOnEffect(streamState.isActive)

    val permissions = rememberPermissionController()
    val navController = rememberNavController()
    NavHost(navController = navController, startDestination = ROUTE_CAMERA) {
        composable(ROUTE_CAMERA) {
            val viewModel: CameraViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        CameraViewModel(engine, container.settingsStore, Build.VERSION.SDK_INT, SystemClock::elapsedRealtime)
                    }
                },
            )
            CameraRoute(
                viewModel = viewModel,
                permissions = permissions,
                onOpenSettings = { navController.navigate(ROUTE_SETTINGS) { launchSingleTop = true } },
            )
        }
        composable(ROUTE_SETTINGS) {
            val viewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        SettingsViewModel(engine, container.settingsStore, container.applicationScope, container.ioDispatcher)
                    }
                },
            )
            SettingsRoute(
                viewModel = viewModel,
                permissions = permissions,
                onBack = { navController.popBackStack(ROUTE_CAMERA, inclusive = false) },
            )
        }
    }
}

/** Applies the orientation setting, and pins the screen as it is while a stream runs. */
@Composable
private fun OrientationEffect(settings: AppSettings?, streamActive: Boolean) {
    val activity = LocalActivity.current ?: return
    val lock = settings?.orientationLock ?: return
    DisposableEffect(activity, lock, streamActive) {
        activity.requestedOrientation = when (orientationRequest(lock, streamActive)) {
            OrientationRequest.FOLLOW_SYSTEM -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            OrientationRequest.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            OrientationRequest.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            OrientationRequest.LOCK_CURRENT -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
        onDispose { }
    }
}

/**
 * Keeps the engine's display rotation current. A display listener is needed as well as the
 * configuration: a 180 degree turn changes the rotation without a configuration change.
 */
@Composable
private fun DisplayRotationEffect(engine: StreamingEngine) {
    val context = LocalContext.current
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    DisposableEffect(context, view, engine, configuration) {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        fun publish() {
            val display = view.display ?: DisplayManagerCompat.getInstance(context).getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) engine.setDisplayRotation(surfaceRotationToDegrees(display.rotation))
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) = publish()
        }
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        publish()
        onDispose { displayManager.unregisterDisplayListener(listener) }
    }
}

/** The view flag only has an effect while the window is visible, so it covers "in front" by itself. */
@Composable
private fun KeepScreenOnEffect(streamActive: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, streamActive) {
        view.keepScreenOn = streamActive
        onDispose { view.keepScreenOn = false }
    }
}
