package com.voxapps.commander.data.remote

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Immutable

import com.google.gson.Gson
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.domain.localization.LanguageManager
import com.voxapps.commander.domain.model.AppModel
import com.voxapps.logging.Logger
import com.voxapps.services.RemoteSchema
import com.voxapps.commander.utils.NetworkMonitor
import com.voxapps.commander.utils.Strings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.net.URL
import android.content.Context

/**
 * Models.json Schema Objects - The Wrapper
 *
 * Every field defaults, so a repo serving `{}` parses into a schema with no engines rather than
 * throwing or producing nulls behind non-null types. That is what makes "point the repository at
 * something empty and get only what is compiled in" a supported configuration instead of a crash.
 */
data class RemoteModelSchema(
    val schema_version: Int = 0,
    val prompts: Map<String, String>? = null,
    val engines: Map<String, RemoteEngineConfig> = emptyMap()
)

data class RemoteEngineConfig(
    val engine_label: String? = null,
    val type: List<String> = emptyList(),
    /** Defaulted like everything else here: without a default on *every* parameter Kotlin emits no
     *  no-arg constructor, so Gson allocates the object without running one, and each absent field
     *  arrives null, or false or 0 where it is a primitive. An engine that leaves this one out is
     *  not an error: it counts as not multilingual. */
    val is_multilingual: Boolean = false,
    val extension: String = "",
    val is_default_wake_word: Boolean = false,
    val capabilities: List<String> = emptyList(),
    /** See [EngineRuntime]. Null when the engine declares none, which validateSchema() reports at
     *  load. The type has to allow it: Gson writes an explicit `null` straight through a non-null
     *  Kotlin type, and `copy` would throw on that before the report. */
    val runtime: String? = null,
    /** See [EntryPoint]. Nullable for the same reason, and because virtual engines have no file. */
    val entry: EntryPoint? = null,
    /** Which on-device implementation serves this engine — see [backendOf]. Only `local_llm`
     *  engines carry it; everything else leaves it null. */
    val backend: String? = null,
    /** How long a call to this engine may take, when the engine knows better than the user's
     *  general setting — see [com.voxapps.commander.domain.engine.CloudDeadline]. Null means the
     *  setting decides. */
    val timeout_seconds: Int? = null,
    /** The `prompts` entry this engine wants, when the one written for its runtime does not suit
     *  it. Null means the runtime's prompt, then the standard one. */
    val prompt_id: String? = null,
    /** A translations key for this engine's name, resolved before [engine_label]. Without it a
     *  schema could only ship one language's label to a four-language settings screen —
     *  [engine_label] is the fallback for whoever has no translation. */
    val label_key: String? = null,
    /** Where the user obtains a credential for this engine — shown as a link beside the key field.
     *  An engine that needs a key but says nothing about where to get one simply shows no link. */
    val api_key_url: String? = null,
    /** Where this engine's service lives. The probe below is resolved against it, and it is the
     *  only host a probe can reach. */
    val endpoint: String? = null,
    /**
     * A path that answers cheaply if this engine is reachable and its credential is accepted — a
     * models listing, not an inference. Declaring it is what gives an engine a connection test,
     * including one added to this schema by hand.
     *
     * Relative to [endpoint] (`/models`), or omitted to probe the endpoint itself. Absolute URLs are
     * refused: the credential travels with this request, and a path can only reach the host the
     * declaration already names.
     */
    val probe_url: String? = null,
    /** How the credential attaches — see [com.voxapps.services.AuthDeclaration]. */
    val auth: com.voxapps.services.AuthDeclaration? = null,
    /** A translations key for the sentence explaining how to get that credential. A key rather than
     *  the sentence itself, for the same reason as [label_key]. */
    val api_key_help_key: String? = null,
    val models: List<RemoteModelItem> = emptyList()
)

