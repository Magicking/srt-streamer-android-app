package app.srtstreamer.ui.permissions

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

private fun AppPermission.manifestName(): String = when (this) {
    AppPermission.CAMERA -> Manifest.permission.CAMERA
    AppPermission.MICROPHONE -> Manifest.permission.RECORD_AUDIO
    AppPermission.NOTIFICATIONS -> "android.permission.POST_NOTIFICATIONS"
    AppPermission.BLUETOOTH -> "android.permission.BLUETOOTH_CONNECT"
}

/**
 * Runtime permission state for the screens, re-read on every resume so a change made in the
 * system settings shows up when the user comes back.
 */
@Stable
class PermissionController internal constructor(private val activity: Activity?) {
    private val statuses = mutableStateMapOf<AppPermission, PermissionStatus>()

    private class Pending(
        val permissions: Set<AppPermission>,
        val rationaleBefore: Map<AppPermission, Boolean>,
        val startedAtMs: Long,
        val onResult: (Set<AppPermission>) -> Unit,
    )

    private var pending: Pending? = null
    internal var launch: (Array<String>) -> Unit = {}

    /** Observable from composables. Permissions that are not runtime permissions here are granted. */
    fun status(permission: AppPermission): PermissionStatus = statuses[permission] ?: PermissionStatus.REQUESTABLE

    fun granted(): Set<AppPermission> = AppPermission.entries.filterTo(HashSet()) { isGranted(it) }

    fun refresh() {
        for (permission in AppPermission.entries) {
            statuses[permission] = statusOnRefresh(isGranted(permission), shouldShowRationale(permission), statuses[permission])
        }
    }

    /** Shows the system dialog for those of [permissions] not yet granted. [onResult] gets everything granted afterwards. */
    fun request(permissions: Set<AppPermission>, onResult: (Set<AppPermission>) -> Unit = {}) {
        val missing = permissions.filterTo(LinkedHashSet()) { !isGranted(it) }
        if (missing.isEmpty() || activity == null || pending != null) {
            if (pending == null) onResult(granted())
            return
        }
        pending = Pending(missing, missing.associateWith(::shouldShowRationale), SystemClock.elapsedRealtime(), onResult)
        launch(missing.map { it.manifestName() }.toTypedArray())
    }

    internal fun onRequestResult() {
        val request = pending ?: return
        pending = null
        val elapsed = SystemClock.elapsedRealtime() - request.startedAtMs
        for (permission in request.permissions) {
            statuses[permission] = statusAfterRequest(
                granted = isGranted(permission),
                rationaleBefore = request.rationaleBefore[permission] == true,
                rationaleAfter = shouldShowRationale(permission),
                elapsedMs = elapsed,
            )
        }
        request.onResult(granted())
    }

    fun openAppSettings() {
        val context = activity ?: return
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        context.startActivity(intent)
    }

    private fun isGranted(permission: AppPermission): Boolean {
        if (!permission.isRuntimeOn(Build.VERSION.SDK_INT)) return true
        val context = activity ?: return false
        return ContextCompat.checkSelfPermission(context, permission.manifestName()) == PackageManager.PERMISSION_GRANTED
    }

    private fun shouldShowRationale(permission: AppPermission): Boolean {
        if (!permission.isRuntimeOn(Build.VERSION.SDK_INT)) return false
        val context = activity ?: return false
        return ActivityCompat.shouldShowRequestPermissionRationale(context, permission.manifestName())
    }
}

@Composable
fun rememberPermissionController(): PermissionController {
    val activity = LocalActivity.current
    val controller = remember(activity) { PermissionController(activity).also { it.refresh() } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        controller.onRequestResult()
    }
    controller.launch = { launcher.launch(it) }
    LifecycleResumeEffect(controller) {
        controller.refresh()
        onPauseOrDispose { }
    }
    return controller
}
