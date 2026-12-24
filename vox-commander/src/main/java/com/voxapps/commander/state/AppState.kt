package com.voxapps.commander.state

import androidx.compose.runtime.Immutable

import android.content.Context
import com.voxapps.commander.data.preferences.AppSettings
import com.voxapps.commander.domain.model.AppModel
import com.voxapps.commander.data.remote.EngineRuntime
import com.voxapps.commander.utils.Strings

/**
 * Centralized application state data class.
 * Contains all UI-relevant state in a single immutable object.
 * This is the reactive Single Source of Truth (SSOT).
 */
@Immutable
data class AppState(
    // --- UI LANGUAGE ---
    val language: String,

    // --- VOICE SETTINGS ---
    val voiceProcessor: String,
    val voiceLanguage: String,
    val voiceLanguageAutoDetect: Boolean,
    val modelFilterLang: String,
    val activeVoiceModelId: String?,
    val activeWakeModelId: String?,
    /** The path in the single import slot of the current voice engine, or null where that is empty.
     *  One field for whichever engine is selected, so a new engine that accepts imports needs none
     *  of its own. A named import is stored under its own id and does not show here. */
    val customVoiceModelPath: String?,

    // --- INTENT SETTINGS ---
    val aiProcessor: String,
    val activeIntentModelId: String?,
    val cloudIntelligenceEnabled: Boolean,
    val googleServicesEnabled: Boolean,
    
    // --- WAKE WORD SETTINGS ---
    val wakeWord: String,
    val wakeWordEnabled: Boolean,
    val wakeWordModelPath: String?,
    val commandQueueEnabled: Boolean,
    val wakeWordProfileJson: String?,
    val wakeWordEngineType: String,
    val wakeWordSensitivity: String,
    val wakeWordAecEnabled: Boolean,
    val wakeWordMusicDuckEnabled: Boolean,
    val sttSensitivity: String,
    val themeDarkMode: String,
    val themeColored: Boolean,
    val isWakeWordServiceListening: Boolean,
    val isVerboseLoggingEnabled: Boolean,
    // Per-engine GPU acceleration — the user's wish and this device's verdict, per engine.
    val whisperGpuEnabled: Boolean,
    val llamaGpuEnabled: Boolean,
    val whisperGpuIncompatible: Boolean,
    val whisperGpuProbeDone: Boolean,
    val whisperGpuRuntimeVerified: Boolean,
    val llamaGpuIncompatible: Boolean,
    val llamaGpuProbeDone: Boolean,
    val llamaGpuRuntimeVerified: Boolean,
    val isWhisperSystemEnabled: Boolean,
    val downloadPreference: String,

    // --- TTS SETTINGS ---
    val ttsEnabled: Boolean,
    val ttsEngineType: String = "android",
    val ttsSpeechRate: Float,
    val ttsPitch: Float,
    val ttsAudioFocusMode: String,
    val overlayTextSize: Float,
    val piperVoiceModelId: String? = null,
    val appAliasRules: List<com.voxapps.commander.data.preferences.AppAliasRule> = emptyList(),
    
    // --- API SETTINGS ---
    /** The API keys of the encrypted store, carried whole rather than unpacked into loose fields:
     *  the UI can read a credential through [AppStateManager] like the rest of its state, and there
     *  is one thing to pass on when it needs them all. */
    val credentials: com.voxapps.commander.data.preferences.Credentials,
    
    // --- RUNTIME STATE ---
    val voiceState: VoiceState,
    
    // --- FALLBACK MODEL SETTINGS ---
    val defaultVoiceFallbackProcessor: String?,
    val defaultVoiceFallbackModel: String?,
    val defaultIntentFallbackProcessor: String?,
    val defaultIntentFallbackModel: String?,

    /** Whether the app asks the repository for newer schemas at startup. */
    val useRemoteSchemas: Boolean = true,

    // --- SEARCH SETTINGS ---
    /** Category -> chosen search provider, empty for a category left on its declared default. */
    val searchProviderSelections: Map<String, String> = emptyMap(),

    // --- DYNAMIC MODEL REGISTRY (Reconstructed from JSON Cache) ---
    val availableModels: Map<String, List<AppModel>> = emptyMap(),
    val downloadedModelIds: Set<String> = emptySet(),
    
    // --- UI SYNC ---
    val refreshTrigger: Int = 0,
    val canDrawOverlays: Boolean = false,
    val hasMicrophonePermission: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val isIgnoringBatteryOptimizations: Boolean = false,

    // --- DERIVED PROPERTIES (Calculated from base state) ---
    val voiceModelReady: Boolean,
    val intentModelReady: Boolean
) {
    fun isModelDownloaded(modelId: String): Boolean = modelId in downloadedModelIds
    companion object {
        /**
         * Derives AppState from an AppSettings snapshot + runtime state.
         * This is called reactively whenever AppSettings or runtime state changes.
         */
        fun fromAppSettings(
            settings: AppSettings,
            credentials: com.voxapps.commander.data.preferences.Credentials,
            context: Context,
            availableModels: Map<String, List<AppModel>>,
            voiceState: VoiceState = VoiceState.IDLE,
            isWakeWordServiceListening: Boolean = false,
            refreshTrigger: Int = 0
        ): AppState {
            val voiceProcessor = settings.voiceProcessor
            val modelFilterLang = settings.modelFilterLang
            val activeVoiceModelId = settings.activeVoiceModelId
            // Every stored processor value is an engine key of its own — GPU mode is a property
            // of the engine (the shared GPU state), never a processor key.
            val voiceEngineKey = voiceProcessor

            // The engine's single import slot: an engine whose models are per language has one for
            // each language, any other engine has one in all. A named import is stored under its
            // slugged id and is not looked up here.
            val customVoiceModelPath = settings.getCustomModelPath(
                voiceEngineKey,
                modelFilterLang.takeIf {
                    com.voxapps.commander.data.remote.RemoteModelRegistry.isPerLanguage(voiceEngineKey)
                }
            )

            /*
             * Ready means "this engine has something to run with", and what that takes is declared:
             * the runtime of the engine says whether it needs a file. A chain of engine names here
             * would judge an engine it does not list by a model that engine does not own.
             *
             * One that needs a file is ready when the file of its import slot is there, or, with an
             * empty slot, when the active model is marked as downloaded.
             */
            val voiceModelReady = when (
                com.voxapps.commander.data.remote.RemoteModelRegistry.runtimeOf(voiceEngineKey)
            ) {
                // Nothing to have on disk: the OS supplies it, or an endpoint does.
                EngineRuntime.CLOUD,
                EngineRuntime.ANDROID_LOCAL,
                EngineRuntime.DEVICE_BUILTIN -> true

                else ->
                    if (!customVoiceModelPath.isNullOrBlank()) java.io.File(customVoiceModelPath).exists()
                    else !activeVoiceModelId.isNullOrBlank() && settings.isModelDownloaded(activeVoiceModelId)
            }

            // Calculate intentModelReady
            val intentModelReady = when (settings.aiProcessor) {
                Strings.AiProcessors.OPENAI -> true
                else -> {
                    // JSON-defined LLM engines
                    if (com.voxapps.commander.data.remote.RemoteModelRegistry.isLlmEngine(settings.aiProcessor)) {
                        val id = settings.activeIntentModelId
                        when {
                            id == null -> false
                            // An import is ready when its stored path still points at a file.
                            com.voxapps.commander.domain.model.ImportedModelId.isImported(id) ->
                                settings.customModelPaths[id]?.let { java.io.File(it).exists() }
                                    ?: (settings.getCustomModelPath(settings.aiProcessor) != null)
                            else -> settings.isModelDownloaded(id)
                        }
                    } else false
                }
            }

            return AppState(
                language = settings.language,
                voiceProcessor = voiceProcessor,
                voiceLanguage = settings.voiceLanguage,
                voiceLanguageAutoDetect = settings.voiceLanguageAutoDetect,
                modelFilterLang = modelFilterLang,
                activeVoiceModelId = activeVoiceModelId,
                activeWakeModelId = settings.activeWakeModelId,
                customVoiceModelPath = customVoiceModelPath,
                aiProcessor = settings.aiProcessor,
                activeIntentModelId = settings.activeIntentModelId,
                cloudIntelligenceEnabled = settings.cloudIntelligenceEnabled,
                googleServicesEnabled = settings.googleServicesEnabled,
                wakeWord = settings.wakeWord,
                wakeWordEnabled = settings.wakeWordEnabled,
                wakeWordModelPath = settings.wakeWordModelPath,
                commandQueueEnabled = settings.commandQueueEnabled,
                wakeWordProfileJson = settings.wakeWordProfileJson,
                wakeWordEngineType = settings.wakeWordEngineType,
                wakeWordSensitivity = settings.wakeWordSensitivity,
                wakeWordAecEnabled = settings.wakeWordAecEnabled,
                wakeWordMusicDuckEnabled = settings.wakeWordMusicDuckEnabled,
                sttSensitivity = settings.sttSensitivity,
                themeDarkMode = settings.themeDarkMode,
                themeColored = settings.themeColored,
                isWakeWordServiceListening = isWakeWordServiceListening,
                isVerboseLoggingEnabled = settings.debugLoggingEnabled,
                whisperGpuEnabled = settings.whisperGpuEnabled,
                llamaGpuEnabled = settings.llamaGpuEnabled,
                whisperGpuIncompatible = settings.whisperGpuIncompatible,
                whisperGpuProbeDone = settings.whisperGpuProbeDone,
                whisperGpuRuntimeVerified = settings.whisperGpuRuntimeVerified,
                llamaGpuIncompatible = settings.llamaGpuIncompatible,
                llamaGpuProbeDone = settings.llamaGpuProbeDone,
                llamaGpuRuntimeVerified = settings.llamaGpuRuntimeVerified,
                isWhisperSystemEnabled = settings.isWhisperSystemEnabled,
                downloadPreference = settings.downloadPreference,
                ttsEnabled = settings.ttsEnabled,
                ttsEngineType = settings.ttsEngineType,
                ttsSpeechRate = settings.ttsSpeechRate,
                ttsPitch = settings.ttsPitch,
                ttsAudioFocusMode = settings.ttsAudioFocusMode,
                overlayTextSize = settings.overlayTextSize,
                piperVoiceModelId = settings.piperVoiceModelId,
                appAliasRules = settings.appAliasRules,
                credentials = credentials,
                useRemoteSchemas = settings.useRemoteSchemas,
                searchProviderSelections = settings.searchProviderSelections,
                voiceState = voiceState,
                defaultVoiceFallbackProcessor = settings.defaultVoiceFallbackProcessor,
                defaultVoiceFallbackModel = settings.defaultVoiceFallbackModel,
                defaultIntentFallbackProcessor = settings.defaultIntentFallbackProcessor,
                defaultIntentFallbackModel = settings.defaultIntentFallbackModel,
                availableModels = availableModels,
                downloadedModelIds = settings.downloadedModelIds,
                refreshTrigger = refreshTrigger,
                canDrawOverlays = com.voxapps.commander.utils.PermissionUtils.canDrawOverlays(context),
                hasMicrophonePermission = com.voxapps.commander.utils.PermissionUtils.hasMicrophonePermission(context),
                hasNotificationPermission = com.voxapps.commander.utils.PermissionUtils.hasNotificationPermission(context),
                hasLocationPermission = com.voxapps.commander.utils.PermissionUtils.hasLocationPermission(context),
                isIgnoringBatteryOptimizations = com.voxapps.commander.utils.PermissionUtils.isIgnoringBatteryOptimizations(context),
                voiceModelReady = voiceModelReady,
                intentModelReady = intentModelReady
            )
        }

        fun initial(): AppState = AppState(
            language = Strings.Preferences.DEFAULT_LANGUAGE,
            voiceProcessor = "",
            voiceLanguage = Strings.Preferences.DEFAULT_LANGUAGE,
            voiceLanguageAutoDetect = false,
            modelFilterLang = Strings.Preferences.DEFAULT_LANGUAGE,
            activeVoiceModelId = null,
            activeWakeModelId = null,
            customVoiceModelPath = null,
            aiProcessor = "",
            activeIntentModelId = null,
            cloudIntelligenceEnabled = false,
            googleServicesEnabled = false,
            wakeWord = "",
            wakeWordEnabled = false,
            wakeWordModelPath = null,
            commandQueueEnabled = true,
            wakeWordProfileJson = null,
            wakeWordEngineType = "wake_vosk",
            wakeWordSensitivity = "medium",
            wakeWordAecEnabled = false,
            wakeWordMusicDuckEnabled = true,
            sttSensitivity = "medium",
            themeDarkMode = "SYSTEM",
            themeColored = false,
            isWakeWordServiceListening = false,
            isVerboseLoggingEnabled = false,
            whisperGpuEnabled = false,
            llamaGpuEnabled = false,
            whisperGpuIncompatible = false,
            whisperGpuProbeDone = false,
            whisperGpuRuntimeVerified = false,
            llamaGpuIncompatible = false,
            llamaGpuProbeDone = false,
            llamaGpuRuntimeVerified = false,
            isWhisperSystemEnabled = false,
            downloadPreference = "wifi_and_metered",
            ttsEnabled = true,
            ttsEngineType = "android",
            ttsSpeechRate = 1.0f,
            ttsPitch = 1.0f,
            ttsAudioFocusMode = "duck",
            overlayTextSize = 1.0f,
            piperVoiceModelId = null,
            appAliasRules = emptyList(),
            credentials = com.voxapps.commander.data.preferences.Credentials(),
            useRemoteSchemas = true,
            searchProviderSelections = emptyMap(),
            voiceState = VoiceState.IDLE,
            defaultVoiceFallbackProcessor = null,
            defaultVoiceFallbackModel = null,
            defaultIntentFallbackProcessor = null,
            defaultIntentFallbackModel = null,
            voiceModelReady = false,
            intentModelReady = false,
            downloadedModelIds = emptySet()
        )
    }
    
}
