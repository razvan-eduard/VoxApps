package com.voxapps.commander.data.preferences

import androidx.compose.runtime.Immutable

import com.voxapps.commander.utils.Strings

/**
 * Immutable snapshot of all persisted application settings.
 * This is the reactive payload emitted by SettingsRepository.
 * AppStateManager combines this with runtime state to produce AppState.
 */
@Immutable
data class AppSettings(
    // --- API / CLOUD ---
    // Backup transport only, and always empty on a settings emission. The credentials live in the
    // encrypted store and are served by SettingsRepository.credentialsFlow / getCredentialsSnapshot;
    // these fields exist so an export can carry them and an import can put them back. Reading one
    // off a live AppSettings gets you nothing, which is the point — there is one route to a secret.
    //
    // engineApiKeys holds one credential per engine, keyed by the engine key. The two single-key
    // fields, apiKey and picovoiceAccessKey, are written beside it and honoured on import, so a
    // backup moves in both directions between this build and one that knows those two alone.
    val engineApiKeys: Map<String, String> = emptyMap(),
    val apiKey: String? = null,

    // --- LANGUAGE ---
    val language: String = Strings.Preferences.DEFAULT_LANGUAGE,
    val voiceLanguage: String = Strings.Preferences.DEFAULT_LANGUAGE,
    val voiceLanguageAutoDetect: Boolean = false,
    val modelFilterLang: String = Strings.Preferences.DEFAULT_LANGUAGE,

    // --- VOICE ENGINE ---
    val voiceProcessor: String = Strings.Preferences.DEFAULT_PROCESSOR,
    val activeVoiceModelId: String? = null,

    // --- INTENT ENGINE ---
    val aiProcessor: String = Strings.Preferences.DEFAULT_PROCESSOR,
    val activeIntentModelId: String? = null,
    val cloudIntelligenceEnabled: Boolean = false,

    // --- PER-ENGINE MODEL SELECTIONS ---
    val engineModelSelections: Map<String, String> = emptyMap(),

    // --- WAKE WORD ---
    val wakeWord: String = "hi vosk",
    val wakeWordEnabled: Boolean = false,
    val wakeWordModelPath: String? = null,
    /** The wake-word model the user picked, as an id like every other engine's selection.
     *
     *  Separate from [activeVoiceModelId] on purpose: the two engines can share a key (`wake_vosk`
     *  is both a voice and a wake-word engine) but not a choice — someone may want a large model for
     *  transcription and a small one always resident for the wake word.
     *
     *  A pick on the wake-word screen writes the same id to [wakeWordModelPath], whatever that name
     *  says. The two can differ: an import and the id of a restored backup are written here alone,
     *  and a change of the wake-word engine clears that one alone. Where no id is stored for this
     *  one, the settings flow reads that one here. */
    val activeWakeModelId: String? = null,
    val commandQueueEnabled: Boolean = true,
    val wakeWordProfileJson: String? = null,
    val wakeWordEngineType: String = "vosk",
    /** Backup transport only — see the note on [apiKey]. */
    val picovoiceAccessKey: String? = null,
    val wakeWordSensitivity: String = "medium", // "low", "medium", "high"
    val wakeWordAecEnabled: Boolean = false, // AEC for wake word during media/TTS playback
    val wakeWordMusicDuckEnabled: Boolean = true, // require higher OpenWakeWord confidence during music playback
    val sttSensitivity: String = "medium", // "low", "medium", "high" — microphone sensitivity for STT listening

    // --- OFFLINE FALLBACK ---
    val offlineFallbackTimeout: Int = 10,
    val defaultOfflineModel: String = "tiny",
    val defaultVoiceFallbackProcessor: String? = null,
    val defaultVoiceFallbackModel: String? = null,
    val defaultIntentFallbackProcessor: String? = null,
    val defaultIntentFallbackModel: String? = null,

    // --- LOGGING --- (same shape as every other Vox app's pair, see com.voxapps.logging.Logger)
    val debugLoggingEnabled: Boolean = false,
    val debugToastsEnabled: Boolean = false,
    val themeDarkMode: String = "SYSTEM", // "SYSTEM", "LIGHT", "DARK"
    val themeColored: Boolean = false,    // true = Material You dynamic color (Android 12+)

    // --- VULKAN ---
    val vulkanIncompatible: Boolean = false,
    val vulkanProbeDone: Boolean = false,
    val vulkanRuntimeAttempt: Boolean = false,
    val vulkanRuntimeVerified: Boolean = false,

    // --- GPU ACCELERATION (per-engine, experimental) ---
    // One state machine, two engines (whisper STT, llama NLU). The two *enabled* flags are the
    // user's choice and ride a backup; everything else is this device's verdict — probe outcome,
    // crash-strike bookkeeping, runtime cookie — and is always excluded from export, like the
    // legacy vulkan* fields above that the whisper half of this state supersedes.
    val whisperGpuEnabled: Boolean = false,
    val llamaGpuEnabled: Boolean = false,
    val whisperGpuIncompatible: Boolean = false,
    val whisperGpuProbeDone: Boolean = false,
    val whisperGpuProbeAttempts: Int = 0,
    val whisperGpuRuntimeAttempt: Boolean = false,
    val whisperGpuRuntimeVerified: Boolean = false,
    val whisperGpuCrashStrikes: Int = 0,
    val llamaGpuIncompatible: Boolean = false,
    val llamaGpuProbeDone: Boolean = false,
    val llamaGpuProbeAttempts: Int = 0,
    val llamaGpuRuntimeAttempt: Boolean = false,
    val llamaGpuRuntimeVerified: Boolean = false,
    val llamaGpuCrashStrikes: Int = 0,
    /** One-shot guard for the whisper-Vulkan retirement rewrite — see the migration in
     *  [SettingsRepositoryImpl]. Rides exports like the other migration flags, and is the one of
     *  them that a restore writes back: a backup in which it is not set makes the next start run
     *  the rewrite again, and one in which it is set does not. */
    val gpuStateMigrated: Boolean = false,

    // --- WHISPER ENGINE (DLC) ---
    val isWhisperSystemEnabled: Boolean = false,

    // --- GOOGLE ON-DEVICE SUPPORT ---
    // Gates engines the schema marks with the "google_service" capability (system speech
    // recognition, the LLM engines on LiteRT-LM). Separate from cloudIntelligenceEnabled: those
    // services run on the phone, but they are Google-operated and opaque about what leaves it.
    // Off by default, like the cloud toggle: anything Google-operated is an explicit opt-in.
    val googleServicesEnabled: Boolean = false,

    // --- REMOTE REPOSITORY ---
    val modelRepoBaseUrl: String = Strings.Preferences.DEFAULT_MODEL_REPO_URL,

    /** Whether the schemas come from the repository at all. On — the default — the repository is
     *  the source of truth and its copies are kept in filesDir. Off is the deliberate choice to run
     *  exactly what this build shipped with, and turning it off deletes the downloaded copies. */
    val useRemoteSchemas: Boolean = true,

    /** Whether the one-time discard of the saved schema copies has run — see
     *  SchemaCatalog.discardCopiesFromOlderScheme. Set once, never shown to the user. */
    val schemaStoreMigrated: Boolean = false,
    /** Whether the one-time selection of the imports in the single slots has run. */
    val importSelectionMigrated: Boolean = false,
    /** Whether the one-time rewrite of single-slot custom-model entries as named imports has run. */
    val multiImportMigrated: Boolean = false,

    // --- DEFAULT APPS PER DOMAIN ---
    /** Map of domain -> package name. e.g. "audio" -> "com.spotify.music" */
    val defaultAppPackages: Map<String, String> = emptyMap(),

    /** Map of domain -> list of package names the user selected for that domain. */
    val domainAppPackages: Map<String, List<String>> = emptyMap(),

    /** User-defined custom domain names (e.g. "notes_apps", "fitness"). */
    val customDomains: List<String> = emptyList(),

    /** Map of domain -> filter mode ("all", "user", "system"). */
    val domainAppFilters: Map<String, String> = emptyMap(),

    /** Cached list of installed apps as JSON (for fast startup). Null = not scanned yet. */
    val appCacheJson: String? = null,

    // --- MODEL DOWNLOAD STATE ---
    val downloadedModelIds: Set<String> = emptySet(),
    val customModelPaths: Map<String, String> = emptyMap(),

    // --- DOWNLOAD PREFERENCE ---
    /** "wifi_only" or "wifi_and_metered" */
    val downloadPreference: String = "wifi_and_metered",

    // --- MEDIA / EXTERNAL SERVICES ---
    val spotifyClientId: String? = null,
    val pipedApiUrl: String? = null,
    val pipedRegion: String? = null,
    val youtubeUrlEngine: String = "piped", // "piped" or "newpipe"

    /** Packages that trigger return-to-previous-app after intent execution. */
    val returnAfterActionApps: List<String> = emptyList(),

    /** Allow external automation apps (MacroDroid, Tasker) to trigger voice assistant via broadcast. */
    val externalTriggerEnabled: Boolean = true,

    // --- SEARCH PROVIDER API KEYS ---
    /** Map of provider name -> API key (stored encrypted) */
    val searchProviderApiKeys: Map<String, String> = emptyMap(),

    /** Category -> chosen provider name. The category's own `defaultProvider` is what applies
     *  until someone chooses otherwise; only a deliberate choice is stored here, so a schema that
     *  changes its default still moves users who never expressed one. */
    val searchProviderSelections: Map<String, String> = emptyMap(),

    // --- TTS ---
    val ttsEnabled: Boolean = true,
    /** The TTS picker stores whatever `getEngineKeysByType("tts")` returned, so this holds a
     *  models.json engine key ("piper_tts"), not the short name. Legacy spellings that may survive
     *  in an old backup are normalised on read by SettingsRepositoryImpl.normalizeEngineKey. */
    val ttsEngineType: String = "android",
    val ttsSpeechRate: Float = 1.0f,
    val ttsPitch: Float = 1.0f,
    val ttsAudioFocusMode: String = "duck", // "none", "duck", "pause"
    val overlayTextSize: Float = 1.0f, // multiplier for overlay text size
    /** The user's explicitly picked Piper voice model id (e.g. "vits-piper-en_US-lessac-medium").
     *  null = no explicit pick yet: TtsManager then takes the first model of the engine's list that
     *  is downloaded. */
    val piperVoiceModelId: String? = null,

    // --- APP ALIASES ---
    val appAliasRules: List<AppAliasRule> = emptyList(),

    // --- LOCATION (shared :core:location module) ---
    /** "Home town" fallback, used when GPS/cache are unavailable or [locationAlwaysUseHomeTown] is on. */
    val locationHomeTownLat: Double? = null,
    val locationHomeTownLon: Double? = null,
    /** [com.voxapps.location.LocationCacheTtl] enum name, e.g. "ONE_DAY". */
    val locationCacheTtl: String = "ONE_DAY",
    val locationAlwaysUseHomeTown: Boolean = false,

    // --- BACKUP & RESTORE (local, shared :core:backup module's VoxBackupSettingsCard) ---
    // Mirrors vox-hub's AppBackupConfig shape/names — this is the same concept, just persisted
    // locally for this app's own "back up to a file I pick right now" button, independent of any
    // Hub-triggered IPC export (which always carries its own explicit scope/secrets parameters).
    val backupIncludeSettings: Boolean = true,
    val backupIncludeData: Boolean = true,
    val backupIncludeApiKeys: Boolean = false,
    /** Wire-format string per [com.voxapps.ipc.VoxIpc.IMPORT_MODE_MERGE] etc. (same lowercase
     *  convention as vox-hub's `HubSettings.importMode`, parsed via
     *  [com.voxapps.backup.VoxImportMode.fromWireValue]) — governs only this app's own local
     *  restore-from-file button. */
    val backupImportMode: String = "merge",

    // --- FIRST LAUNCH / TUTORIAL ---
    val firstLaunchCompleted: Boolean = false,
    val tutorialCompleted: Boolean = false,

    ) {
    /**
     * Key for custom model path: "engineKey" or "engineKey_langCode"
     */
    fun customModelPathKey(engineKey: String, langCode: String? = null): String {
        return if (langCode != null) "${engineKey}_$langCode" else engineKey
    }

    fun isModelDownloaded(modelId: String): Boolean = modelId in downloadedModelIds

    fun getCustomModelPath(engineKey: String, langCode: String? = null): String? {
        return customModelPaths[customModelPathKey(engineKey, langCode)]
    }

    /**
     * Every language [engineKey] has a model for in its single slots, with the path.
     *
     * Read from the stored keys: with a written-down list of languages to ask for, a model stored
     * for any other language would never be found.
     */
    fun customModelPathsByLanguage(engineKey: String): Map<String, String> {
        val prefix = "${engineKey}_"
        return customModelPaths
            // Slugged multi-import entries are keyed by their full `custom:` id and answered by
            // [importsFor]; this legacy accessor must not misread one as a language.
            .filterKeys { !it.startsWith("custom:") && it.startsWith(prefix) && it.length > prefix.length }
            .mapKeys { (key, _) -> key.removePrefix(prefix) }
    }

    /**
     * The slugged imports stored for [engineKey] (and [langCode], where the engine keeps one per
     * language): id -> path, insertion-ordered. Legacy single-slot entries are not returned here —
     * [getCustomModelPath] still answers those until the one-shot migration rewrites them.
     */
    fun importsFor(engineKey: String, langCode: String? = null): Map<String, String> =
        customModelPaths.filterKeys { key ->
            com.voxapps.commander.domain.model.ImportedModelId.slugOf(key) != null &&
                com.voxapps.commander.domain.model.ImportedModelId.engineOf(key) == engineKey &&
                com.voxapps.commander.domain.model.ImportedModelId.langOf(key) == langCode
        }
}