/**
 * Where an engine's loadable artefact ends up once the download has been unpacked.
 *
 * This exists because "the model" is a different shape per engine: whisper hands its library the
 * downloaded file itself, Piper hands sherpa-onnx a file *inside* the extracted directory, and Vosk
 * hands `Model(path)` the *directory* — the file it contains is only proof that the directory is the
 * right one. A single `File` path cannot describe all three without saying which of them it is.
 *
 * Declared as a marker to search for rather than a fixed relative path on purpose. Upstream archives
 * sometimes carry a wrapper directory and sometimes do not — that is the packaging choice of
 * whoever published the model, and it can change between releases of the same engine. Searching
 * absorbs that; a fixed path encodes someone else's tarball layout into our schema.
 *
 * @param self the downloaded file *is* the artefact — nothing was extracted (`.bin`, `.task`).
 * @param match glob matched against names inside the extracted directory, e.g. `*.onnx` or `am`.
 * @param target `"file"` to hand over the match itself, `"dir"` for the directory containing it.
 */
data class EntryPoint(
    val self: Boolean = false,
    val match: String? = null,
    val target: String? = null
)

/**
 * What an engine actually is, declared rather than inferred.
 *
 * Not decided by elimination against a list of cloud keys: that would call every key missing from
 * the list local, and nothing would flag an engine it misjudges.
 *
 * Deliberately a dedicated field and not a capability. Capabilities are additive, so absence means
 * "no" and a missing one is indistinguishable from a deliberate one. Exactly one runtime per engine,
 * validated on load, makes a missing or misspelled value *detectable*.
 */
enum class EngineRuntime(val key: String) {
    /** Downloadable artefact on disk; the engine loads it through [EntryPoint]. */
    LOCAL_FILE("local_file"),

    /** Answered over the network. No file, no download, needs a credential. */
    CLOUD("cloud"),

    /** On-device but supplied by an OS service, so it can be *absent* on a given device
     *  (Google STT, the platform TTS) — which is what the availability probes check today. */
    ANDROID_LOCAL("android_local"),

    /** On-device and built into the engine itself; nothing to download and nothing to resolve
     *  (Porcupine's builtin keywords). */
    DEVICE_BUILTIN("device_builtin");

    companion object {
        fun fromKey(key: String?): EngineRuntime? = entries.find { it.key == key }
    }
}

/**
 * The Unified Model Item. Implements AppModel directly.
 */
@Immutable
data class RemoteModelItem(
    override val id: String = "",
    override val label: String = "",
    /** Defaulted for the same Gson reason as the schema's own fields: a virtual engine's model, if
     *  it ever declares one, has nothing to download. */
    val path: String = "",
    val size_mb: Int = 0,
    val size_label: String? = null,
    val is_multilingual: Boolean? = null,
    val lang_code: String? = null,
    val engine_type: String? = null,
    val is_remote: Boolean = false,
    /**
     * Optional SHA-256 of the downloaded artefact, lowercase hex.
     *
     * Declared *here*, in the schema, rather than checked against something the app knows: these
     * files are meant to be fully dynamic — a provider points wherever they like, and that is the
     * feature. A hash written beside the URL carries the authority of the schema that holds both. A
     * copy from the default repository is adopted only under a valid signature, so there "point
     * anywhere" and "the bytes are what the provider intended" are not in tension. A fork's copy is
     * adopted without one, and its hashes vouch for no more than the fork does.
     *
     * Absent means unverified, and is supported: a third-party schema has no obligation to carry
     * hashes.
     */
    val sha256: String? = null
) : AppModel {
    override val url: String get() = path
    override val sizeDescription: String get() = size_label ?: "$size_mb MB"
    override val engineType: String get() = engine_type ?: ""
    override val langCode: String? get() = lang_code
    override val isBuiltIn: Boolean get() = !is_remote
}

/**
 * Represents a virtual model that doesn't exist as a downloadable file (e.g. Cloud APIs).
 */
data class VirtualModelItem(
    override val id: String = "",
    override val label: String = "",
    override val engineType: String = "",
    override val sizeDescription: String = "Cloud API",
    override val url: String = "",
    override val langCode: String? = null,
    override val isBuiltIn: Boolean = true
) : AppModel

/**
 * Orchestrator for Dynamic Model Registration.
 * Single Source of Truth for all available models across all engines.
 * Acts as a ModelManagementParser: fetch -> cache -> wrapper -> Reactive Map.
 */
object RemoteModelRegistry {
    private const val TAG = Strings.Tags.REMOTE_MODEL_REGISTRY
    private val gson = Gson()

