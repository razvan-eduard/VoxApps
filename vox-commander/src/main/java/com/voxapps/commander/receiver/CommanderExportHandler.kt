package com.voxapps.commander.receiver

import com.voxapps.backup.VoxSettingsRoundTrip
import com.voxapps.commander.data.preferences.AppSettings
import com.voxapps.commander.data.preferences.Credentials
import com.voxapps.commander.domain.intent.model.FastMapRule
import com.voxapps.commander.utils.Strings

/**
 * The export/import of Commander's own settings and FastMap rules, kept apart from the
 * BroadcastReceiver so it's unit-testable without Android. [AppSettings] has fields for real secrets
 * among the ordinary preferences, so [buildExportJson] sets every one of them itself, to the stored
 * key or to nothing, rather than rely on them to be empty. [parsePortableSettings] is the
 * import-side mirror: parses an exported blob back into an [AppSettings], which the caller then
 * merges into the current on-device settings via
 * [com.voxapps.commander.data.preferences.SettingsRepository.restoreImportedSettings] — that merge,
 * not this parse, is what guarantees the excluded fields are preserved rather than reset to
 * [AppSettings]'s bare defaults.
 *
 * [buildFastMapRulesJson]/[parseFastMapRules] are the FastMap rules' own round-trip —
 * [FastMapRule] is a flat data class with no secrets/paths, so it serializes via plain Gson
 * reflection (no hand-maintained field list to drift out of sync, same reasoning as
 * [buildExportJson] itself). One schema serves Hub's whole-device backup (via
 * [com.voxapps.commander.receiver.VoxCommandReceiver]), the backup to a file in the settings
 * screen, and the "Import/Export Rules JSON" file picker in the Rules Manager screen.
 */
object CommanderExportHandler {

    /** The models.json key for Porcupine, whose licence key is a credential like any other. A
     *  literal because this object is deliberately free of Android and service-layer imports. */
    private const val PORCUPINE_ENGINE_KEY = "wake_porcupine"

    /**
     * Fields deliberately excluded from [buildExportJson] unless [includeSecrets] is set:
     *  - Secrets: [AppSettings.engineApiKeys] and the single-key fields beside it
     *    ([AppSettings.apiKey], [AppSettings.picovoiceAccessKey]), plus
     *    [AppSettings.searchProviderApiKeys]. None of the encrypted ones are carried on [settings]
     *    — they live in the encrypted store and reach this function through [credentials] and
     *    [searchProviderApiKeys], never through the DataStore-backed settings flow. The
     *    [AppSettings] fields exist so that a backup can carry them and [SettingsRepository
     *    .restoreImportedSettings] can put them back; they are transport, not state.
     * Always excluded, regardless of [includeSecrets]:
     *  - [AppSettings.customModelPaths], raw local filesystem paths that mean nothing on another
     *    device/after reinstall, and [AppSettings.wakeWordModelPath] with them. The import *files*
     *    cannot travel in a settings backup, but the *selections* naming them do — an
     *    ImportedModelId's slug is derived from the filename, so re-importing the same file on
     *    the restored device reconstructs the same id and the restored selection starts working
     *    again without being re-picked.
     *  - Pure caches and this device's own findings:
     *    [AppSettings.appCacheJson], [AppSettings.downloadedModelIds],
     *    [AppSettings.vulkanIncompatible], [AppSettings.vulkanProbeDone],
     *    [AppSettings.vulkanRuntimeAttempt], [AppSettings.vulkanRuntimeVerified], and the
     *    per-engine GPU verdict fields (the whisperGpu-/llamaGpu-prefixed probe, strike and
     *    cookie state) — this device's proof, meaningless on another. The two GPU *enabled*
     *    flags ride: they are the user's wish, and the restored device goes by its own verdict
     *    beside them.
     *  - [AppSettings.wakeWordProfileJson]: a trained voice-print blob.
     * Everything else (language, engine choices, wake word tuning, TTS, app aliases, domain-app
     * selections, etc.) is exported. Which of it a restore puts back stands in the doc of
     * `restoreImportedSettings`.
     */
    fun buildExportJson(
        settings: AppSettings,
        includeSecrets: Boolean = false,
        searchProviderApiKeys: Map<String, String> = emptyMap(),
        // Deliberately has no default. A caller that forgot it would export a backup whose secrets
        // are silently empty — indistinguishable from a backup made without them, and only
        // discovered on the restore that was supposed to bring the keys back.
        credentials: Credentials
    ): String {
        val portable = settings.copy(
            engineApiKeys = if (includeSecrets) credentials.byEngine else emptyMap(),
            // Written alongside the map so a backup taken here also restores on a build that knows
            // these two alone. Costs two fields and removes a one-way door.
            apiKey = if (includeSecrets) credentials.forEngine(Strings.AiProcessors.OPENAI) else null,
            picovoiceAccessKey = if (includeSecrets) credentials.forEngine(PORCUPINE_ENGINE_KEY) else null,
            searchProviderApiKeys = if (includeSecrets) searchProviderApiKeys else emptyMap(),
            wakeWordModelPath = null,
            customModelPaths = emptyMap(),
            appCacheJson = null,
            downloadedModelIds = emptySet(),
            vulkanIncompatible = false,
            vulkanProbeDone = false,
            vulkanRuntimeAttempt = false,
            vulkanRuntimeVerified = false,
            whisperGpuIncompatible = false,
            whisperGpuProbeDone = false,
            whisperGpuProbeAttempts = 0,
            whisperGpuRuntimeAttempt = false,
            whisperGpuRuntimeVerified = false,
            whisperGpuCrashStrikes = 0,
            llamaGpuIncompatible = false,
            llamaGpuProbeDone = false,
            llamaGpuProbeAttempts = 0,
            llamaGpuRuntimeAttempt = false,
            llamaGpuRuntimeVerified = false,
            llamaGpuCrashStrikes = 0,
            wakeWordProfileJson = null
        )
        return VoxSettingsRoundTrip.toJson(portable)
    }

