package com.voxapps.commander.ui.screens.settings

import com.voxapps.commander.ui.LocalLanguageManager

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.data.remote.EngineRuntime
import com.voxapps.commander.domain.engine.CloudDeadline
import com.voxapps.commander.data.remote.RemoteModelRegistry
import com.voxapps.commander.domain.intent.interpreter.LlmModelInfo
import com.voxapps.commander.domain.localization.LanguageManager
import com.voxapps.commander.domain.model.AppModel
import com.voxapps.commander.state.AppStateManager
import com.voxapps.services.ServiceProbe
import com.voxapps.design.picklist.ConnectionTestCard
import com.voxapps.design.picklist.ServicePicklist
import com.voxapps.commander.ui.components.EngineModelSection
import com.voxapps.commander.utils.Strings
import com.voxapps.design.settings.SettingsSectionCard

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntentEnginesSubTab(

    settingsRepo: SettingsRepository,
    appStateManager: AppStateManager,
    onDownloadModel: (String, String, String?) -> Unit,
    onDeleteModel: (String, String) -> Unit,
    downloadProgress: Float?,
    downloadingItem: AppModel?,
    onCancelDownload: () -> Unit,
    onFallbackChanged: () -> Unit = {},
    onImportIntentModel: () -> Unit = {},
    refreshTrigger: Int = 0
) {
        val languageManager = LocalLanguageManager.current
    val uiState by appStateManager.uiState.collectAsStateWithLifecycle()

    // Download guard state
    var showMeteredWarning by remember { mutableStateOf(false) }
    var showWifiOnlyBlocked by remember { mutableStateOf(false) }
    var pendingDownloadSize by remember { mutableStateOf("") }
    var pendingDownloadAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    
    // 1. Engine key IS the processor — same value from models.json or virtual_models.json
    val engineKey = uiState.aiProcessor

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // --- ENGINE SELECTION ---
        SettingsSectionCard(languageManager.getString("intent_engine_section")) {
            run {
                // The cloud/Google toggles live in Advanced settings → Engine & Model Management;
                // this screen only reflects them (gated entries disable in the picker below).

                // Every engine that interprets, on-device or not. The cloud services are declared
                // engines too, in virtual_models.json, and arrive with the rest.
                val aiOptions = remember(uiState.availableModels) {
                    RemoteModelRegistry.serviceEntries("llm")
                }

                // One component decides what belongs under the selection, from what the engine
                // declares: the key field for a cloud service, the reachability test for
                // anything with an endpoint, neither for an on-device one. The search providers
                // use it as well, so both screens show those parts in the same order.
                ServicePicklist(
                    items = aiOptions,
                    selected = aiOptions.firstOrNull { it.id == uiState.aiProcessor },
                    itemLabel = { RemoteModelRegistry.getEngineLabel(it.id, languageManager) },
                    onSelect = { appStateManager.setAiProcessor(it.id) },
                    credentialFor = { uiState.credentials.forEngine(it.credentialOwnerId) },
                    onCredentialCommit = { entry, key ->
                        appStateManager.setEngineApiKey(entry.credentialOwnerId, key)
                    },
                    credentialLabel = languageManager.getString("engine_api_key"),
                    // The cloud toggle gates exactly what its stored key says — cloud engines.
                    // AiEngineResolver only consults it for a Choice whose requiresCloud is
                    // true, so a local engine runs (and is configured here) regardless; hiding
                    // this whole picker behind the toggle would make a fully-local setup demand a
                    // cloud-named consent to reach its own engine.
                    // Both schema-driven gates, the same predicates the voice picker applies:
                    // `runtime: "cloud"` answers to the cloud toggle, the "google_service"
                    // capability to the Google on-device toggle.
                    itemEnabled = { entry ->
                        when {
                            RemoteModelRegistry.runtimeOf(entry.id) == EngineRuntime.CLOUD &&
                                !uiState.cloudIntelligenceEnabled -> false
                            RemoteModelRegistry.hasCapability(entry.id, "google_service") &&
                                !uiState.googleServicesEnabled -> false
                            else -> true
                        }
                    },
                    // Named per entry: an engine may be greyed for the cloud gate or the Google
                    // one, and one sentence for both misnames whichever it is not.
                    disabledSuffix = { entry ->
                        if (RemoteModelRegistry.hasCapability(entry.id, "google_service")) {
                            languageManager.getString("engine_google_disabled_suffix")
                        } else {
                            languageManager.getString("engine_cloud_disabled_suffix")
                        }
                    },
                    itemNote = { entry ->
                        // Credentials come from uiState rather than a snapshot read: this is
                        // composition, so a value fetched here would be fixed until something
                        // else recomposed the menu.
                        if (entry.requiresCredential && !uiState.credentials.has(entry.id))
                            " — needs an API key" else ""
                    },
                    helpTextFor = { entry ->
                        entry.helpTextKey?.let { languageManager.getString(it) }
                            ?.takeIf { it.isNotBlank() && it != entry.helpTextKey }
                    },
                    timeoutSecondsFor = { CloudDeadline.secondsFor(it.id, settingsRepo) }
                )
            }
        }

        // --- NLU MODEL SELECTION ---
        SettingsSectionCard(languageManager.getString("nlu_model_selection_title")) {
            // The models the schemas declare for this engine. Without one, and without an import,
            // no list is shown below.
            val declaredNlu = uiState.availableModels[engineKey] ?: emptyList()
            // The user's own gguf files, listed first and treated like any other model — same
            // mechanism as the voice tabs, gated on the engine declaring custom_model_import.
            // They come from the settings snapshot, which Compose does not observe, so they are
            // read again only when one of these keys changes. An import and a delete raise
            // refreshTrigger; a model picked from the list changes the selection.
            val nluModels = remember(declaredNlu, refreshTrigger, uiState.activeIntentModelId) {
                com.voxapps.commander.domain.engine.EngineSpecs.importedRows(settingsRepo, engineKey) + declaredNlu
            }

            if (RemoteModelRegistry.supportsCustomImport(engineKey)) {
                OutlinedButton(
                    onClick = onImportIntentModel,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(languageManager.getString("import_custom_model"))
                }
            }

            if (nluModels.isNotEmpty()) {
                val selectedModel = remember(uiState.activeIntentModelId, nluModels) {
                    nluModels.find { it.id == uiState.activeIntentModelId }
                }

                EngineModelSection(
                    title = languageManager.getString("nlu_model_selection_title"),
                    showHeaderTitle = false,
                    // Only a downloadable engine can be an offline fallback. The section leaves out
                    // a cloud engine by itself; with the default, the checkbox would still appear
                    // for one of another runtime, such as an engine the OS supplies — whose models
                    // can report isBuiltIn, which the section reads as "already downloaded" and
                    // therefore selectable.
                    showFallback = RemoteModelRegistry.runtimeOf(engineKey) == EngineRuntime.LOCAL_FILE,

                    settingsRepo = settingsRepo,
                    appStateManager = appStateManager,
                    header = languageManager.getString("available_models_header"),
                    items = nluModels,
                    selectedItem = selectedModel,
                    itemLabel = {
                        // A user's own file is told apart from a schema-declared model at a glance.
                        val suffix = if (it is com.voxapps.commander.domain.model.ImportedModel)
                            languageManager.getString("model_imported_suffix") else ""
                        "${it.label}$suffix (${it.sizeDescription})"
                    },
                    modelIdProvider = { it.id },
                    onItemSelected = { model, isDownloaded ->
                        appStateManager.setActiveIntentModelId(model.id)
                        appStateManager.saveIntentModelSelection(engineKey, model.id)
                    },
                    onDownloadRequest = { model ->
                        val downloadAction = {
                            appStateManager.setActiveIntentModelId(model.id)
                            appStateManager.saveIntentModelSelection(engineKey, model.id)
                            onDownloadModel(model.id, engineKey, null)
                        }
                        val isMetered = com.voxapps.commander.utils.NetworkMonitor.isMetered
                        when {
                            uiState.downloadPreference == "wifi_only" && isMetered -> {
                                pendingDownloadSize = model.sizeDescription
                                showWifiOnlyBlocked = true
                            }
                            isMetered -> {
                                pendingDownloadSize = model.sizeDescription
                                pendingDownloadAction = downloadAction
                                showMeteredWarning = true
                            }
                            else -> downloadAction()
                        }
                    },
                    onDeleteRequest = { model -> onDeleteModel(model.id, engineKey) },
                    onCancelDownload = onCancelDownload,
                    downloadProgress = downloadProgress,
                    downloadingItem = downloadingItem,
                    currentProcessor = uiState.aiProcessor,
                    fallbackCategory = Strings.FallbackCategories.INTENT,
                    onFallbackChanged = onFallbackChanged,
                    refreshTrigger = refreshTrigger
                )
            
                if (selectedModel != null) {
                    Text(
                        text = languageManager.getString("engine_type_label").format(RemoteModelRegistry.getEngineLabel(engineKey, languageManager)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
            }
        }
    }

    // --- DOWNLOAD GUARD DIALOGS ---
    if (showMeteredWarning) {
        AlertDialog(
            onDismissRequest = { showMeteredWarning = false },
            title = { Text(languageManager.getString("metered_warning_title")) },
            text = { Text(languageManager.getString("metered_warning_msg").format(pendingDownloadSize)) },
            confirmButton = {
                TextButton(onClick = {
                    showMeteredWarning = false
                    pendingDownloadAction?.invoke()
                    pendingDownloadAction = null
                }) {
                    Text(languageManager.getString("metered_warning_continue"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showMeteredWarning = false; pendingDownloadAction = null }) {
                    Text(languageManager.getString("cancel_button"))
                }
            }
        )
    }
    if (showWifiOnlyBlocked) {
        AlertDialog(
            onDismissRequest = { showWifiOnlyBlocked = false },
            title = { Text(languageManager.getString("wifi_only_blocked_title")) },
            text = { Text(languageManager.getString("wifi_only_blocked_msg").format(pendingDownloadSize)) },
            confirmButton = {
                TextButton(onClick = { showWifiOnlyBlocked = false }) {
                    Text(languageManager.getString("ok_button"))
                }
            }
        )
    }
}
