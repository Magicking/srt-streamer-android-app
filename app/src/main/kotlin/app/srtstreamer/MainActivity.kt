package app.srtstreamer

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.srtstreamer.ui.AppRoot
import app.srtstreamer.ui.theme.SrtStreamerTheme

/**
 * The only activity. It declares `configChanges` for rotation and resizing, so turning the phone
 * re-lays-out the Compose tree instead of recreating the activity: the preview surface and the
 * open camera survive, and there is no black flash or camera reopen on rotation.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark, so the system bar icons are always light.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val container = (application as SrtStreamerApp).container
        setContent {
            SrtStreamerTheme {
                AppRoot(container)
            }
        }
    }
}
