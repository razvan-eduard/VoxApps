package com.voxapps.commander.domain.intent.interpreter

/**
 * An on-device LLM interpreter, one implementation for each local backend.
 *
 * The backends have different characteristics, and an engine key the schema marks `local_llm` names
 * the one it runs on through its `backend` field. This interface is what lets the rest of the app
 * hold "the on-device LLM" without naming a backend: [AiEngineResolver] maps a key to the
 * implementation whose [backendId] matches, and callers such as the hook's failure text and the
 * startup warm-up ask here rather than for a concrete class.
 */
interface LocalLlmEngine : SelectableModelEngine {

    /** Matches an engine's `backend` field in models.json; the resolver dispatches on it. */
    val backendId: String

    /**
     * Why the last [rawPrompt] produced nothing, in words a satellite app can show its user. Null
     * when the last one succeeded, or when none has run yet; [processCommand] leaves it alone.
     * Failures on this path are ordinary (no model downloaded, engine busy, generation refused) and
     * a bare "it failed" leaves the user with nothing to act on.
     */
    val lastErrorReason: String?

    /**
     * Loads the selected model and pays its warm-up cost up front, so the user's first command does
     * not. Returns whether the engine ended up ready. Safe to call speculatively at startup, and
     * cheap when the engine is already warm.
     */
    suspend fun preload(modelFilterLang: String? = null): Boolean
}
