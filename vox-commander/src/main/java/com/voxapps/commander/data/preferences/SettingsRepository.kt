package com.voxapps.commander.data.preferences

import kotlinx.coroutines.flow.Flow

/**
 * Single source of truth for all persisted settings.
 * Wraps DataStore and exposes reactive Flows + suspend writers.
 * AppStateManager observes [settingsFlow] and combines with runtime state.
 *
 * Flow: UI write → AppStateManager → SettingsRepository → DataStore → Flow → AppStateManager → UI
 */
interface SettingsRepository {

    companion object {
        /** Engine ids for the per-engine GPU state — deliberately not schema engine keys: the
         *  GPU question is about the two native runtimes, not about catalogue entries. */
        const val GPU_WHISPER = "whisper"
        const val GPU_LLAMA = "llama"
    }

    /**
     * Reactive snapshot of all persisted settings.
     * Emits a new [AppSettings] whenever any value changes.
     */
    val settingsFlow: Flow<AppSettings>

    /**
     * Bulk-applies the fields of [imported] EXCEPT raw local paths (customModelPaths), the model id
     * in wakeWordModelPath and caches/findings of this device (appCacheJson/downloadedModelIds/the
     * vulkan flags/the per-engine GPU verdicts/wakeWordProfileJson) — an export blanks those.
     * useRemoteSchemas and the migration flags other than gpuStateMigrated are in an export and are
     * left alone here all the same. Secrets (engineApiKeys/apiKey/picovoiceAccessKey/
     * searchProviderApiKeys) are applied only where [imported] actually carries a value (non-null /
     * non-empty) — an export made without `includeSecrets` leaves them at their [AppSettings]
     * defaults, so the current on-device value is preserved rather than cleared; an export made with
     * it overwrites them. Used by Vox Hub's import flow
     * ([com.voxapps.commander.receiver.VoxCommandReceiver]'s `OP_IMPORT`) and by the restore from a
     * file in the settings screen.
     */
    suspend fun restoreImportedSettings(imported: AppSettings)

    // --- SYNCHRONOUS READS (for non-coroutine consumers) ---
    fun getSettingsSnapshot(): AppSettings

    /**
     * The API keys of the encrypted store, managed like the DataStore one: [credentialsFlow] to
     * observe, [getCredentialsSnapshot] to read, [setEngineApiKey] and [setSearchProviderApiKey] to
     * write.
     *
     * A settings emission carries no copy of them in [AppSettings]. A copy there could disagree with
     * the store, and which caller got the stale one would be decided by which line of code it
     * happened to call.
     */
    val credentialsFlow: Flow<Credentials>
    fun getCredentialsSnapshot(): Credentials

    // --- SYNCHRONOUS WRITE (the legacy whisper crash cookie; the startup check clears it) ---
    fun setVulkanRuntimeAttemptSync(active: Boolean)

    /**
     * Stores (or clears, when [key] is null or blank) the credential for [engineKey].
     *
     * One per engine, addressed by the same key the schema uses. There is no per-service setter to
     * add when an engine is added: an engine declaring `requires_api_key` is already asking for a
     * slot, and this provides it.
     */
    suspend fun setEngineApiKey(engineKey: String, key: String?)

    // --- LANGUAGE ---
    suspend fun setLanguage(lang: String)
    suspend fun setVoiceLanguage(lang: String)
    suspend fun setVoiceLanguageAutoDetect(enabled: Boolean)
    suspend fun setModelFilterLang(lang: String)

    // --- VOICE ENGINE ---
    suspend fun setVoiceProcessor(processor: String)
    suspend fun setActiveVoiceModelId(modelId: String?)
    suspend fun setActiveWakeModelId(modelId: String?)

    // --- INTENT ENGINE ---
    suspend fun setAiProcessor(processor: String)
    suspend fun setActiveIntentModelId(modelId: String?)
    suspend fun setCloudIntelligenceEnabled(enabled: Boolean)
    suspend fun setGoogleServicesEnabled(enabled: Boolean)

    /** Forgets the stored selections that name one of [engineKeys] — processor choices, their
     *  active model ids, per-engine model memories, TTS engine, offline fallbacks, but not the
     *  wake-word engine — in one atomic edit. Removing the preference (rather than writing some
     *  substitute value) is the point: the next read resolves the same schema-driven default a
     *  fresh install would. */
    suspend fun clearEngineSelections(engineKeys: Set<String>)

    // --- PER-ENGINE MODEL SELECTIONS ---
    suspend fun setEngineModelSelection(engineKey: String, modelId: String)

