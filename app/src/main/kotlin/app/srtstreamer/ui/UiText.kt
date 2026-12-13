package app.srtstreamer.ui

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalResources

/**
 * A string resource with its format arguments, so ViewModels and pure mapping code can name a
 * message without a Context. An argument may itself be a [UiText]. When [quantity] is set, [id]
 * is a plurals resource; build those with [pluralText], plain ones with [uiText].
 */
data class UiText(val id: Int, val args: List<Any> = emptyList(), val quantity: Int? = null)

fun uiText(@StringRes id: Int, vararg args: Any): UiText = UiText(id, args.toList())

/** A plurals resource picked by [quantity]; [args] default to the quantity itself. */
fun pluralText(@PluralsRes id: Int, quantity: Int, vararg args: Any): UiText =
    UiText(id, if (args.isEmpty()) listOf(quantity) else args.toList(), quantity)

fun UiText.resolve(resources: Resources): String {
    val resolved = args.map { if (it is UiText) it.resolve(resources) else it }.toTypedArray()
    return when {
        quantity != null -> resources.getQuantityString(id, quantity, *resolved)
        resolved.isEmpty() -> resources.getString(id)
        else -> resources.getString(id, *resolved)
    }
}

@Composable
@ReadOnlyComposable
fun UiText.resolve(): String = resolve(LocalResources.current)