    /** Artefact extensions that arrive compressed. See [isArchiveEngine]. Exposed so a test can
     *  check the real models.json against the production list rather than restating it. */
    @VisibleForTesting
    internal val ARCHIVE_EXTENSIONS = listOf(".zip", ".tar.bz2")
    
    // The Wrapper Object (The SSOT in memory)
    /** Written by [applyMerged], on Main when the schemas load and on Dispatchers.IO when a refresh
     *  adopts a copy; read pervasively from Compose on Main — every engine/model lookup in Settings
     *  goes through it. */
    @Volatile private var cachedSchema: RemoteModelSchema? = null

    // Reactive signal that the registry has updated
    private val _registryUpdateSignal = MutableStateFlow(0L)
    val registryUpdateSignal: StateFlow<Long> = _registryUpdateSignal.asStateFlow()

    // Centralized model map: EngineName -> List<AppModel>
    private val _modelMap = MutableStateFlow<Map<String, List<AppModel>>>(emptyMap())
    val modelMap: StateFlow<Map<String, List<AppModel>>> = _modelMap.asStateFlow()

    /** Set by [init]. Each [RemoteSchema] keeps a context of its own, so nothing here reads it. */
    @Volatile private var appContext: Context? = null

    // Reactive load status for splash screen
    enum class LoadStatus { LOADING, LOADED_FROM_REMOTE, LOADED_FROM_CACHE, NO_NETWORK }
    private val _loadStatus = MutableStateFlow(LoadStatus.LOADING)
    val loadStatus: StateFlow<LoadStatus> = _loadStatus.asStateFlow()

    private const val LOCAL_FILE_NAME = "models.json"
    private const val VIRTUAL_FILE_NAME = "virtual_models.json"

    /**
     * The engine catalogue, and the cloud engines declared beside it.
     *
     * Two files rather than one because they answer to different owners: `models.json` describes
     * what can be downloaded and run, while `virtual_models.json` describes services that need no
     * download — and a deployment may serve an empty copy of the second to say "nothing here leaves
     * the device", which is a legitimate answer rather than a broken file. Hence the different
     * [usable] rules. The second file is loaded first, and nothing reads it until the catalogue
     * arrives, so whether it can be read at all is part of its own rule: a throw at the merge would
     * be charged to the catalogue.
     *
     * Both rebuild the same merged registry when they load, so it does not matter which arrives
     * first or whether only one of them changed.
     */
    private val virtualSchema = RemoteSchema(
        fileName = VIRTUAL_FILE_NAME,
        type = RemoteModelSchema::class.java,
        usable = { canBeMerged(it) },
        tag = TAG,
        onLoaded = { applyMerged() }
    )

    private val modelsSchema = RemoteSchema(
        fileName = LOCAL_FILE_NAME,
        type = RemoteModelSchema::class.java,
        usable = { it.engines.isNotEmpty() },
        tag = TAG,
        onLoaded = { applyMerged() }
    )

    fun init(context: Context) {
        appContext = context.applicationContext
        // Virtual first, so the merge has both halves the moment models.json lands.
        virtualSchema.init(context)
        modelsSchema.init(context)
    }

    /**
     * Installs whatever is loaded as the registry's contents, virtual engines merged in first.
     *
     * Every path that assigns the schema goes through here, because a merge only some of them
     * perform is a registry whose contents depend on how the app happened to start. Virtual engines
     * are merged *under* the catalogue so a schema describing an engine of its own always wins over
     * the declaration of the same key.
     */
    private fun applyMerged() {
        val models = modelsSchema.value ?: return
        val virtual = virtualSchema.value?.engines.orEmpty()
        cachedSchema = normalised(models.copy(engines = virtual + models.engines))
        rebuildModelMap()
        _registryUpdateSignal.value++
        _loadStatus.value =
            if (modelsSchema.source != RemoteSchema.Source.BUNDLED) LoadStatus.LOADED_FROM_REMOTE
            else LoadStatus.LOADED_FROM_CACHE
    }

