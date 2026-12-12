package app.srtstreamer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Colours with a fixed meaning on the camera screen, independent of the Material roles. */
object StreamColors {
    val Live = Color(0xFFE53935)
    val Warning = Color(0xFFFFB300)
    val MeterOk = Color(0xFF4CAF50)
    val MeterWarn = Color(0xFFFFC107)
    val MeterClip = Color(0xFFF44336)

    /** Behind text and controls drawn over the camera picture. */
    val Scrim = Color(0x99000000)
    val OnScrim = Color(0xFFFFFFFF)
    val OnScrimMuted = Color(0xB3FFFFFF)
}

private val DarkColors = darkColorScheme(
    primary = Color(0xFF5BD5E8),
    onPrimary = Color(0xFF00363E),
    primaryContainer = Color(0xFF004F5A),
    onPrimaryContainer = Color(0xFFA8EEFC),
    secondary = Color(0xFFB1CBD1),
    onSecondary = Color(0xFF1C3439),
    secondaryContainer = Color(0xFF334A50),
    onSecondaryContainer = Color(0xFFCDE7ED),
    tertiary = Color(0xFFFFB4A9),
    onTertiary = Color(0xFF561E16),
    background = Color(0xFF0B0E0F),
    onBackground = Color(0xFFE1E3E4),
    surface = Color(0xFF0B0E0F),
    onSurface = Color(0xFFE1E3E4),
    surfaceVariant = Color(0xFF3F484B),
    onSurfaceVariant = Color(0xFFBFC8CB),
    surfaceContainerLowest = Color(0xFF060809),
    surfaceContainerLow = Color(0xFF14181A),
    surfaceContainer = Color(0xFF181C1E),
    surfaceContainerHigh = Color(0xFF222729),
    surfaceContainerHighest = Color(0xFF2D3234),
    outline = Color(0xFF899295),
    outlineVariant = Color(0xFF3F484B),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

/** Dark only: a viewfinder is judged against black, and a light chrome would glare at night. */
@Composable
fun SrtStreamerTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, content = content)
}
