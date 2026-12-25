package com.voxapps.commander

import android.app.Application
import com.voxapps.commander.data.remote.NativeLibManager
import com.voxapps.commander.data.remote.RemoteModelRegistry
import com.voxapps.commander.domain.model.ImportedModelId
import com.voxapps.commander.di.AppContainer
import com.voxapps.commander.service.OAuth2Manager
import com.voxapps.ipc.VoxTextFile
import com.voxapps.logging.LogLevel
import com.voxapps.logging.Logger
import com.voxapps.services.SchemaCatalog
import com.voxapps.commander.utils.NetworkMonitor
import com.voxapps.commander.utils.Strings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import java.io.File

/**
 * Application class for Vox Commander.
 * Holds the AppContainer as an application-scoped singleton.
 */
class VoxApplication : Application() {

    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()

        // Android runs Application.onCreate in EVERY process of the app, and the GPU probe has one
        // of its own, :gpuprobe, which runs a native self-test and is done. The startup below would
        // fetch the schemas, build every registry and load the local LLM there for nothing. Worse
        // than waste: a second process holding a model-sized allocation is itself memory pressure,
        // the exact condition the main process's engines then get released for. A secondary
        // process gets a logger and nothing else; what the probe has to be told, the model path and
        // the engine name, arrives through its binding intent.
        if (!isMainProcess()) {
            // LogLevel.NONE: the default of initialize() is LOGCAT_ONLY, and nothing in this
            // process reads the user's setting, so logcat would be on whatever that setting says.
            // forcelog still reaches this process the same as any other if it's ever needed.
            Logger.initialize(this, "VoxCommander", LogLevel.NONE)
            return
        }

        // What an earlier process handed over as a file and could not delete itself.
        VoxTextFile.discardLeftovers(this)

