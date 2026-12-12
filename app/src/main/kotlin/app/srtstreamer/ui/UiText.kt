package app.srtstreamer.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources

/**
 * A string resource with its format arguments, so ViewModels and pure mapping code can name a
 * message without a Context. An argument may itself be a [UiText].
 */
data class UiText(@param:StringRes val id: Int, val args: List<Any> = emptyList())

fun uiText(@StringRes id: Int, vararg args: Any): UiText = UiText(id, args.toList())

fun UiText.resolve(resources: Resources): String {
    if (args.isEmpty()) return resources.getString(id)
    val resolved = args.map { if (it is UiText) it.resolve(resources) else it }
    return resources.getString(id, *resolved.toTypedArray())
}

@Composable
@ReadOnlyComposable
fun UiText.resolve(): String = resolve(LocalResources.current)