    /** Whether the merge can read every engine that [schema] declares, an empty copy included. */
    @VisibleForTesting
    internal fun canBeMerged(schema: RemoteModelSchema): Boolean =
        runCatching { modelsOf(normalised(schema).engines) }.isSuccess

    /** [schema] in the shape the app actually runs rather than the shape Gson happened to produce:
     *  what [applyMerged] installs, what [canBeMerged] tries, and what a test asserts against. */
    @VisibleForTesting
    internal fun normalised(schema: RemoteModelSchema): RemoteModelSchema =
        schema.copy(engines = schema.engines.orEmpty().mapValues { it.value.withSafeCollections() })

    /**
     * Replaces the collections Gson may have left null with empty ones.
     *
     * Every parameter of [RemoteEngineConfig] has a default, so Gson builds it through the
     * constructor and an *absent* field takes that default. This covers the other half of the
     * problem: a collection written as an explicit `null` is null whichever way the object was
     * made, and a schema served from a repository can say anything at all. Normalising once, where
     * the schema is installed, means no reader has to defend itself.
     */
    @Suppress("SENSELESS_COMPARISON")
    private fun RemoteEngineConfig.withSafeCollections(): RemoteEngineConfig = copy(
        // Not only the collections: `extension` is a non-null String, and an explicit `null` in the
        // JSON leaves it null just the same — which `copy` itself fails on, before anything has a
        // chance to read it.
        extension = extension ?: "",
        type = type ?: emptyList(),
        capabilities = capabilities ?: emptyList(),
        models = models ?: emptyList()
    )

    /**
     * Rebuilds the memory map from the current cached schema.
     */
    private fun rebuildModelMap() {
        val schema = cachedSchema ?: return

        Logger.log("rebuildModelMap starting...", TAG)

        schema.engines.forEach { (key, config) ->
            Logger.log("Ingesting engine: $key (type=${config.type}, models=${config.models.size})", TAG)
        }
        val newMap = modelsOf(schema.engines)

        Logger.log("Final modelMap keys: ${newMap.keys}", TAG)
        _modelMap.value = newMap
        validateSchema()
    }

    /** The models of each engine, each carrying the key of its engine as `engine_type`. */
    private fun modelsOf(engines: Map<String, RemoteEngineConfig>): Map<String, List<AppModel>> =
        engines.mapValues { (key, config) -> config.models.map { it.copy(engine_type = key) } }

    /**
     * Reports engines whose declaration the code cannot act on, at load time rather than at the
     * moment something needs them.
     *
     * Logs only — a schema this cannot parse is still better than no schema, and the remote copy is
     * user-configurable, so refusing to load would let a bad file brick the picker. The value is
     * that a missing or misspelled field becomes visible in one line at startup instead of
     * surfacing later as "my engine vanished from settings".
     */
    private fun validateSchema() {
        val schema = cachedSchema ?: return
        schema.engines.forEach { (key, config) ->
            if (EngineRuntime.fromKey(config.runtime) == null) {
                Logger.log(
                    "Engine '$key' has ${if (config.runtime == null) "no" else "unrecognised"} " +
                        "runtime${config.runtime?.let { " '$it'" } ?: ""} — falling back to inference",
                    TAG
                )
            }
            if (runtimeOf(key) == EngineRuntime.LOCAL_FILE && config.entry == null) {
                Logger.log("Engine '$key' is local_file but declares no entry point", TAG)
            }
        }
    }

    /**
     * The declared [EngineRuntime] for an engine, with an inference fallback for schemas written
     * before the field existed.
     *
     * The fallback is kept because the remote copy can legitimately be older than the app — a user
     * pointing [SettingsRepository]'s `modelRepoBaseUrl` at their own repo controls when it updates,
     * and a v11 schema must not classify every engine as unknown.
     */
    fun runtimeOf(engineKey: String): EngineRuntime? {
        val config = cachedSchema?.engines?.get(engineKey)
        EngineRuntime.fromKey(config?.runtime)?.let { return it }

        // Legacy inference: an engine that downloads something is a local file; a known cloud
        // processor key is cloud. Anything else stays null rather than guessing, so callers can
        // tell "old schema, inferred" from "genuinely unknown".
        if (config != null && config.extension.isNotBlank()) return EngineRuntime.LOCAL_FILE
        if (engineKey in Strings.AiProcessors.CLOUD_PROCESSORS) return EngineRuntime.CLOUD
        return null
    }

