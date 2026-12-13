package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings

/** A saved server: a user-chosen [name] and every setting used to stream to it. */
data class ServerProfile(
    val id: String,
    val name: String,
    val settings: AppSettings,
)

/** All profiles in display order, and which one is used when going live. Never empty. */
data class ProfilesState(
    val profiles: List<ServerProfile>,
    val activeId: String,
) {
    init {
        require(profiles.isNotEmpty()) { "there is always at least one profile" }
    }

    /** The active profile; the first one if [activeId] names none. */
    val active: ServerProfile get() = profiles.firstOrNull { it.id == activeId } ?: profiles.first()

    fun byId(id: String): ServerProfile? = profiles.firstOrNull { it.id == id }
}

enum class RenameResult { OK, BLANK, TAKEN, NOT_FOUND }

data class ImportResult(val added: List<ServerProfile>, val skipped: Int)

/** The text given to [ProfilesRepository.importJson] is not a profile export this app can read. */
class ProfileImportException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Pure naming rules shared by the repository and the UI. */
object ProfileNames {
    const val MAX_LENGTH = 60

    fun normalize(name: String): String = name.trim().take(MAX_LENGTH)

    fun isTaken(name: String, profiles: List<ServerProfile>, exceptId: String? = null): Boolean =
        profiles.any { it.id != exceptId && it.name.equals(normalize(name), ignoreCase = true) }

    /** [base] if free, else "base (2)", "base (3)", … */
    fun unique(base: String, profiles: List<ServerProfile>): String {
        val root = normalize(base).ifEmpty { "Server" }
        if (!isTaken(root, profiles)) return root
        var n = 2
        while (isTaken("$root ($n)", profiles)) n++
        return "$root ($n)"
    }
}
