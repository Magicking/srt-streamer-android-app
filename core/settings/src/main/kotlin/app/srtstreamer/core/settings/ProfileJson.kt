package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * JSON form of profiles, used both for storage and for import/export. Settings are written with
 * the [SettingsMapper.Keys] names and read back through [SettingsMapper.fromMap], so a missing,
 * unknown or out-of-range value falls back to that field's default instead of failing.
 */
object ProfileJson {
    const val FORMAT = "srt-streamer-profiles"
    const val VERSION = 1

    private val json = Json { prettyPrint = false }
    private val pretty = Json { prettyPrint = true }

    // ---- Storage: ids included ----

    fun encodeStore(profiles: List<ServerProfile>): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonArray {
            for (p in profiles) {
                add(
                    buildJsonObject {
                        put("id", p.id)
                        put("name", p.name)
                        put("settings", settingsToJson(p.settings))
                    },
                )
            }
        },
    )

    /** Profiles from storage. Throws on text that is not a JSON array of profile objects. */
    fun decodeStore(text: String): List<ServerProfile> {
        val array = json.parseToJsonElement(text) as? JsonArray ?: error("profiles store is not a JSON array")
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj.string("id") ?: return@mapNotNull null
            ServerProfile(
                id = id,
                name = ProfileNames.normalize(obj.string("name") ?: "").ifEmpty { "Server" },
                settings = settingsFromJson(obj["settings"] as? JsonObject),
            )
        }
    }

    // ---- Export: no ids, wrapped in an envelope ----

    fun encodeExport(profiles: List<ServerProfile>): String = pretty.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("format", FORMAT)
            put("version", VERSION)
            put(
                "profiles",
                buildJsonArray {
                    for (p in profiles) {
                        add(
                            buildJsonObject {
                                put("name", p.name)
                                put("settings", settingsToJson(p.settings))
                            },
                        )
                    }
                },
            )
        },
    )

    /** One entry read from an export: a name (possibly blank) and its settings. */
    data class ImportedEntry(val name: String, val settings: AppSettings)

    data class DecodedExport(val entries: List<ImportedEntry>, val skipped: Int)

    /**
     * Reads an export. Accepts the envelope written by [encodeExport] or a bare array of profile
     * objects. Entries that are not objects are skipped and counted.
     */
    fun decodeExport(text: String): DecodedExport {
        val root = try {
            json.parseToJsonElement(text)
        } catch (e: Exception) {
            throw ProfileImportException("The file is not valid JSON.", e)
        }
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                val format = root.string("format")
                if (format != null && format != FORMAT) throw ProfileImportException("The file is not an SRT Streamer profile export.")
                val version = (root["version"] as? JsonPrimitive)?.intOrNull ?: VERSION
                if (version > VERSION) {
                    throw ProfileImportException("The file was made by a newer version of the app (format $version).")
                }
                root["profiles"] as? JsonArray ?: throw ProfileImportException("The file has no profiles.")
            }
            else -> throw ProfileImportException("The file is not an SRT Streamer profile export.")
        }
        var skipped = 0
        val entries = array.mapNotNull { element ->
            val obj = element as? JsonObject
            if (obj == null) {
                skipped++
                return@mapNotNull null
            }
            ImportedEntry(obj.string("name") ?: "", settingsFromJson(obj["settings"] as? JsonObject))
        }
        return DecodedExport(entries, skipped)
    }

    // ---- Settings ----

    fun settingsToJson(settings: AppSettings): JsonObject = buildJsonObject {
        for ((key, value) in SettingsMapper.toMap(settings)) {
            when (value) {
                is Int -> put(key, value)
                is Long -> put(key, value)
                is Boolean -> put(key, value)
                is String -> put(key, value)
                else -> error("unsupported settings value for $key")
            }
        }
    }

    fun settingsFromJson(obj: JsonObject?): AppSettings {
        if (obj == null) return AppSettings()
        val map = HashMap<String, Any?>(obj.size * 2)
        for ((key, element) in obj) {
            val p = element as? JsonPrimitive ?: continue
            map[key] = when {
                p.isString -> p.content
                p.booleanOrNull != null -> p.booleanOrNull
                // fromMap accepts Int or Long for every numeric field.
                p.longOrNull != null -> p.longOrNull
                else -> null
            }
        }
        return SettingsMapper.fromMap(map)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