    /**
     * Which on-device implementation runs this engine's models — the value an interpreter matches
     * with its own `backendId`.
     *
     * Only meaningful for `local_llm` engines, and only because there is more than one of them: the
     * model *format* is the engine's business (its extension), while the *runtime that reads it* is
     * this. Null for every other engine, and for a schema written before the field existed — which
     * a user pointing `modelRepoBaseUrl` at their own repo can legitimately still be serving, so
     * the caller decides what an unlabelled engine means rather than being told it is unknown.
     */
    fun backendOf(engineKey: String): String? =
        cachedSchema?.engines?.get(engineKey)?.backend?.takeIf { it.isNotBlank() }

    /**
     * The call budget this engine declares for itself, or null to let the user's setting decide.
     *
     * Only an engine that a loaded schema describes can answer, a cloud engine included, so
     * declaring the value is a data change and not a code one.
     */
    fun declaredTimeoutSeconds(engineKey: String): Int? =
        cachedSchema?.engines?.get(engineKey)?.timeout_seconds?.takeIf { it > 0 }

    fun getEngineTypes(): List<String> = cachedSchema?.engines?.keys?.toList() ?: emptyList()

    /**
     * Rebuilds the model map from the loaded schemas and signals the update. A model the user
     * imported is not in the map: `EngineSpecs.importedRows` lists those for the screens.
     */
    fun refreshModelMap() {
        rebuildModelMap()
        _registryUpdateSignal.value++
    }

    fun getEngineKeysByType(type: String): List<String> {
        val result = cachedSchema?.engines?.filter { type in it.value.type }?.keys?.toList() ?: emptyList()
        Logger.log("getEngineKeysByType(type=$type) -> $result", TAG)
        return result
    }

    /**
     * The label an engine declares in models.json, or the key itself when it declares none.
     *
     * For callers with no LanguageManager to hand. It skips the localized fallbacks that
     * [getEngineLabel] applies to the virtual processors, which is fine for engines the schema
     * actually describes — every wake-word and downloadable engine carries a label of its own.
     */
    fun declaredEngineLabel(engineKey: String): String =
        cachedSchema?.engines?.get(engineKey)?.engine_label ?: engineKey

    /**
     * The engine's name for a settings screen: its translated label, then the one written in the
     * schema, then the key made presentable.
     *
     * The translation comes first because a label in JSON can only ever be in one language, and this
     * app ships several. An engine can name its translation with `label_key`, so a new engine needs
     * no code here.
     */
    fun getEngineLabel(engineKey: String, languageManager: LanguageManager): String {
        val config = cachedSchema?.engines?.get(engineKey)
        config?.label_key?.let { key ->
            val translated = languageManager.getString(key)
            if (translated.isNotBlank() && translated != key) return translated
        }
        if (config?.engine_label != null) return config.engine_label
        return engineKey.replace("_", " ").uppercase()
    }

    fun getModels(engineKey: String): List<AppModel> {
        return _modelMap.value[engineKey] ?: emptyList()
    }

    /**
     * One declared model, or null when the engine or the id is unknown.
     *
     * The entry as the schema declares it, with the fields [AppModel] does not carry — such as the
     * [RemoteModelItem.sha256] the checksum check reads.
     */
    fun getModel(modelId: String, engineKey: String): RemoteModelItem? =
        cachedSchema?.engines?.get(engineKey)?.models?.firstOrNull { it.id == modelId }

    fun getExtension(engineKey: String): String = cachedSchema?.engines?.get(engineKey)?.extension ?: ""

    fun getEngineTypes(engineKey: String): List<String> = cachedSchema?.engines?.get(engineKey)?.type ?: emptyList()

    fun getEngineType(engineKey: String): String? = getEngineTypes(engineKey).firstOrNull()

    /**
     * Whether the user may hand this engine a model of their own.
     *
     * A declaration, because it is a property of the engine: Porcupine's keywords are licence-locked
     * to the account that generated them, so its files cannot be imported however local it is. The
     * file extension cannot answer it either, since an engine that downloads files need not take one
     * from the user.
     */
    fun supportsCustomImport(engineKey: String): Boolean =
        hasCapability(engineKey, "custom_model_import")