    /**
     * Returns `null` if [json] doesn't parse as [AppSettings]: it is no JSON object, or it holds a
     * value that Gson can't read into its field. An unknown key is skipped and an absent one keeps
     * its default, since every parameter has one and Gson then builds the object through the
     * constructor without arguments. So a foreign JSON object parses too, as the defaults.
     *
     * An explicit `null` under the key of a String or a collection is written past Kotlin's
     * non-null types: the property is genuinely `null` at runtime. A Boolean or a number keeps its
     * default. Every collection-typed field, and [AppSettings.locationCacheTtl], is coalesced back
     * to its default here, once, so no caller has to re-derive this. Under the key of any other
     * non-null String, `copy` throws on the `null`.
     */
    fun parsePortableSettings(json: String): AppSettings? =
        VoxSettingsRoundTrip.parseOrNull(json, AppSettings::class.java) { parsed ->
            parsed.copy(
                engineModelSelections = parsed.engineModelSelections ?: emptyMap(),
                downloadedModelIds = parsed.downloadedModelIds ?: emptySet(),
                customModelPaths = parsed.customModelPaths ?: emptyMap(),
                defaultAppPackages = parsed.defaultAppPackages ?: emptyMap(),
                domainAppPackages = parsed.domainAppPackages ?: emptyMap(),
                customDomains = parsed.customDomains ?: emptyList(),
                domainAppFilters = parsed.domainAppFilters ?: emptyMap(),
                searchProviderApiKeys = parsed.searchProviderApiKeys ?: emptyMap(),
                searchProviderSelections = parsed.searchProviderSelections ?: emptyMap(),
                // Gson leaves a written null behind a non-null type — every collection here is
                // coalesced once for exactly that reason, and a new one is no exception.
                engineApiKeys = parsed.engineApiKeys ?: emptyMap(),
                returnAfterActionApps = parsed.returnAfterActionApps ?: emptyList(),
                appAliasRules = parsed.appAliasRules ?: emptyList(),
                locationCacheTtl = parsed.locationCacheTtl ?: "ONE_DAY"
            )
        }

    fun buildFastMapRulesJson(rules: List<FastMapRule>): String = VoxSettingsRoundTrip.toJson(rules)

    /** Returns `null` if [json] doesn't parse as an array of [FastMapRule] (e.g. a corrupt import
     *  file), and for an empty file too, so callers never have to distinguish "empty file" from
     *  "unparseable file". As in [parsePortableSettings], a foreign JSON object parses as the
     *  defaults, here as a rule of its own. Unlike there, nothing is coalesced: an explicit `null`
     *  under the key of a String or a list stays in the rule. */
    fun parseFastMapRules(json: String): List<FastMapRule>? =
        VoxSettingsRoundTrip.parseOrNull(json, Array<FastMapRule>::class.java)?.toList()
}
