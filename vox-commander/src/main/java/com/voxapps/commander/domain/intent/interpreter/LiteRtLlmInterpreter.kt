package com.voxapps.commander.domain.intent.interpreter

import android.content.Context
import com.voxapps.logging.Logger
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.voxapps.commander.data.local.dao.FastMapDao
import com.voxapps.commander.domain.intent.model.FastMapRule
import com.voxapps.commander.domain.intent.model.NluIntent
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.data.remote.ModelDownloader
import com.voxapps.commander.domain.engine.EngineSelection
import com.voxapps.commander.domain.intent.taxonomy.IntentTaxonomy
import com.voxapps.commander.utils.Strings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Generous — first-ever load of a multi-GB on-device model can genuinely take a while — and not a
 *  normal-path budget. The answer to a command is dropped when it comes later than this, and the
 *  command counts as a miss. A preload and a raw prompt do not suspend under it, so it does nothing
 *  for them. It cannot cut a stuck model short either: the LiteRT-LM calls under it block, and
 *  nothing cancels them, so one that hangs keeps [LiteRtLlmInterpreter.mutex] from every later
 *  request. */
private const val LITERT_TIMEOUT_MS = 90_000L

/**
 * Constrains generation to exactly this shape via LiteRT-LM's LLGuidance-backed constrained
 * decoding ([ResponseFormat.json]): the grammar can't emit tokens outside this shape, so the model
 * can't go on into a second object after the first, and `additionalProperties: false` means it
 * can't wander into extra keys once the declared ones are satisfied. A reply that uses up the token
 * budget ends mid-object all the same, see `maxNumTokens` below.
 *
 * Only `domain`/`action` are `required` — [NluIntentParser] copes with a missing field through its
 * `getSafeString`/`getSafeStringList` fallbacks. `action_verb` is the exception: the parser knows
 * this shape by that key, and reads an object without it as the legacy shape, which has no
 * logical_subject, modifiers or context_words.
 *
 * [domains]/[actions] enum-constrain those two fields to the taxonomy's actual valid values. An
 * unconstrained model can answer a weather query with `domain="weather"`, which isn't a real domain
 * at all (`search` is; `weather` is only a *category* within it — see `SearchProviderRegistry`), so
 * `SearchIntentHandler.canHandle` (which only matches `domain == "search"`) would turn it down.
 * Deliberately the *full* taxonomy list here, not the per-utterance token-scoped subset
 * [PromptProvider.relevantDomains] computes for the prompt — narrowing the legal domain *values* to
 * whatever happened to fit this utterance's app-list budget would risk the opposite failure
 * (forcing a wrong domain when the right one was merely scoped out of the prompt, not actually
 * irrelevant).
 */