    fun isZipEngine(engineKey: String): Boolean = getExtension(engineKey).equals(".zip", ignoreCase = true)

    /**
     * The MIME types a picker should offer for this engine's own model file.
     *
     * From the declared extension, so the file chooser shows the kind of file the engine can
     * actually load instead of every file on the device.
     *
     * The system picker filters by MIME type rather than by name, so an extension has to be
     * translated into one — and only the archive formats have a type every provider agrees on. The
     * model formats do not, which is why they are left unfiltered rather than filtered by a guess:
     * see below. The picked name is checked afterwards either way.
     */
    fun pickerMimeTypes(engineKey: String): Array<String> =
        mimeTypesForExtension(getExtension(engineKey))

    /** The mapping itself, so it can be checked against a schema without loading one. */
    internal fun mimeTypesForExtension(extension: String): Array<String> = when (extension.lowercase()) {
        // Registered types, so a provider that reports them is a provider following the standard.
        // Filtering here is safe: a .zip is typed as a .zip everywhere.
        ".zip" -> arrayOf("application/zip", "application/x-zip-compressed")
        ".tar.bz2" -> arrayOf("application/x-bzip2", "application/x-bzip-compressed-tar")

        /*
         * Everything else is offered unfiltered, deliberately.
         *
         * A model file has no registered type, so each provider names it as it pleases — usually
         * `application/octet-stream`, sometimes not. The picker filters by type and cannot filter by
         * name, so naming types here would grey out any file typed differently: the user would see
         * their model in the list and be unable to select it, with nothing on screen explaining why.
         *
         * A longer list is a worse afternoon; an unpickable file is a dead end. The name is checked
         * after picking either way, and a wrong one is rejected with the extension the engine
         * wanted.
         */
        else -> arrayOf("*/*")
    }

    /**
     * Whether this engine keeps one model *per language*.
     *
     * The question a custom import's storage key asks, and the one the model filter asks.
     * [isArchiveEngine] — whether the download arrives compressed — cannot answer it: that is about
     * packaging and says nothing about language. With it as the answer, a per-language engine
     * shipping single files would store its imports under no language, and every language's list
     * would show all of them.
     *
     * Derived from the models themselves, so a multilingual engine — one model serving every
     * language — answers no.
     */
    fun isPerLanguage(engineKey: String): Boolean = getLanguages(engineKey).isNotEmpty()

    /**
     * True when the engine's artefact is a compressed archive that must be extracted before the
     * model is usable — as opposed to a single file that is ready the moment the download lands.
     *
     * Every caller that acts on that distinction must ask *this*, not [isZipEngine]: the download
     * layer routes archives to a temporary directory, resolves them to an extracted directory
     * rather than a file, and has to unpack them before signalling success. Asking `.zip` alone
     * sends any other archive down the ready-as-is path, where it is never extracted and then fails
     * verification because no directory exists at the resolved location.
     *
     * [ARCHIVE_EXTENSIONS] is a list in the code because each entry needs its own decoder in
     * ModelDownloader, so a format cannot be added by data alone.
     */
    fun isArchiveEngine(engineKey: String): Boolean =
        ARCHIVE_EXTENSIONS.any { getExtension(engineKey).equals(it, ignoreCase = true) }

    /** True for any on-device local LLM engine (declared via the "local_llm" capability in
     *  models.json, not the "llm" type) — there can be more than one (e.g. one per model file
     *  format: .task vs .litertlm), each independently selectable as the user's AI processor. */
    fun isLlmEngine(engineKey: String): Boolean = hasCapability(engineKey, "local_llm")

    /** Every engine key declaring the "local_llm" capability — by capability rather than by type, so
     *  a new local LLM engine (a different model format, a different runtime) needs zero code
     *  changes here. */
    fun getLlmEngineKeys(): List<String> =
        cachedSchema?.engines?.filter { hasCapability(it.key, "local_llm") }?.keys?.toList() ?: emptyList()

