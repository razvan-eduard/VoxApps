package com.voxapps.commander.ui.viewmodels

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.DocumentsContract
import android.os.Environment
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.data.remote.DownloadCompleteReceiver
import com.voxapps.commander.data.remote.EngineRuntime
import com.voxapps.commander.data.remote.ModelDownloader
import com.voxapps.commander.data.remote.RemoteModelRegistry
import com.voxapps.services.SchemaCatalog
import com.voxapps.commander.domain.localization.LanguageManager
import com.voxapps.commander.domain.model.AppModel
import com.voxapps.commander.domain.model.ImportedModelId
import com.voxapps.commander.state.AppStateManager
import com.voxapps.logging.Logger
import com.voxapps.commander.utils.Strings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * ViewModel for managing model downloads and cleanup.
 * Orchestrates UI state for all model types (Vosk, Whisper, Llama) directly from RemoteModelRegistry.
 */
class ModelManagementViewModel(
    private val settingsRepo: SettingsRepository,
    private val appStateManager: AppStateManager,
    private val modelDownloader: ModelDownloader,
    private val languageManager: LanguageManager,
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private companion object {
        private const val TAG = Strings.Tags.MODEL_MANAGEMENT_VIEW_MODEL
    }

    // --- REACTIVE MODEL LISTS (Zero manual mapping) ---
    private val _voskModels = MutableStateFlow<List<AppModel>>(emptyList())
    val voskModels: StateFlow<List<AppModel>> = _voskModels.asStateFlow()

    private val _whisperModels = MutableStateFlow<List<AppModel>>(emptyList())
    val whisperModels: StateFlow<List<AppModel>> = _whisperModels.asStateFlow()

    private val _nluModels = MutableStateFlow<List<AppModel>>(emptyList())
    val nluModels: StateFlow<List<AppModel>> = _nluModels.asStateFlow()

    // --- OTHER UI STATES ---
    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    private val _selectionSuccessMessage = MutableStateFlow<String?>(null)
    val selectionSuccessMessage: StateFlow<String?> = _selectionSuccessMessage.asStateFlow()

    private val _isVoskLoading = MutableStateFlow(false)
    val isVoskLoading: StateFlow<Boolean> = _isVoskLoading.asStateFlow()

    private val _isVoskOffline = MutableStateFlow(false)
    val isVoskOffline: StateFlow<Boolean> = _isVoskOffline.asStateFlow()

    private val _voskError = MutableStateFlow<String?>(null)
    val voskError: StateFlow<String?> = _voskError.asStateFlow()

    private val _showVulkanError = MutableStateFlow(false)
    val showVulkanError: StateFlow<Boolean> = _showVulkanError.asStateFlow()

    fun dismissVulkanError() { _showVulkanError.value = false }

    val gpuTestState = appStateManager.gpuTestState
    val gpuTestPassed = appStateManager.gpuTestPassed

    fun dismissGpuTestResult() { appStateManager.dismissGpuTestResult() }

    // --- DOWNLOAD TRACKING ---
    private var progressJob: Job? = null
    private var currentDownloadId: Long? = null
    private var lastDownloadType: String? = null
    private var lastDownloadedId: String? = null

    private val _downloadingItem = MutableStateFlow<AppModel?>(null)
    val downloadingItem: StateFlow<AppModel?> = _downloadingItem.asStateFlow()

    /**
     * The outcome of the last custom import, for the dialog that reports it.
     *
     * Both outcomes are worth saying out loud: an accepted import also changes a model selection,
     * and a rejected one leaves the user looking at a list that did not change with no idea why.
     */
    data class ImportResult(
        val accepted: Boolean,
        val modelName: String,
        val detail: String?,
        /** The engine it was imported for, and the languages that engine declares models in — empty
         *  for an engine whose models serve every language. Non-empty means the user is asked which
         *  language this model is; it stays filed under [language] until they name another. */
        val engineKey: String = "",
        val languages: List<String> = emptyList(),
        val language: String? = null,
        /**
         * The archive the model was unpacked from, when it came from one. Offered rather than
         * deleted: it is the user's file, sitting where they put it, and a copy now lives inside
         * the app — but it is theirs to keep. Whether the provider lets us delete it shows only
         * when that is tried.
         */
        val sourceArchive: Uri? = null
    )

    private val _importResult = MutableStateFlow<ImportResult?>(null)
    val importResult: StateFlow<ImportResult?> = _importResult.asStateFlow()

    fun clearImportResult() { _importResult.value = null }

    /**
     * Files an accepted import under the language the user says it is.
     *
     * An import starts out under the language filter that was set when the picker opened. The file
     * itself cannot say whether that is its language; the person who chose it can. Left under the
     * wrong one, it is offered and loaded for that language, with nothing on screen disagreeing.
     *
     * The copy is renamed rather than re-imported, and stored under an id that holds the new
     * language.
     */
    fun setImportLanguage(engineKey: String, from: String?, to: String) {
        if (from == to) return
        viewModelScope.launch {
            val settings = settingsRepo.getSettingsSnapshot()
            // The import being re-filed is the one just accepted: the last entry stored for this
            // engine and language. With none there, the path in the engine's single slot stands in.
            val current = settings.importsFor(engineKey, from).entries.lastOrNull()
            val currentPath = current?.value ?: settings.getCustomModelPath(engineKey, from) ?: return@launch
            val slug = ImportedModelId.slugOf(current?.key)
                ?: ImportedModelId.slugFrom(java.io.File(currentPath).name)
            val renamed = modelDownloader.renameCustomModel(currentPath, engineKey, to)
            if (renamed == null) {
                Logger.log("Could not re-file the import under $to", TAG)
                return@launch
            }

            current?.key?.let { settingsRepo.removeImport(it) }
                ?: settingsRepo.setCustomModelPath(engineKey, "", from)

            val importedId = ImportedModelId.of(engineKey, to, slug)
            settingsRepo.putImport(importedId, renamed)
            settingsRepo.setEngineModelSelection(engineKey, importedId)
            settingsRepo.setActiveVoiceModelId(importedId)
            // The list is filtered by language, so a model filed under one the screen is not showing
            // would vanish the moment it was accepted.
            settingsRepo.setModelFilterLang(to)
            appStateManager.refreshAll()
        }
    }

    /**
     * Deletes the archive an accepted model was unpacked from, at the user's word.
     *
     * A picked document is read-only unless the provider says otherwise, so this can legitimately
     * fail — reported rather than swallowed, since a user who agreed to free the space should not
     * be left believing it was freed.
     */
    fun deleteImportSource(uri: Uri) {
        val deleted = runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        }.getOrDefault(false)
        if (!deleted) {
            Logger.log("Could not delete the imported archive: $uri", TAG)
            _downloadError.value = languageManager.getString("import_source_delete_failed")
        }
        _importResult.value = null
    }

    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    fun clearDownloadError() { _downloadError.value = null }

    private var handledDownloadIds = mutableSetOf<Long>()

    private val onDownloadCompleteLocal = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getLongExtra(DownloadCompleteReceiver.EXTRA_DOWNLOAD_ID, -1) ?: -1
            val directoryName = intent?.getStringExtra("directory_name")
            val modelType = intent?.getStringExtra("model_type")
            val rejected = intent?.getStringExtra(DownloadCompleteReceiver.EXTRA_REJECTED)

            Logger.log("Download complete broadcast received: id=$id, type=$modelType, dir=$directoryName, handled=${handledDownloadIds.contains(id)}", Strings.Tags.MODEL_MANAGEMENT_VIEW_MODEL)
            if (id != -1L && !handledDownloadIds.contains(id)) {
                handledDownloadIds.add(id)
                _downloadProgress.value = null
                _downloadingItem.value = null
                progressJob?.cancel()

                if (modelType != null) {
                    lastDownloadType = modelType
                }

                // A refused artefact is not a success: it has already been deleted, so recording it
                // as downloaded would leave a green row pointing at nothing. The progress row is
                // cleared above either way, which is the part that must happen regardless.
                if (rejected != null) {
                    Logger.log("Download refused ($rejected): type=$modelType, id=$lastDownloadedId", Strings.Tags.MODEL_MANAGEMENT_VIEW_MODEL)
                    _downloadError.value = languageManager.getString("model_download_rejected")
                    return
                }

                // Don't overwrite lastDownloadedId with directoryName: the broadcast takes that
                // from the downloaded file, whose name may have a -N suffix from DownloadManager
                Logger.log("Calling handleDownloadSuccess: type=$lastDownloadType, id=$lastDownloadedId", Strings.Tags.MODEL_MANAGEMENT_VIEW_MODEL)
                handleDownloadSuccess()
            } else {
                Logger.log("Skipping download complete: id=$id, already handled or invalid", Strings.Tags.MODEL_MANAGEMENT_VIEW_MODEL)
            }
        }
    }

    init {
        ContextCompat.registerReceiver(context, onDownloadCompleteLocal, IntentFilter(DownloadCompleteReceiver.ACTION_DOWNLOAD_COMPLETE_LOCAL), ContextCompat.RECEIVER_EXPORTED)
        
        // AUTO-SYNC: Rebuild all UI lists whenever the Registry Wrapper is updated
        viewModelScope.launch {
            RemoteModelRegistry.registryUpdateSignal.collectLatest { 
                rebuildUiLists()
            }
        }

        // Builds the lists a second time: the collector above does so as soon as it subscribes,
        // since a StateFlow hands over its current value. Nothing is fetched: only force asks the
        // repository.
        viewModelScope.launch { loadModels(force = false) }
    }

    private fun rebuildUiLists() {
        // Dynamically resolve all engine keys from the registry
        val voiceKeys = RemoteModelRegistry.getEngineKeysByType("voice")
        val llmKeys = RemoteModelRegistry.getLlmEngineKeys()

        // One list for the engine that loads a single file, one for the engine that loads a
        // directory, so the split is by packaging, not by engine name. Both are restricted to
        // downloadable engines: a virtual voice engine has no packaging at all, and the virtual
        // engines stand first in the registry, so one of them would otherwise win the "not an
        // archive" test purely on map order.
        val downloadableVoiceKeys = voiceKeys.filter {
            RemoteModelRegistry.runtimeOf(it) == EngineRuntime.LOCAL_FILE
        }

        val whisperKey = downloadableVoiceKeys.firstOrNull { !RemoteModelRegistry.isArchiveEngine(it) }
        _whisperModels.value = whisperKey?.let { RemoteModelRegistry.getModels(it) } ?: emptyList()

        val voskKey = downloadableVoiceKeys.firstOrNull { RemoteModelRegistry.isArchiveEngine(it) }
        _voskModels.value = voskKey?.let { RemoteModelRegistry.getModels(it) } ?: emptyList()

        // NLU models = every local-LLM-capable engine's models pooled together (the capability,
        // not a hardcoded key, decides membership — an engine key added to models.json appears here
        // without a code change).
        _nluModels.value = llmKeys.flatMap { RemoteModelRegistry.getModels(it) }

        _isVoskOffline.value = _voskModels.value.isEmpty()

        Logger.log("Rebuilt UI lists: ${_whisperModels.value.size} Whisper, ${_voskModels.value.size} Vosk, ${_nluModels.value.size} NLU", TAG)
    }

    suspend fun loadModels(force: Boolean = false) {
        _isVoskLoading.value = true
        // Whatever schema is in force is already loaded; asking the repository for a newer one is a
        // deliberate act with its own button, not something a list rebuild does on the way past.
        if (force) SchemaCatalog.refreshAll(settingsRepo.getSettingsSnapshot().modelRepoBaseUrl)
        rebuildUiLists()
        _isVoskLoading.value = false
    }

    suspend fun loadVoskModels(force: Boolean = false) = loadModels(force)

    // --- DOWNLOAD METHODS ---

    fun downloadModel(modelId: String, engineType: String, lang: String? = null) {
        // Prevent duplicate downloads — if already downloading, ignore
        if (_downloadingItem.value != null) {
            Logger.log("Download already in progress (${_downloadingItem.value?.id}), ignoring request for $modelId", TAG)
            return
        }
        Logger.log("downloadModel called: modelId=$modelId, engineType=$engineType, lang=$lang", TAG)
        lastDownloadedId = modelId; lastDownloadType = engineType

        val item = RemoteModelRegistry.getModels(engineType).find { it.id == modelId } ?: return
        _downloadingItem.value = item

        // Pre-flight check: if already on disk, just select it
        val localFile = modelDownloader.resolveLocalFile(modelId, engineType)
        if (localFile?.exists() == true) {
            Logger.log("Model already exists, marking as downloaded: $modelId", TAG)
            viewModelScope.launch { settingsRepo.setModelDownloaded(modelId, true) }
            // Any engine declaring the "local_llm" capability routes through the intent-model
            // path, asked by capability because more than one engine declares it. The model of any
            // other engine, a speech-synthesis or a wake-word one included, is selected as the
            // voice model.
            if (RemoteModelRegistry.isLlmEngine(engineType)) {
                appStateManager.setActiveIntentModelId(modelId)
                appStateManager.saveIntentModelSelection(engineType, modelId)
            } else {
                appStateManager.setActiveVoiceModelId(modelId)
                appStateManager.saveVoiceModelSelection(engineType, modelId)
            }
            appStateManager.refreshAll()
            _downloadingItem.value = null
            return
        }

        // Start real download
        val id = modelDownloader.downloadModel(modelId, RemoteModelRegistry.resolveUrl(item, settingsRepo), engineType)
        if (id != -1L) {
            currentDownloadId = id
            startProgressTracking(id)
        }
    }

    fun selectVoiceModel(modelId: String, engineKey: String, langCode: String? = null) {
        if (langCode != null) appStateManager.setModelFilterLang(langCode)

        // Set active immediately — model can be active even if not on device
        appStateManager.setActiveVoiceModelId(modelId)
        // Save selection per engine so switching back restores it
        viewModelScope.launch { settingsRepo.setEngineModelSelection(engineKey, modelId) }

        // If already on disk, mark as downloaded
        val file = modelDownloader.resolveLocalFile(modelId, engineKey)
        if (file?.exists() == true) {
            viewModelScope.launch { settingsRepo.setModelDownloaded(modelId, true) }
        }
        // No refreshAll(): UI updates flow from uiState, and the STT engine reloads
        // reactively via VoiceManager's observer on activeVoiceModelId. Bumping
        // refreshTrigger here would rebuild the model lists that are keyed on it for nothing.
    }

    /**
     * Stores a model the user picked themselves.
     *
     * One import for every engine, performed where models are kept. The shapes differ only in what
     * gets copied — a file, a directory and everything in it, or what an archive holds — and
     * ModelDownloader decides that from the engine's declared packaging and from what was picked.
     *
     * What is stored is the path of the copy. `uri.path` of a picked *tree* is a document-id string
     * rather than a filesystem path, so storing that would leave behind a value nothing could open.
     *
     * @param forWakeWord whether this import becomes the wake-word selection or the voice one. The
     *        same engine can serve both — Vosk transcribes and listens for the wake word — so the
     *        screen decides.
     */
    fun selectCustomModel(
        uri: Uri,
        engineKey: String,
        langCode: String? = null,
        forWakeWord: Boolean = false
    ) {
        when (val outcome = modelDownloader.importCustomModel(uri, engineKey, langCode)) {
            is ModelDownloader.ImportOutcome.Accepted -> {
                // An import is not loaded merely because it exists, so one that did not select
                // itself would sit in the list doing nothing — the user picked this file; that is
                // the choice.
                val importedId = outcome.importId.ifBlank { ImportedModelId.of(engineKey, langCode) }
                viewModelScope.launch {
                    settingsRepo.putImport(importedId, outcome.file.absolutePath)
                    settingsRepo.setEngineModelSelection(engineKey, importedId)
                    // Which selection to write cannot be read off the engine: wake_vosk is a voice
                    // engine and a wake-word engine at once. The screen that opened the picker knows.
                    if (forWakeWord) settingsRepo.setActiveWakeModelId(importedId)
                    else settingsRepo.setActiveVoiceModelId(importedId)
                }
                _importResult.value = ImportResult(
                    accepted = true,
                    modelName = outcome.file.name,
                    detail = null,
                    engineKey = engineKey,
                    languages = RemoteModelRegistry.getLanguages(engineKey),
                    language = langCode,
                    sourceArchive = uri.takeIf { outcome.fromArchive }
                )
            }

            is ModelDownloader.ImportOutcome.WrongKind -> {
                _importResult.value = ImportResult(
                    accepted = false,
                    modelName = outcome.picked ?: languageManager.getString("import_unnamed_file"),
                    detail = String.format(
                        languageManager.getString("import_rejected_wrong_kind"),
                        outcome.expected
                    )
                )
            }

            is ModelDownloader.ImportOutcome.Empty -> {
                _importResult.value = ImportResult(
                    accepted = false,
                    modelName = languageManager.getString("import_unnamed_file"),
                    detail = languageManager.getString("import_rejected_empty")
                )
            }

            is ModelDownloader.ImportOutcome.Failed -> {
                Logger.log("Custom model import failed for $engineKey: ${outcome.message}", TAG)
                _importResult.value = ImportResult(
                    accepted = false,
                    modelName = languageManager.getString("import_unnamed_file"),
                    detail = outcome.message ?: languageManager.getString("import_rejected_unreadable")
                )
            }
        }
        appStateManager.refreshAll()
    }

    /**
     * Whether a custom import for [engineKey] is one file to copy, as opposed to a directory.
     *
     * Both halves matter. An archive engine has an extension but loads from a directory, so testing
     * the extension alone would send it down the file path. An engine with no extension has no
     * single file to copy either, so it belongs on the directory path as well.
     */
    private fun isSingleFileEngine(engineKey: String): Boolean =
        !RemoteModelRegistry.isArchiveEngine(engineKey) &&
            RemoteModelRegistry.getExtension(engineKey).isNotBlank()

    fun cancelDownload() {
        currentDownloadId?.let { id ->
            val engineKey = lastDownloadType ?: return@let
            val modelId = lastDownloadedId ?: return@let
            
            (context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.remove(id)
            progressJob?.cancel()
            _downloadProgress.value = null
            
            modelDownloader.resolveLocalFile(modelId, engineKey)?.let { file ->
                if (file.exists()) file.deleteRecursively()
            }
            
            _downloadingItem.value = null
            appStateManager.refreshAll()
            showSuccessMessage(languageManager.getString("error_download_failed"))
        }
    }

    fun clearDefaultOfflineFallback() { viewModelScope.launch { settingsRepo.clearDefaultOfflineFallback() }; appStateManager.refreshAll() }

    fun deleteUnusedModels() {
        val snapshot = settingsRepo.getSettingsSnapshot()
        val activeVoiceModelId = snapshot.activeVoiceModelId
        val activeIntentModelId = snapshot.activeIntentModelId

        val activeWakeModelId = snapshot.wakeWordModelPath?.let { java.io.File(it).name }

        viewModelScope.launch(ioDispatcher) {
            modelDownloader.deleteUnusedModels(settingsRepo, activeVoiceModelId, activeIntentModelId, appStateManager, activeWakeModelId)
            appStateManager.refreshAll()
        }
    }

    fun deleteModel(modelId: String, engineKey: String) {
        if (ImportedModelId.isImported(modelId)) {
            // Removed the same way as any other model, from the same trash icon. What differs is
            // only where the file is: this one was copied in rather than downloaded, so the
            // registry cannot resolve it, and the stored path leads to it.
            val langCode = ImportedModelId.langOf(modelId)
            val snapshot = settingsRepo.getSettingsSnapshot()
            val slugged = ImportedModelId.slugOf(modelId) != null
            val path = if (slugged) snapshot.customModelPaths[modelId]
                       else snapshot.getCustomModelPath(engineKey, langCode)
            viewModelScope.launch {
                if (slugged) settingsRepo.removeImport(modelId)
                else settingsRepo.setCustomModelPath(engineKey, "", langCode)
                path?.let { modelDownloader.deleteCustomModel(it) }
            }
        } else {
            modelDownloader.deleteModelFile(modelId, engineKey)
        }
        viewModelScope.launch { settingsRepo.setModelDownloaded(modelId, false) }

        // Deleting the model a fallback names clears that fallback. Moving it onto the active model
        // would replace the choice by an inert one: the voice path and the intent cascade both skip
        // a fallback that is the same engine on the same model as the primary. Clearing it is the
        // honest outcome: the fallback is gone, and the settings screen shows that.
        val snapshot = settingsRepo.getSettingsSnapshot()
        if (snapshot.defaultVoiceFallbackModel == modelId) {
            viewModelScope.launch { settingsRepo.clearDefaultVoiceFallback() }
        }
        if (snapshot.defaultIntentFallbackModel == modelId) {
            viewModelScope.launch { settingsRepo.clearDefaultIntentFallback() }
        }

        appStateManager.refreshAll()
    }

    /**
     * DownloadManager.COLUMN_REASON, when COLUMN_STATUS == STATUS_FAILED, holds either a raw HTTP
     * status code (400-599, when the server actually responded) or one of the ERROR_* sentinel
     * constants (>= 1000) for client-side failures — the two ranges never overlap, so a plain
     * numeric comparison is enough to tell them apart without extra state.
     */
    private fun describeDownloadFailure(reason: Int): String = when {
        reason in 400..599 -> "server error $reason"
        reason == DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage space"
        reason == DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage not available"
        reason == DownloadManager.ERROR_HTTP_DATA_ERROR -> "connection dropped"
        reason == DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "too many redirects"
        reason == DownloadManager.ERROR_CANNOT_RESUME -> "couldn't resume download"
        reason == DownloadManager.ERROR_FILE_ERROR -> "local file error"
        else -> "network error (code $reason)"
    }

    private fun startProgressTracking(id: Long) {
        progressJob?.cancel()
        progressJob = viewModelScope.launch(ioDispatcher) {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return@launch
            while (true) {
                dm.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        if (total > 0) _downloadProgress.value = downloaded.toFloat() / total.toFloat()
                        val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        if (status == DownloadManager.STATUS_FAILED) {
                            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                            val modelLabel = _downloadingItem.value?.label ?: "Model"
                            Logger.log("Download failed: id=$id, reason=$reason", TAG)
                            _downloadError.value = "$modelLabel download failed: ${describeDownloadFailure(reason)}"
                        }
                        if (status == DownloadManager.STATUS_SUCCESSFUL || status == DownloadManager.STATUS_FAILED || status == DownloadManager.STATUS_PAUSED) {
                            _downloadProgress.value = null
                            _downloadingItem.value = null
                            return@launch
                        }
                    }
                }
                delay(500)
            }
        }
    }

    private fun handleDownloadSuccess() {
        _downloadProgress.value = null; _downloadingItem.value = null; progressJob?.cancel()
        val modelId = lastDownloadedId ?: return
        val engineKey = lastDownloadType ?: return

        Logger.log("Download success handler. ID: $modelId, Engine: $engineKey", TAG)

        val localFile = modelDownloader.resolveLocalFile(modelId, engineKey)
        
        if (localFile?.exists() == true) {
            Logger.log("File/Dir verified on disk: ${localFile.absolutePath}", TAG)
            viewModelScope.launch {
                settingsRepo.setModelDownloaded(modelId, true)
                Logger.log("setModelDownloaded(true) completed for $modelId", TAG)
                appStateManager.refreshAll()
                rebuildUiLists()
            }
        } else {
            Logger.log("Verification failed: $modelId ($engineKey) not found at expected location", TAG)
        }

        lastDownloadType = null
    }

    private fun handleDownloadFailure() {
        showSuccessMessage(languageManager.getString("error_download_failed"))
        lastDownloadType = null
    }

    private fun showSuccessMessage(msg: String) {
        _selectionSuccessMessage.value = msg
        viewModelScope.launch { delay(5000); _selectionSuccessMessage.value = null }
    }

    override fun onCleared() {
        super.onCleared()
        context.unregisterReceiver(onDownloadCompleteLocal)
        progressJob?.cancel()
    }
}
