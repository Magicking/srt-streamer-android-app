package app.srtstreamer.ui.permissions

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput

enum class AppPermission { CAMERA, MICROPHONE, NOTIFICATIONS, BLUETOOTH }

enum class PermissionStatus {
    GRANTED,

    /** Not granted; the system dialog can be shown without further explanation. */
    REQUESTABLE,

    /** Not granted, and the system says the user should be told why before being asked again. */
    RATIONALE,

    /** Denied for good: the system no longer shows a dialog, only the app's settings page helps. */
    BLOCKED,
}

const val API_BLUETOOTH_CONNECT = 31
const val API_POST_NOTIFICATIONS = 33

/** Dangerous permissions that exist as runtime permissions on this API level. */
fun AppPermission.isRuntimeOn(sdkInt: Int): Boolean = when (this) {
    AppPermission.CAMERA, AppPermission.MICROPHONE -> true
    AppPermission.BLUETOOTH -> sdkInt >= API_BLUETOOTH_CONNECT
    AppPermission.NOTIFICATIONS -> sdkInt >= API_POST_NOTIFICATIONS
}

/** What must be granted before the main screen is usable (viewfinder and streaming). */
fun requiredPermissions(audioOnly: Boolean): Set<AppPermission> =
    if (audioOnly) setOf(AppPermission.MICROPHONE) else setOf(AppPermission.CAMERA, AppPermission.MICROPHONE)

/** Asked for once before a stream starts; the stream starts whatever the answer. */
fun optionalStartPermissions(settings: AppSettings, sdkInt: Int): Set<AppPermission> = buildSet {
    if (AppPermission.NOTIFICATIONS.isRuntimeOn(sdkInt)) add(AppPermission.NOTIFICATIONS)
    if (settings.audio.input == AudioInput.BLUETOOTH && AppPermission.BLUETOOTH.isRuntimeOn(sdkInt)) {
        add(AppPermission.BLUETOOTH)
    }
}

/** A request that comes back denied faster than this was answered by the system, not the user. */
const val INSTANT_DENIAL_MS = 350L

/**
 * Status after a request returned.
 *
 * The platform has no "permanently denied" query. A denial is permanent when the rationale flag
 * drops from true to false (the user denied a second time), or when the flag is false and the
 * answer came back at once (no dialog was shown). A denial with the flag false after a visible
 * dialog is a dismissal, which the user can be asked about again.
 */
fun statusAfterRequest(
    granted: Boolean,
    rationaleBefore: Boolean,
    rationaleAfter: Boolean,
    elapsedMs: Long,
): PermissionStatus = when {
    granted -> PermissionStatus.GRANTED
    rationaleAfter -> PermissionStatus.RATIONALE
    rationaleBefore || elapsedMs < INSTANT_DENIAL_MS -> PermissionStatus.BLOCKED
    else -> PermissionStatus.REQUESTABLE
}

/** Status when re-checking without asking (on resume). A block stays until the grant appears. */
fun statusOnRefresh(granted: Boolean, rationale: Boolean, previous: PermissionStatus?): PermissionStatus = when {
    granted -> PermissionStatus.GRANTED
    rationale -> PermissionStatus.RATIONALE
    previous == PermissionStatus.BLOCKED -> PermissionStatus.BLOCKED
    else -> PermissionStatus.REQUESTABLE
}
