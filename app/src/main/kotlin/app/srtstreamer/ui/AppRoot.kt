package app.srtstreamer.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.display.DisplayManager
import android.net.Uri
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import app.srtstreamer.BuildConfig
import app.srtstreamer.ui.about.AboutScreen
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.srtstreamer.AppContainer
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.camera.CameraRoute
import app.srtstreamer.ui.camera.CameraViewModel
import app.srtstreamer.ui.permissions.rememberPermissionController
import app.srtstreamer.ui.servers.ServersRoute
import app.srtstreamer.ui.servers.ServersViewModel
import app.srtstreamer.ui.settings.SettingsRoute
import app.srtstreamer.ui.settings.SettingsViewModel
import android.view.Display

private const val ROUTE_CAMERA = "camera"
private const val ROUTE_SERVERS = "servers"
private const val ROUTE_ABOUT = "about"
private const val ARG_PROFILE_ID = "profileId"
private const val ROUTE_SETTINGS = "settings/{$ARG_PROFILE_ID}"

private fun settingsRoute(profileId: String) = "settings/${Uri.encode(profileId)}"

/**
 * Screens: camera, servers (the profile list) and settings of one profile. Settings is reached
 * from the camera (active profile) or from servers (any profile); back returns to where it came
 * from. Start always reads the active profile at the time of the tap.
 */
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
                        CameraViewModel(engine, container.profileStore, Build.VERSION.SDK_INT, SystemClock::elapsedRealtime)
                    }
                },
            )
            CameraRoute(
                viewModel = viewModel,
                permissions = permissions,
                onOpenSettings = dropUnlessResumedWith { id: String -> navController.navigate(settingsRoute(id)) { launchSingleTop = true } },
                onOpenServers = dropUnlessResumed { navController.navigate(ROUTE_SERVERS) { launchSingleTop = true } },
            )
        }
        composable(ROUTE_SERVERS) {
            val viewModel: ServersViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        ServersViewModel(container.profileStore, engine, container.applicationScope, container.ioDispatcher)
                    }
                },
            )
            ServersRoute(
                viewModel = viewModel,
                onBack = dropUnlessResumed { navController.popBackStack() },
                onOpenSettings = dropUnlessResumedWith { id: String -> navController.navigate(settingsRoute(id)) { launchSingleTop = true } },
                onAbout = dropUnlessResumed { navController.navigate(ROUTE_ABOUT) { launchSingleTop = true } },
            )
        }
        composable(ROUTE_ABOUT) {
            AboutScreen(versionName = BuildConfig.VERSION_NAME, onBack = dropUnlessResumed { navController.popBackStack() })
        }
        composable(ROUTE_SETTINGS, arguments = listOf(navArgument(ARG_PROFILE_ID) { type = NavType.StringType })) { entry ->
            val profileId = entry.arguments?.getString(ARG_PROFILE_ID).orEmpty()
            val viewModel: SettingsViewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        SettingsViewModel(engine, container.profileStore, profileId, container.applicationScope, container.ioDispatcher)
                    }
                },
            )
            SettingsRoute(
                viewModel = viewModel,
                permissions = permissions,
                onBack = dropUnlessResumed { navController.popBackStack() },
            )
        }
    }
}

/**
 * [dropUnlessResumed] for a callback with an argument: a second tap during the navigation
 * animation, or a call from a screen that is already leaving, does nothing.
 */
@Composable
private fun <T> dropUnlessResumedWith(block: (T) -> Unit): (T) -> Unit {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return { value -> if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) block(value) }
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
