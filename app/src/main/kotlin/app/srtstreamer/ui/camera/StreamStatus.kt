package app.srtstreamer.ui.camera

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.settings.SettingsValidator
import app.srtstreamer.ui.ErrorFix
import app.srtstreamer.ui.UiText
import app.srtstreamer.ui.errorFix
import app.srtstreamer.ui.errorMessage
import app.srtstreamer.ui.permissions.AppPermission
import app.srtstreamer.ui.permissions.optionalStartPermissions
import app.srtstreamer.ui.permissions.requiredPermissions

/** What the status chip and error card show. */
sealed interface StatusUi {
    data object Idle : StatusUi
    data object Connecting : StatusUi
    data class Live(val sinceElapsedMs: Long) : StatusUi

    /** [retryAtElapsedMs] is on the clock that was passed to [toStatusUi]. */
    data class Reconnecting(val attempt: Int, val retryAtElapsedMs: Long, val cause: UiText) : StatusUi
    data class Error(val message: UiText, val fix: ErrorFix) : StatusUi
}

/**
 * Call once per engine emission: [StreamState.Reconnecting.nextRetryInMs] is relative to the
 * moment the state was published, so it is pinned to [nowElapsedMs] here and counted down locally.
 */
fun StreamState.toStatusUi(nowElapsedMs: Long): StatusUi = when (this) {
    StreamState.Idle -> StatusUi.Idle
    StreamState.Connecting -> StatusUi.Connecting
    is StreamState.Live -> StatusUi.Live(sinceElapsedMs)
    is StreamState.Reconnecting ->
        StatusUi.Reconnecting(attempt, nowElapsedMs + nextRetryInMs.coerceAtLeast(0), errorMessage(cause))
    is StreamState.Error -> StatusUi.Error(errorMessage(error), errorFix(error))
}

sealed interface StartDecision {
    /** Settings would be rejected; nothing is asked or started. */
    data class Invalid(val problems: List<SettingsProblem>) : StartDecision

    /** Ask for these, then decide again. */
    data class Request(val permissions: Set<AppPermission>) : StartDecision

    /** Required permissions were refused in this attempt; the stream cannot start. */
    data class Blocked(val missing: Set<AppPermission>) : StartDecision

    data object Start : StartDecision
}

/**
 * What tapping Start leads to. Camera (unless audio-only) and microphone are required.
 * Notifications and Bluetooth are asked for once ([alreadyAsked]) and never block the start.
 */
fun decideStart(
    settings: AppSettings,
    granted: Set<AppPermission>,
    sdkInt: Int,
    alreadyAsked: Set<AppPermission>,
): StartDecision {
    val problems = SettingsValidator.validate(settings)
    if (problems.isNotEmpty()) return StartDecision.Invalid(problems)

    val missingRequired = requiredPermissions(settings.audioOnly) - granted
    val missingOptional = optionalStartPermissions(settings, sdkInt) - granted - alreadyAsked
    return when {
        missingRequired.isNotEmpty() && alreadyAsked.containsAll(missingRequired) ->
            StartDecision.Blocked(missingRequired)
        missingRequired.isNotEmpty() -> StartDecision.Request(missingRequired + missingOptional)
        missingOptional.isNotEmpty() -> StartDecision.Request(missingOptional)
        else -> StartDecision.Start
    }
}