    // --- WAKE WORD ---
    suspend fun setWakeWord(word: String)
    suspend fun setWakeWordEnabled(enabled: Boolean)
    suspend fun setWakeWordModelPath(path: String?)
    suspend fun setCommandQueueEnabled(enabled: Boolean)
    suspend fun setWakeWordProfile(profileJson: String?)
    fun getWakeWordProfileJson(): String?
    suspend fun setWakeWordEngineType(engineType: String)
    suspend fun setWakeWordSensitivity(sensitivity: String)
    suspend fun setWakeWordAecEnabled(enabled: Boolean)
    suspend fun setWakeWordMusicDuckEnabled(enabled: Boolean)
    suspend fun setSttSensitivity(sensitivity: String)

    // --- OFFLINE FALLBACK ---
    suspend fun setOfflineFallbackTimeout(seconds: Int)
    suspend fun setDefaultOfflineModel(modelId: String)
    suspend fun clearDefaultOfflineModel()
    suspend fun setDefaultVoiceFallback(processor: String, modelId: String)
    suspend fun clearDefaultVoiceFallback()
    suspend fun setDefaultIntentFallback(processor: String, modelId: String)
    suspend fun clearDefaultIntentFallback()
    suspend fun clearDefaultOfflineFallback()

    // --- LOGGING ---
    suspend fun setDebugLoggingEnabled(enabled: Boolean)
    suspend fun setDebugToastsEnabled(enabled: Boolean)
    suspend fun setThemeDarkMode(mode: String)
    suspend fun setThemeColored(colored: Boolean)

    // --- GPU ACCELERATION (per-engine) ---
    // One setter family for both engines; [engine] is GPU_WHISPER or GPU_LLAMA. The sync cookie
    // setter returns once the cookie is on disk: on an unverified device it is armed ahead of the
    // GPU inference of transcribe, processCommand and rawPrompt, and for llama ahead of the model
    // load too, and a native crash there gives the process no chance to write anything afterwards.
    suspend fun setGpuEnabled(engine: String, enabled: Boolean)
    suspend fun setGpuIncompatible(engine: String, incompatible: Boolean)
    suspend fun setGpuProbeDone(engine: String, done: Boolean)
    suspend fun setGpuProbeAttempts(engine: String, attempts: Int)
    suspend fun setGpuRuntimeVerified(engine: String, verified: Boolean)
    suspend fun setGpuCrashStrikes(engine: String, strikes: Int)
    fun setGpuRuntimeAttemptSync(engine: String, attempted: Boolean)

    /** Forgets this device's verdict for [engine] — probe outcome, attempt count, strikes,
     *  runtime verification — the "Test again" action. The enabled flag is untouched: wanting
     *  GPU and the device having proven it are different facts. */
    suspend fun clearGpuVerdict(engine: String)

    // --- WHISPER ENGINE (DLC) ---
    suspend fun setWhisperSystemEnabled(enabled: Boolean)

    // --- REMOTE REPOSITORY ---
    suspend fun setModelRepoBaseUrl(url: String)
    suspend fun setUseRemoteSchemas(enabled: Boolean)
    suspend fun setSchemaStoreMigrated(done: Boolean)

    /** See [AppSettings.importSelectionMigrated]. */
    suspend fun setImportSelectionMigrated(done: Boolean)
    suspend fun setMultiImportMigrated(done: Boolean)

    /**
     * Empties the settings store, leaving every setting at its default.
     *
     * Deliberately narrow: the DataStore only. Credentials live in the encrypted store and model
     * files on disk, and someone resetting *settings* is not asking to re-enter their API keys or to
     * lose those files — a reset that takes them with it is one nobody dares press. What this store
     * knows about the files goes all the same: the downloaded marks and the paths of the imports are
     * entries in it, and so are the flags of the migrations that have run.
     */
    suspend fun clearAllSettings()

    // --- MODEL DOWNLOAD STATE ---
    suspend fun setModelDownloaded(modelId: String, isDownloaded: Boolean)

    // --- CUSTOM MODEL PATHS ---
    suspend fun setCustomModelPath(engineKey: String, path: String, langCode: String? = null)
    /** Stores/removes one named import; [importId] is a slugged [ImportedModelId]. */
    suspend fun putImport(importId: String, path: String)
    suspend fun removeImport(importId: String)