private fun buildNluResponseSchema(domains: List<String>, actions: List<String>): String =
    JSONObject().apply {
        put(
            "properties",
            JSONObject().apply {
                put("action_verb", JSONObject().put("type", "string"))
                put("logical_subject", JSONObject().put("type", JSONArray(listOf("string", "null"))))
                put("modifiers", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                put("context_words", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                put("domain", JSONObject().put("type", "string").put("enum", JSONArray(domains)))
                put("action", JSONObject().put("type", "string").put("enum", JSONArray(actions)))
                put("targetApp", JSONObject().put("type", JSONArray(listOf("string", "null"))))
                put("category", JSONObject().put("type", JSONArray(listOf("string", "null"))))
                put("media_type", JSONObject().put("type", JSONArray(listOf("string", "null"))))
                put("confidence", JSONObject().put("type", "number"))
            }
        )
        put("type", "object")
        put("required", JSONArray(listOf("domain", "action")))
        put("additionalProperties", false)
    }.toString()

/**
 * On-device LLM interpretation through LiteRT-LM, serving every engine key whose schema entry
 * declares `backend: "litertlm"` — `.task` and `.litertlm` model containers alike (the SDK sniffs
 * the container, so both load through the same [EngineConfig]). Model path resolved dynamically
 * from models.json via [ModelDownloader].
 *
 * The SDK is Google-built and its engines are declared `google_service` in the schema, so they
 * stand behind the Google on-device consent toggle. That gate is at the selection: the picker will
 * not offer a gated engine, and turning the toggle off clears one that is selected. Neither this
 * class nor `AiEngineResolver` asks for the consent again.
 *
 * [peers] are the other on-device LLM engines. Loading a second multi-GB model while one is already
 * resident is what the eviction before each load avoids; a peer that is mid-request declines to be
 * released, and this engine then loads its model beside the peer's.
 */
class LiteRtLlmInterpreter(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val modelDownloader: ModelDownloader,
    private val fastMapDao: FastMapDao,
    private val peers: () -> List<LocalLlmEngine> = { emptyList() }
) : LocalLlmEngine {

    private val TAG = Strings.Tags.LITERT_LLM_INTERPRETER
    override val backendId: String = BACKEND_ID
    private var engine: Engine? = null
    private var baseConversation: Conversation? = null
    private var cachedSystemPromptHash: String? = null
    private var loadedModelId: String? = null
    private var loadedEngineKey: String? = null
    @Volatile private var isProcessing = false

    /** Why the last hook request produced nothing, for the reply a satellite app shows its user. */
    @Volatile override var lastErrorReason: String? = null
        private set

    /** Serializes the calls that load or use [engine]/[baseConversation] — this class is a single
     *  process-wide singleton (see AppContainer), and [setupLlm]'s `if (engine != null) return`
     *  is a check-then-act with no synchronization of its own. Without this, concurrent callers
     *  would each see `engine == null` and each call the native, memory-heavy
     *  `Engine(...).initialize()` — N full copies of the model loading into RAM at once, which can
     *  take the whole process down. [releaseForMemoryPressure] does not take it: it looks at
     *  [isProcessing] and leaves a running request alone. */
    private val mutex = Mutex()

    /**
     * The user's *active* intent selection — what a caller means when it does not say which model
     * it wants. Null when no model is selected at all.
     */
    private fun activeSelection(): EngineSelection? {
        val snapshot = settingsRepo.getSettingsSnapshot()
        val modelId = snapshot.activeIntentModelId ?: return null
        return EngineSelection(snapshot.aiProcessor, modelId)
    }

    /**
     * Loads [selection]'s model, replacing whatever is loaded.
     *
     * Takes the selection as a parameter rather than reading `activeIntentModelId`/`aiProcessor`
     * itself. This class is one process-wide instance, so an intent fallback on this engine reaches
     * the same interpreter as the primary, and a read here would load the *primary's* model —
     * re-running, on the model that has just failed, the inference that has just failed.
     */
    private fun setupLlm(selection: EngineSelection) {
        val modelId = selection.modelId ?: return
        val engineKey = selection.engineKey

        // If model or engine changed, tear down everything and reload
        if (engine != null && (loadedModelId != modelId || loadedEngineKey != engineKey)) {
            Logger.log("LLM model changed ($loadedModelId -> $modelId), reloading", TAG)
            try { baseConversation?.close() } catch (_: Exception) {}
            try { engine?.close() } catch (_: Exception) {}
            engine = null
            baseConversation = null
            cachedSystemPromptHash = null
            loadedModelId = null
            loadedEngineKey = null
        }

        if (engine != null) return

        val modelFile = modelDownloader.resolveLocalFile(modelId, engineKey)
        if (modelFile == null || !modelFile.exists()) {
            Logger.log("LLM model not found for $modelId ($engineKey). Make sure it is downloaded.", TAG)
            return
        }

        // Only the engine about to hold a model in RAM asks the others to let theirs go, and only
        // on the path that actually loads one — a warm engine returns above without disturbing
        // anyone. A peer serving a request refuses, and keeps its model.
        peers().forEach { if (it !== this) it.releaseForMemoryPressure() }

        val modelPath = modelFile.absolutePath
        Logger.log("Loading LLM model: $modelPath", TAG)

        val engineConfig = EngineConfig(
            modelPath = modelPath,
            backend = Backend.CPU(),
            // Total context budget (input + output). Must exceed the NLU system prompt plus user
            // input and the generated response. A budget that the prompt alone overflows fails the
            // call with OUT_OF_RANGE. One that leaves too little room for the output cuts the JSON
            // off mid-object, which NluIntentParser cannot parse, so the command reads as "no
            // intent" although the model has already decided the right domain/action. 4096 is the
            // context that the models of this engine are exported with ("ekv4096"/"4096 ctx" in
            // models.json), unless their label there gives a smaller one, so this goes all the way
            // to what they support.
            maxNumTokens = 4096,
            // Writable directory of the app's own for the engine's cache files, one for all models.
            // Without it they go beside the model file, where ModelDownloader.deleteUnusedModels
            // deletes what it does not know.
            cacheDir = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }.absolutePath
        )

        val instance = try {
            Engine(engineConfig).apply { initialize() }
        } catch (e: Exception) {
            Logger.log("Engine.initialize() failed — model failed to load: ${e.message}", TAG)
            null
        }
        if (instance == null) return
        engine = instance
        loadedModelId = modelId
        loadedEngineKey = engineKey
    }

    /**
     * Warms the engine up front — model load, native `Engine.initialize()`, and the base
     * `Conversation` — so the user's first real command doesn't pay that cost. Safe to call
     * speculatively at app startup, and returns whether the engine ended up ready.
     *
     * A first-ever load of a given model builds its XNNPACK weight cache from scratch (one compile
     * pass per prefill signature the model ships), which is slow; a subsequent load of the SAME
     * model reuses the cache and is fast. Preloading at startup pays that cost once, in the
     * background, instead of on the user's first spoken/typed command.
     *
     * The conversation is built for every domain. A first command whose prompt is scoped to fewer
     * (see [PromptProvider.relevantDomains]) builds its own.
     */
    override suspend fun preload(modelFilterLang: String?): Boolean =
        withContext(Dispatchers.IO) {
            val selection = activeSelection() ?: return@withContext false
            mutex.withLock {
                withTimeoutOrNull(LITERT_TIMEOUT_MS) {
                    setupLlm(selection)
                    val currentEngine = engine ?: return@withTimeoutOrNull false
                    // No spokenText yet (this runs before any command exists) — PromptProvider
                    // falls back to every domain in that case, so there's no FastMap rules to
                    // fetch for keyword-matching purposes; skip that DB read entirely.
                    ensureBaseConversation(currentEngine, selection.engineKey, modelFilterLang) != null
                }
            } ?: false
        }

    /** Builds (or rebuilds, if the system prompt changed) [baseConversation] against [engine] —
     *  shared by [doProcessCommand] and [preload] so both pay/skip the exact same warm-up cost. */
    private fun ensureBaseConversation(
        currentEngine: Engine,
        engineKey: String,
        modelFilterLang: String?,
        spokenText: String = "",
        fastMapRules: List<FastMapRule> = emptyList()
    ): Conversation? {
        val settings = settingsRepo.getSettingsSnapshot()
        val systemPrompt = PromptProvider.getNluSystemPrompt(spokenText, settings, modelFilterLang, settingsRepo, fastMapRules, engineKey)
        val promptHash = sha256(systemPrompt)

        // Invalidate cached conversation if system prompt changed (apps, language, defaults, etc.)
        if (cachedSystemPromptHash != promptHash) {
            if (baseConversation != null) {
                Logger.log("System prompt changed — rebuilding cached conversation", TAG)
                try { baseConversation?.close() } catch (_: Exception) {}
                baseConversation = null
            }
            cachedSystemPromptHash = promptHash
        }

        // Create the base conversation with the system prompt as its system instruction. It serves
        // one command at most: doProcessCommand closes the one it has used.
        if (baseConversation == null) {
            try {
                val conversationConfig = ConversationConfig(
                    systemInstruction = Contents.of(systemPrompt),
                    samplerConfig = SamplerConfig(topK = 40, topP = 1.0, temperature = 0.1),
                    // Required for the responseFormat passed to sendMessage() below to take effect
                    // at all: without it each sendMessage() that passes one throws, which reads as
                    // "no intent".
                    enableResponseFormat = true
                )
                baseConversation = currentEngine.createConversation(conversationConfig)
                Logger.log("Base conversation created with cached system prompt (${systemPrompt.length} chars)", TAG)
            } catch (e: Exception) {
                Logger.log("Failed to create base conversation: ${e.message}", TAG)
            }
        }
        return baseConversation
    }

    /** Runs the user's active intent model — the [AssistantEngine] contract, which says nothing
     *  about which model, so it means "the selected one". */
    override suspend fun processCommand(spokenText: String, modelFilterLang: String?): NluIntent? {
        val selection = activeSelection() ?: return null
        return processCommand(spokenText, modelFilterLang, selection)
    }

    /**
     * Runs [selection]'s model, whether or not it is the active one.
     *
     * A selection that differs from what is loaded costs a full model swap — teardown, load, and on
     * a first-ever load of that model an XNNPACK cache build. That is the price of a fallback to a
     * *different* on-device model and it is paid only when the levels above have already failed.
     */
    override suspend fun processCommand(
        spokenText: String,
        modelFilterLang: String?,
        selection: EngineSelection
    ): NluIntent? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                withTimeoutOrNull(LITERT_TIMEOUT_MS) {
                    val activeRules = fastMapDao.getAllRulesOnce().filter { it.isActive }
                    doProcessCommand(spokenText, modelFilterLang, activeRules, selection)
                }
            }
        }

    private fun doProcessCommand(
        spokenText: String,
        modelFilterLang: String?,
        fastMapRules: List<FastMapRule>,
        selection: EngineSelection
    ): NluIntent? {
        isProcessing = true
        try {
            setupLlm(selection)
            val currentEngine = engine ?: return null

            val userInput = PromptProvider.formatUserInput(spokenText)
            val conversation = ensureBaseConversation(currentEngine, selection.engineKey, modelFilterLang, spokenText, fastMapRules)
            if (conversation == null) {
                // Fallback: no cached conversation, use a one-shot conversation with the system
                // prompt inlined into the same message instead of as a persisted systemInstruction.
                return try {
                    val settings = settingsRepo.getSettingsSnapshot()
                    val systemPrompt = PromptProvider.getNluSystemPrompt(spokenText, settings, modelFilterLang, settingsRepo, fastMapRules, selection.engineKey)
                    val fullPrompt = "$systemPrompt\n$userInput"
                    val domains = (IntentTaxonomy.Domains.ALL + settings.customDomains).distinct()
                    val schema = buildNluResponseSchema(domains, IntentTaxonomy.Actions.ALL)
                    val response = currentEngine.createConversation(ConversationConfig(enableResponseFormat = true)).use {
                        it.sendMessage(fullPrompt, responseFormat = ResponseFormat.json(schema))
                    }
                    NluIntentParser.parse(response.toString())
                } catch (e: Exception) {
                    Logger.log("LLM generation failed (fallback): ${e.message}", TAG)
                    null
                }
            }

            return try {
                val settings = settingsRepo.getSettingsSnapshot()
                val domains = (IntentTaxonomy.Domains.ALL + settings.customDomains).distinct()
                val schema = buildNluResponseSchema(domains, IntentTaxonomy.Actions.ALL)
                val response = conversation.sendMessage(userInput, responseFormat = ResponseFormat.json(schema))
                Logger.log("LLM response: $response", TAG)
                NluIntentParser.parse(response.toString())
            } catch (e: Exception) {
                Logger.log("LLM generation failed: ${e.message}", TAG)
                null
            } finally {
                // Each processCommand() call is an independent, stateless intent-parse, not a
                // multi-turn chat — but Conversation's KV-cache only ever grows, and LiteRT-LM
                // exposes no reset/clone/checkpoint API. The system prompt takes a large part of
                // the model's context, so a Conversation reused across unrelated commands would
                // soon reach the cap, and its replies would come out truncated or empty. So every
                // call closes the one it used and the next builds its own; this repays the system
                // prompt's prefill cost each time, but that's unavoidable without a rewind API, and
                // is far cheaper than the one-time XNNPACK weight-cache compile it does NOT repeat.
                try { baseConversation?.close() } catch (_: Exception) {}
                baseConversation = null
                cachedSystemPromptHash = null
            }
        } finally {
            isProcessing = false
        }
    }

    override suspend fun rawPrompt(promptText: String, imageUri: String?): String? =
        withContext(Dispatchers.IO) {
            val selection = activeSelection()
            if (selection == null) {
                lastErrorReason = "no local model selected"
                return@withContext null
            }
            lastErrorReason = "engine busy — did not finish within ${LITERT_TIMEOUT_MS / 1000}s"
            mutex.withLock {
                withTimeoutOrNull(LITERT_TIMEOUT_MS) { doRawPrompt(promptText, selection) }
                    ?.also { lastErrorReason = null }
            }
        }

    private fun doRawPrompt(promptText: String, selection: EngineSelection): String? {
        // LiteRT-LM on-device models aren't multimodal-capable here today — imageUri is always null
        // here (RemoteModelRegistry.isMultimodal never reports true for a local engine unless it
        // declares "multimodal" in models.json, which none currently do), silently ignored otherwise.
        isProcessing = true
        try {
            setupLlm(selection)
            val currentEngine = engine
            if (currentEngine == null) {
                lastErrorReason = "model not available (not downloaded or failed to load)"
                return null
            }
            // Deliberately does NOT touch baseConversation/cachedSystemPromptHash — those are primed
            // with the NLU system prompt for processCommand()'s per-utterance path. A raw-prompt call
            // has a different "system" framing per task, so it uses a fresh, one-shot conversation
            // with no system instruction rather than corrupting or reusing the NLU conversation
            // cache.
            //
            // No sampler config, no response format and no output-token cap: the whole reply budget
            // is whatever `maxNumTokens` leaves after the prompt. A raw prompt carries its own
            // framing and its own idea of what a well-formed answer is, so constraining it here
            // would fight the caller.
            return try {
                currentEngine.createConversation().use { it.sendMessage(promptText).toString() }
            } catch (e: Exception) {
                Logger.log("LLM rawPrompt generation failed: ${e.message}", TAG)
                lastErrorReason = "generation failed: ${e.message}"
                null
            }
        } finally {
            isProcessing = false
        }
    }

    /**
     * Releases the LLM engine (~500MB+) on system memory pressure while keeping
     * the interpreter alive. setupLlm() will transparently reload it on the next
     * processCommand() call. Skipped if a command is currently being processed.
     */
    override fun releaseForMemoryPressure() {
        if (isProcessing) {
            Logger.log("Skipping LLM release — actively processing", TAG)
            return
        }
        if (engine == null) return
        Logger.log("Releasing LLM engine for memory pressure", TAG)
        try { baseConversation?.close() } catch (_: Exception) {}
        try { engine?.close() } catch (_: Exception) {}
        baseConversation = null
        engine = null
        cachedSystemPromptHash = null
        loadedModelId = null
        loadedEngineKey = null
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(text.toByteArray())
        return hash.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** The `backend` value in models.json that routes an engine key here. */
        const val BACKEND_ID = "litertlm"
    }
}
