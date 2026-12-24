package com.voxapps.hub.domain.backup

import org.json.JSONObject

/**
 * Per-app backup configuration — one persisted, per-package setting shared by both the manual Export
 * button and [BackupWorker]. [includeSettings]/[includeData] both false means "skip this app
 * entirely" (no app has a master toggle of its own). For a satellite [includeApiKeys] adds nothing
 * without [includeSettings] (it hands out secrets only along with its settings), nor does
 * [includeAttachments] without [includeData] (attachments are part of an app's record data).
 * Commander does not read the scope: its export holds its settings with either of the two on, and
 * its API keys with [includeApiKeys] on.
 */
data class AppBackupConfig(
    val includeSettings: Boolean = true,
    val includeData: Boolean = true,
    val includeApiKeys: Boolean = false,
    val includeAttachments: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("includeSettings", includeSettings)
        put("includeData", includeData)
        put("includeApiKeys", includeApiKeys)
        put("includeAttachments", includeAttachments)
    }

    companion object {
        val DEFAULT = AppBackupConfig()

        fun fromJson(json: JSONObject): AppBackupConfig = AppBackupConfig(
            includeSettings = json.optBoolean("includeSettings", true),
            includeData = json.optBoolean("includeData", true),
            includeApiKeys = json.optBoolean("includeApiKeys", false),
            includeAttachments = json.optBoolean("includeAttachments", false)
        )

        /** Encodes the full per-package map as one JSON string for DataStore storage. */
        fun encodeMap(map: Map<String, AppBackupConfig>): String {
            val root = JSONObject()
            map.forEach { (pkg, cfg) -> root.put(pkg, cfg.toJson()) }
            return root.toString()
        }

        /** Decodes a DataStore string back into a map. Malformed/blank input yields an empty map —
         *  every app then falls back to [DEFAULT] via [configFor], not a crash. */
        fun decodeMap(json: String): Map<String, AppBackupConfig> = try {
            val root = JSONObject(json)
            root.keys().asSequence().associateWith { pkg -> fromJson(root.getJSONObject(pkg)) }
        } catch (e: Exception) {
            emptyMap()
        }
    }
}

/** An app with no entry in the map gets [AppBackupConfig.DEFAULT]: Settings and Data on, API keys and
 *  Attachments off. */
fun Map<String, AppBackupConfig>.configFor(packageName: String): AppBackupConfig =
    this[packageName] ?: AppBackupConfig.DEFAULT