    // --- DEFAULT APPS PER DOMAIN ---
    suspend fun setDefaultAppPackage(domain: String, packageName: String?)
    suspend fun setDomainApps(domain: String, packages: List<String>)
    suspend fun setDomainAppFilter(domain: String, filter: String)
    suspend fun setAppCache(json: String)
    suspend fun clearAppCache()
    suspend fun addCustomDomain(name: String)
    suspend fun removeCustomDomain(name: String)

    // --- MEDIA / EXTERNAL SERVICES ---
    fun getSpotifyClientIdSync(): String?
    fun getPipedApiUrlSync(): String?
    fun getPipedRegionSync(): String?
    fun getYoutubeUrlEngineSync(): String
    suspend fun setSpotifyClientId(clientId: String?)
    suspend fun setPipedApiUrl(url: String?)
    suspend fun setPipedRegion(region: String?)
    suspend fun setYoutubeUrlEngine(engine: String)
    fun getReturnAfterActionAppsSync(): List<String>
    suspend fun setReturnAfterActionApps(apps: List<String>)
    fun getExternalTriggerEnabledSync(): Boolean
    suspend fun setExternalTriggerEnabled(enabled: Boolean)

    // --- SEARCH PROVIDER API KEYS ---
    /** Per-category provider choice — the same shape as the per-engine model selection above. */
    suspend fun setSearchProviderSelection(category: String, providerName: String)

    fun getSearchProviderApiKeySync(providerName: String): String?
    suspend fun setSearchProviderApiKey(providerName: String, key: String?)
    fun getAllSearchProviderApiKeys(): Map<String, String>

    // --- DOWNLOAD PREFERENCE ---
    suspend fun setDownloadPreference(preference: String)

    // --- DECLARATIVE API INTEGRATION OAUTH TOKENS (keyed by service id, e.g. "spotify") ---
    fun getServiceAccessTokenSync(serviceId: String): String?
    fun getServiceRefreshTokenSync(serviceId: String): String?
    fun getServiceTokenExpirySync(serviceId: String): Long
    suspend fun setServiceTokens(serviceId: String, accessToken: String?, refreshToken: String?, expiry: Long)

    /**
     * The client id a service's OAuth flow needs, as the user enters it in the integrations screen.
     *
     * For Spotify, the value under the DataStore key of its own is returned while none is stored
     * here.
     */
    fun getServiceClientIdSync(serviceId: String): String?
    suspend fun setServiceClientId(serviceId: String, clientId: String?)

    // --- DECLARATIVE API INTEGRATION DEVICE ID (keyed by service id) ---
    fun getServiceDeviceIdSync(serviceId: String): String?
    suspend fun setServiceDeviceId(serviceId: String, deviceId: String?)

    // --- TTS ---
    suspend fun setTtsEnabled(enabled: Boolean)
    suspend fun setTtsEngineType(engineType: String)
    suspend fun setTtsSpeechRate(rate: Float)
    suspend fun setTtsPitch(pitch: Float)
    suspend fun setTtsAudioFocusMode(mode: String)
    suspend fun setOverlayTextSize(size: Float)
    suspend fun setPiperVoiceModelId(id: String?)

    // --- APP ALIASES ---
    suspend fun setAppAliasRules(rules: List<AppAliasRule>)

    // --- LOCATION (Home Town / cache TTL / always-use, shared :core:location module) ---
    fun getLocationHomeTownLatSync(): Double?
    fun getLocationHomeTownLonSync(): Double?
    suspend fun setLocationHomeTown(lat: Double?, lon: Double?)
    fun getLocationCacheTtlSync(): String
    suspend fun setLocationCacheTtl(ttl: String)
    fun getLocationAlwaysUseHomeTownSync(): Boolean
    suspend fun setLocationAlwaysUseHomeTown(enabled: Boolean)

    // --- BACKUP & RESTORE (local) ---
    fun getBackupIncludeSettingsSync(): Boolean
    suspend fun setBackupIncludeSettings(enabled: Boolean)
    fun getBackupIncludeDataSync(): Boolean
    suspend fun setBackupIncludeData(enabled: Boolean)
    fun getBackupIncludeApiKeysSync(): Boolean
    suspend fun setBackupIncludeApiKeys(enabled: Boolean)
    fun getBackupImportModeSync(): String
    suspend fun setBackupImportMode(mode: String)

    // --- FIRST LAUNCH / TUTORIAL ---
    fun getFirstLaunchCompletedSync(): Boolean
    suspend fun setFirstLaunchCompleted(completed: Boolean)
    fun getTutorialCompletedSync(): Boolean
    suspend fun setTutorialCompleted(completed: Boolean)
}