        // Initialize Logger early, with the persisted flags, so the startup below can already log.
        val snapshot = container.settingsRepository.getSettingsSnapshot()
        Logger.initialize(this, "VoxCommander")
        Logger.setEnabled(snapshot.debugLoggingEnabled)
        Logger.setToastsEnabled(snapshot.debugToastsEnabled, this)
        container.settingsRepository.settingsFlow
            .map { it.debugLoggingEnabled to it.debugToastsEnabled }
            .distinctUntilChanged()
            .onEach { (loggingEnabled, toastsEnabled) ->
                Logger.setEnabled(loggingEnabled)
                Logger.setToastsEnabled(toastsEnabled)
            }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.Default))

        // Initialize default model filter language if not set
        if (snapshot.modelFilterLang.isEmpty()) {
            kotlinx.coroutines.runBlocking { container.settingsRepository.setModelFilterLang(Strings.Preferences.DEFAULT_LANGUAGE) }
        }
        
        // Which folder in the schema repository is ours. Set before any registry loads, since a
        // schema resolves its URL against it.
        com.voxapps.services.SchemaRepo.appFolder = "commander"

        // Initialize RemoteModelRegistry with app context (for assets/filesDir access)
        RemoteModelRegistry.init(this)

        // Load the native libraries when they are already on disk — bundled in the APK, or fetched
        // by a previous launch. When they are not, there is nothing to do here: SplashLoadingScreen
        // calls NativeLibManager.init(), which downloads them, loads them and has a UI to report
        // failure through. This has to stay non-fatal either way. loadAll() throws on a missing
        // library on purpose (it otherwise resurfaces as an UnsatisfiedLinkError somewhere
        // unrelated), and a throw here happens in Application.onCreate, before any UI exists — the
        // whole app dies at launch with no way to retry.
        runCatching { NativeLibManager.loadAll(this) }.onFailure {
            // Left to the splash to fetch or repair, and to report through its own UI.
            Logger.d("VoxApplication", "Native libs not loadable yet: ${it.message}")
        }

        // Initialize SearchProviderRegistry with app context
        com.voxapps.commander.domain.search.SearchProviderRegistry.init(this, container.settingsRepository)

        // Initialize MediaServiceRegistry (declared video backends and their instances).
        com.voxapps.commander.domain.media.MediaServiceRegistry.init(this)

        // Initialize IntentCatalog (data-driven intent probe catalog) — must be ready
        // before the app scan in SplashLoadingScreen (AppRegistry.init probes against it).
        com.voxapps.commander.domain.intent.registry.IntentCatalog.init(this)

        // Initialize ApiIntegrationRegistry (declarative per-service API definitions, e.g. Spotify).
        com.voxapps.commander.domain.intent.registry.ApiIntegrationRegistry.init(this)

        // Initialize network monitor for realtime connectivity tracking
        NetworkMonitor.init(this)

        // A probe that fires on a fresh launch races the network stack; give ServiceProbe a way to
        // wait for a validated network first. The wait is capped inside ServiceProbe, so a phone
        // that is genuinely offline still gets its verdict.
        com.voxapps.services.ServiceProbe.awaitNetwork = {
            NetworkMonitor.onlineFlow.first { it }
        }

        // Clean up stale .downloading markers from interrupted model extractions
        val rootDir = getExternalFilesDir(null)
        rootDir?.listFiles()?.forEach { file ->
            if (file.name.endsWith(".downloading")) {
                val modelId = file.name.removeSuffix(".downloading")
                val modelDir = File(rootDir, modelId)
                Logger.log("Found stale .downloading marker for $modelId — cleaning up incomplete model", "VoxApplication")
                modelDir.deleteRecursively()
                file.delete()
                kotlinx.coroutines.runBlocking { container.settingsRepository.setModelDownloaded(modelId, false) }
            }
        }

        // Initialize the generic OAuth2 manager and load Spotify's persisted tokens
        OAuth2Manager.init(container.settingsRepository)
        OAuth2Manager.loadPersisted("spotify")

        // Hydrate the satellite schema cache from disk so it survives process death — must happen
        // before any voice command can be routed, so the collapsed-path cache is trusted immediately
        // rather than looking cold for the app's first command after every restart.
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            com.voxapps.commander.domain.integration.VoxSatelliteRegistry.loadSchemaCacheFromDisk(this@VoxApplication)
        }

        // Reconcile the persisted "downloaded" flags with disk truth. The green/on-device
        // indicator is a DataStore set that never gets recomputed, so it drifts when files are
        // deleted externally or an extraction was hollow. Runs in its OWN coroutine, decoupled
        // from the network fetch below (whose readText() has no timeout and could otherwise
        // block this from ever running).
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            reconcileDownloadedModels()
        }

        // Warm the local on-device LLM in the background, so the first spoken/typed command doesn't
        // pay the cold-start cost: the model load, and on the llama.cpp engine the prefill of the
        // system prompt as well. Never downloads a model — only fires if a local LLM engine is
        // selected AND its model file is already on disk — though in a `minimal` build the llama.cpp
        // engine may fetch its runtime library first. Fire-and-forget: no screen waits for it, so
        // this never delays first paint.
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            // The registry can answer here: init() above reads the schemas before it returns. It
            // names no local LLM engine when the models.json in force declares none, as the one of
            // a user's own repository can; isLlmEngine() then answers false below and the preload
            // is skipped. The bounded wait gives the refresh below time to adopt a copy that
            // declares one.
            kotlinx.coroutines.withTimeoutOrNull(10_000) {
                while (RemoteModelRegistry.getLlmEngineKeys().isEmpty()) kotlinx.coroutines.delay(250)
            }
            val s = container.settingsRepository.getSettingsSnapshot()
            val modelId = s.activeIntentModelId
            val llmModelOnDisk = modelId != null && if (ImportedModelId.isImported(modelId)) {
                com.voxapps.commander.domain.engine.EngineSpecs.importedModel(
                    container.settingsRepository, s.aiProcessor, null, importId = modelId
                ) != null
            } else {
                container.modelDownloader.resolveLocalFile(modelId, s.aiProcessor)?.exists() == true
            }
            if (modelId != null && RemoteModelRegistry.isLlmEngine(s.aiProcessor) && llmModelOnDisk) {
                Logger.log("Preloading local LLM engine ($modelId / ${s.aiProcessor})", "VoxApplication")
                container.selectedLocalLlmEngine()?.preload(s.modelFilterLang.ifEmpty { null })
            } else {
                // Said out loud because the failure mode of a warm-up is silence: nothing breaks,
                // the first command just pays the whole cold start.
                Logger.log(
                    "LLM preload skipped (model=$modelId, processor=${s.aiProcessor}, " +
                        "isLlm=${RemoteModelRegistry.isLlmEngine(s.aiProcessor)})",
                    "VoxApplication"
                )
            }
        }

        /*
         * An import is not loaded merely because it exists. A path in an engine's single slot can
         * stand beside a selection that names some registry model, which would load in place of the
         * model the user imported.
         *
         * So the import of the selected voice engine and that of the selected wake-word engine
         * select themselves here, once, the same thing an import does for itself when it is stored.
         * A value, not a key: nothing is renamed.
         */
        if (!snapshot.importSelectionMigrated) {
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                val repo = container.settingsRepository
                val settings = repo.getSettingsSnapshot()

                suspend fun adopt(engineKey: String, langCode: String?, isWakeWord: Boolean) {
                    if (engineKey.isBlank()) return
                    val path = settings.getCustomModelPath(engineKey, langCode)
                    if (path.isNullOrBlank()) return
                    val importedId = ImportedModelId.of(engineKey, langCode)
                    val current = if (isWakeWord) settings.activeWakeModelId else settings.activeVoiceModelId
                    if (current == importedId) return
                    Logger.log("Adopting the imported model for $engineKey as its selection", "VoxApplication")
                    repo.setEngineModelSelection(engineKey, importedId)
                    if (isWakeWord) repo.setActiveWakeModelId(importedId)
                    else repo.setActiveVoiceModelId(importedId)
                }

                val voiceEngine = settings.voiceProcessor
                adopt(
                    voiceEngine,
                    settings.modelFilterLang.takeIf { RemoteModelRegistry.isPerLanguage(voiceEngine) },
                    isWakeWord = false
                )

                val wakeEngine = settings.wakeWordEngineType
                adopt(
                    wakeEngine,
                    settings.modelFilterLang.takeIf { RemoteModelRegistry.isPerLanguage(wakeEngine) },
                    isWakeWord = true
                )

                repo.setImportSelectionMigrated(true)
            }
        }

        // The entry in a known engine's single slot becomes a named import, one stored for a
        // language excepted (see below): its path is stored again under a slugged ImportedModelId,
        // no file moves. The voice, wake-word and per-engine selections that name the slugless id
        // are rewritten to it, so the row a user had chosen stays chosen. One-shot, same shape as
        // importSelectionMigrated above.
        if (!snapshot.multiImportMigrated) {
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                val repo = container.settingsRepository
                val settings = repo.getSettingsSnapshot()
                val rewrites = mutableMapOf<String, String>() // legacy selection id -> slugged id

                settings.customModelPaths
                    .filterKeys { !it.startsWith("custom:") }
                    .forEach { (legacyKey, path) ->
                        val engineKey: String
                        val lang: String?
                        // A legacy key is `engineKey` or `engineKey_lang`, and engine keys
                        // themselves contain '_'. Only a key that is a known engine's own matches
                        // here: an entry with a language is left in its slot.
                        val known = RemoteModelRegistry.getEngineTypes()
                            .filter { legacyKey == it || legacyKey.startsWith("${'$'}{it}_") }
                            .maxByOrNull { it.length }
                        if (known == null) return@forEach
                        engineKey = known
                        lang = legacyKey.removePrefix(engineKey).removePrefix("_").takeIf { it.isNotBlank() }
                        val slug = ImportedModelId.slugFrom(java.io.File(path).name)
                        val newId = ImportedModelId.of(engineKey, lang, slug)
                        repo.putImport(newId, path)
                        repo.setCustomModelPath(engineKey, "", lang)
                        rewrites[ImportedModelId.of(engineKey, lang)] = newId
                        Logger.log("Import for ${'$'}engineKey now named '${'$'}slug'", "VoxApplication")
                    }

                if (rewrites.isNotEmpty()) {
                    settings.activeVoiceModelId?.let { rewrites[it] }?.let { repo.setActiveVoiceModelId(it) }
                    settings.activeWakeModelId?.let { rewrites[it] }?.let { repo.setActiveWakeModelId(it) }
                    settings.engineModelSelections.forEach { (engine, sel) ->
                        rewrites[sel]?.let { repo.setEngineModelSelection(engine, it) }
                    }
                }
                repo.setMultiImportMigrated(true)
            }
        }

        // RemoteSchema takes a saved copy for one that the repository served. A copy written under
        // another scheme can come from assets just as well, and nothing in it says which, so the
        // saved copies are discarded once and the app starts from what it shipped with.
        SchemaCatalog.discardCopiesFromOlderScheme(
            alreadyDone = snapshot.schemaStoreMigrated,
            markDone = {
                CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                    container.settingsRepository.setSchemaStoreMigrated(true)
                }
            }
        )

        // The repository is the source of truth unless the user said otherwise, so every launch
        // asks it. Every schema the app loaded takes part — the catalog is the list, so a new one is
        // covered by existing.
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            if (!container.settingsRepository.getSettingsSnapshot().useRemoteSchemas) {
                Logger.log("Running the schemas this build shipped with, by choice", "VoxApplication")
                return@launch
            }
            val results = SchemaCatalog.refreshAll(
                container.settingsRepository.getSettingsSnapshot().modelRepoBaseUrl
            )
            val updated = results.filterValues { it is com.voxapps.services.RemoteSchema.Refreshed.Updated }
            if (updated.isNotEmpty()) {
                Logger.log("Updated schemas: ${updated.keys}", "VoxApplication")
                container.appStateManager.refreshAll()
            }
        }
    }

    /**
     * Validates every model currently flagged as downloaded against what is actually on disk,
     * clearing the flag for anything missing or corrupt. Runs at startup so the on-device
     * indicator reflects reality (external deletions, hollow extractions) instead of a stale
     * persisted flag. Conservative: only touches models known to the registry, so custom-imported
     * or stale-schema ids are left alone rather than wrongly cleared.
     */
    private suspend fun reconcileDownloadedModels() {
        try {
            // init() has already loaded the copies in force, so the registry is populated here.
            val downloader = com.voxapps.commander.data.remote.ModelDownloader(this)
            val downloaded = container.settingsRepository.getSettingsSnapshot().downloadedModelIds
            if (downloaded.isEmpty()) return

            var changed = false
            for (engineKey in RemoteModelRegistry.getEngineTypes()) {
                for (model in RemoteModelRegistry.getModels(engineKey)) {
                    if (model.id !in downloaded) continue
                    if (!downloader.isModelUsable(model.id, engineKey)) {
                        Logger.log("Reconcile: ${model.id} ($engineKey) not valid on disk — clearing downloaded flag", "VoxApplication")
                        container.settingsRepository.setModelDownloaded(model.id, false)
                        changed = true
                    }
                }
            }
            if (changed) container.appStateManager.refreshAll()
        } catch (e: Exception) {
            Logger.log("reconcileDownloadedModels failed: ${e.message}", "VoxApplication")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            TRIM_MEMORY_BACKGROUND, TRIM_MEMORY_MODERATE,
            TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_RUNNING_CRITICAL,
            TRIM_MEMORY_UI_HIDDEN -> {
                Logger.log("App-level memory pressure ($level) — releasing heavy native models", "VoxApplication")
                com.voxapps.commander.domain.voice.VoiceManager.releaseForMemoryPressure()
                com.voxapps.commander.domain.voice.TtsManager.releaseForMemoryPressure()
                container.localLlmEngines.forEach { it.releaseForMemoryPressure() }
            }
        }
    }

    /** True in the process the app's components run in — Application.getProcessName() names the
     *  current one, and secondary processes carry a ":suffix" (e.g. ":gpuprobe"). */
    private fun isMainProcess(): Boolean = getProcessName() == packageName

}