    fun isWakeWordEngine(engineKey: String): Boolean = "wake_word" in getEngineTypes(engineKey)

    fun isVoiceEngine(engineKey: String): Boolean = "voice" in getEngineTypes(engineKey)

    /**
     * The engine a fresh install starts on (`SettingsRepositoryImpl` falls back to this when no
     * `voiceProcessor` is stored).
     *
     * Constrained to [EngineRuntime.LOCAL_FILE]: "first voice engine in the map" is map order, and
     * the virtual engines stand ahead of the catalogue's in it. So the first one can be a cloud
     * engine, which would silently hand a brand-new install a processor that needs an API key it
     * does not have, or an OS-supplied one that the device may lack.
     *
     * Falls back to any voice engine when none is a local file: that is a registry deliberately
     * serving no such engine, where one of the others is the honest answer and an empty picker is
     * not.
     */
    fun getDefaultVoiceEngineKey(): String? =
        getEngineKeysByType("voice").firstOrNull { runtimeOf(it) == EngineRuntime.LOCAL_FILE }
            ?: getEngineKeysByType("voice").firstOrNull()

    /**
     * The LLM engine to use when nothing has been chosen.
     *
     * Skips engines the schema marks `google_service` unless [allowGoogle] says the user has
     * consented, and defaults to not: a derived default is the one selection the user never made, so
     * it must not be the one they have to opt into. The engines that cannot see settings — the
     * retired-key remaps, the import normaliser — take that default and are right to, since none of
     * them represents a fresh act of consent. Falls through to the first engine of any kind when
     * every one is gated, so a registry serving only gated engines still names something rather than
     * leaving the cascade with no primary at all.
     */
    fun getDefaultLlmEngineKey(allowGoogle: Boolean = false): String? =
        getLlmEngineKeys().firstOrNull { allowGoogle || !hasCapability(it, "google_service") }
            ?: getLlmEngineKeys().firstOrNull()

    fun isMultilingual(engineKey: String): Boolean = cachedSchema?.engines?.get(engineKey)?.is_multilingual ?: false

    fun hasCapability(engineKey: String, capability: String): Boolean {
        return capability in (cachedSchema?.engines?.get(engineKey)?.capabilities ?: emptyList())
    }

    /** Whether [processor] (an `aiProcessor` setting value, the key of a cloud or an on-device
     *  engine) accepts image input. Declared, not listed: the loaded schemas say it per engine, so a
     *  key none of them describes answers no. */
    fun isMultimodal(processor: String): Boolean = hasCapability(processor, "multimodal")

    /**
     * Whether [processor] runs on-device rather than calling out to a cloud API.
     *
     * Answered from the engine's [EngineRuntime] rather than by elimination against a list of cloud
     * keys, which would make every unrecognised key local — including a typo.
     *
     * **An unknown key reports false.** The caller is `CapabilityQueryReceiver`, whose reply
     * tells a satellite app whether it may hand Commander an image; "I don't know what this engine
     * is" must not read to that caller as "safe, it stays on the device".
     */
    fun isLocalEngine(processor: String): Boolean =
        when (runtimeOf(processor)) {
            EngineRuntime.LOCAL_FILE, EngineRuntime.ANDROID_LOCAL, EngineRuntime.DEVICE_BUILTIN -> true
            EngineRuntime.CLOUD -> false
            null -> false
        }

    /**
     * The declared [EntryPoint] for an engine, or null when it declares none — a virtual engine, or
     * a schema predating the field.
     */
    fun getEntryPoint(engineKey: String): EntryPoint? = cachedSchema?.engines?.get(engineKey)?.entry

    fun getDefaultWakeWordEngineKey(): String {
        return cachedSchema?.engines?.entries
            ?.firstOrNull { it.value.is_default_wake_word }?.key
            ?: "wake_vosk"
    }

    fun getLanguages(engineKey: String): List<String> {
        if (isMultilingual(engineKey)) return emptyList()
        return getModels(engineKey)
            .mapNotNull { it.langCode }
            .distinct()
            .sorted()
    }

    fun getPrompt(id: String): String? = cachedSchema?.prompts?.get(id)

    /** Where to obtain this engine's credential, if it says. */
    fun declaredApiKeyUrl(engineKey: String): String? =
        cachedSchema?.engines?.get(engineKey)?.api_key_url?.takeIf { it.isNotBlank() }

    /**
     * What it takes to test this engine, or null when it declares nothing to reach.
     *
     * The absence of a declaration is how "not testable" is expressed — an on-device engine has no
     * endpoint, and Porcupine needs a key that its SDK validates locally with no URL to call.
     */
    fun probeSpecFor(engineKey: String, credential: String?): com.voxapps.services.ProbeSpec? {
        val config = cachedSchema?.engines?.get(engineKey) ?: return null
        val auth = config.auth
            ?: if (hasCapability(engineKey, "requires_api_key")) {
                com.voxapps.services.AuthDeclaration(
                    style = com.voxapps.services.AuthDeclaration.STYLE_BEARER
                )
            } else null
        return com.voxapps.services.ProbeSpec.from(
            id = engineKey,
            endpoint = config.endpoint,
            probeUrl = config.probe_url,
            auth = auth?.probeStyle() ?: com.voxapps.services.ProbeSpec.AuthStyle.None,
            credential = credential
        )
    }

    /**
     * Every engine of [type], said in the vocabulary every service in VoxApps is described with.
     *
     * One entry gathers what [runtimeOf], [hasCapability], [declaredApiKeyUrl],
     * [declaredApiKeyHelpKey] and [probeSpecFor] answer one by one, so a settings screen can ask
     * the entry for what it needs instead of asking this object each question in turn.
     *
     * Declarations only: nothing here consults a stored credential, a downloaded file or this
     * device's capabilities. Those stay live lookups where they are used.
     */
    fun serviceEntries(type: String): List<com.voxapps.services.DeclaredService> =
        getEngineKeysByType(type).map { serviceEntry(it) }

    /** As [serviceEntries], for a single engine key. */
    fun serviceEntry(engineKey: String): com.voxapps.services.DeclaredService {
        val config = cachedSchema?.engines?.get(engineKey)
        return com.voxapps.services.DeclaredService(
            id = engineKey,
            fallbackLabel = config?.engine_label ?: engineKey,
            labelKey = config?.label_key?.takeIf { it.isNotBlank() },
            runtime = com.voxapps.services.ServiceRuntime.fromKey(runtimeOf(engineKey)?.key)
                ?: com.voxapps.services.ServiceRuntime.BUILTIN,
            requiresCredential = hasCapability(engineKey, "requires_api_key"),
            apiKeyUrl = declaredApiKeyUrl(engineKey),
            helpTextKey = declaredApiKeyHelpKey(engineKey),
            // What the schema says this engine has, not what is on disk right now — an engine with
            // a model list that nothing has downloaded yet still has one.
            hasDownloadableModels = config?.models?.isNotEmpty() == true,
            probe = { credential -> probeSpecFor(engineKey, credential) }
        )
    }

    /** The translations key for this engine's "how to get a key" sentence, if it declares one. */
    fun declaredApiKeyHelpKey(engineKey: String): String? =
        cachedSchema?.engines?.get(engineKey)?.api_key_help_key?.takeIf { it.isNotBlank() }

    /** The prompt this engine asks for by name, if any — see
     *  [com.voxapps.commander.domain.intent.interpreter.PromptProvider]. */
    fun declaredPromptId(engineKey: String): String? =
        cachedSchema?.engines?.get(engineKey)?.prompt_id?.takeIf { it.isNotBlank() }

    fun getModelMapNow(): Map<String, List<AppModel>> {
        return _modelMap.value
    }

    /**
     * Resolves the final download URL.
     */
    fun resolveUrl(item: AppModel, repo: SettingsRepository): String {
        if (item.url.startsWith("http")) return item.url
        val baseUrl = repo.getSettingsSnapshot().modelRepoBaseUrl
        return if (baseUrl.contains("github.com")) {
            val cleanBase = baseUrl.removeSuffix("/")
            "$cleanBase/releases/download/${item.url}"
        } else {
            val cleanBase = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            val cleanPath = if (item.url.startsWith("/")) item.url.substring(1) else item.url
            "$cleanBase$cleanPath"
        }
    }
}
