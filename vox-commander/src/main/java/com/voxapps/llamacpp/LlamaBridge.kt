package com.voxapps.llamacpp

/**
 * The native llama.cpp surface, one JVM round-trip per operation. An interface so the interpreter
 * can be unit-tested against a fake without native libraries on the test JVM.
 *
 * NOT thread-safe: the caller serializes every call touching a handle (LocalLlmInterpreter does so
 * with its Mutex), with two exceptions. [cancel] only raises an atomic and may come
 * from any thread, before, during or after the [complete] it is meant for. [freeModel] may come
 * while a [complete] runs: it ends that call and waits for it. It waits for nothing else, and a
 * freed handle is not recognised as one, so the caller must ensure that no other call, [cancel]
 * included, is using the handle or still to come when it frees it.
 */
interface LlamaBridge {

    /** Loads the model and creates its context. Returns an opaque handle; throws on failure.
     *  [nGpuLayers]: 0 runs entirely on the CPU; negative offloads every layer to the GPU
     *  (OpenCL, compiled into the same library). The caller owns the compatibility verdict —
     *  this is mechanism, not policy. */
    fun loadModel(path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int = 0): Long

    /** Frees the context and model behind [handle]. The handle is dead afterwards. */
    fun freeModel(handle: Long)

    /**
     * Converts a JSON-Schema string to GBNF via llama.cpp's own converter. Throws on a schema the
     * converter cannot express — never returns an empty grammar, so a silent fall-through to
     * unconstrained sampling is not representable.
     */
    fun jsonSchemaToGrammar(schemaJson: String): String

    /**
     * Runs one chat-templated completion (system + user), sampling under [grammarGbnf] when
     * non-empty. Returns the generated text, or null when [cancel] or [freeModel] ended the call.
     * Throws on real failures.
     *
     * The system prompt's KV prefix is reused across calls (longest-common-prefix), per [slot]:
     * a repeated system prompt costs one decode of the user tail rather than a full re-prefill.
     * Slots exist because the two kinds of caller share no prompt prefix — in one sequence each
     * would evict the other's resident prompt on every alternation. Both slots take their room
     * from the one context, so a call that does not fit beside the other slot's tokens evicts them.
     *
     * [call] is the id a [cancel] names to end this completion and no other. Ids have to rise from
     * one completion on a handle to the next. A caller that never cancels leaves the default.
     */
    fun complete(
        handle: Long,
        systemPrompt: String,
        userText: String,
        grammarGbnf: String,
        maxTokens: Int,
        temperature: Float,
        slot: Int = SLOT_NLU,
        call: Long = CALL_NEVER_CANCELLED
    ): String?

    /** Ends the [complete] that carries the id [call], from any thread. It is observed between
     *  tokens and, on the CPU, mid-graph; with the layers on the GPU the batch being decoded, up to
     *  a whole prompt, finishes first. A completion that has not started yet returns null as soon as
     *  it does, and one that has already ended is left alone, as is every one with a higher id. */
    fun cancel(handle: Long, call: Long)

    /** Drops every token resident in the context's memory. */
    fun clearMemory(handle: Long)

    /** Tokens currently resident in the context — the testability seam for KV-clear assertions. */
    fun contextTokenCount(handle: Long): Int

    /**
     * `[freeBytes, totalBytes]` for the GPU ggml would offload to, or null when the build sees no
     * GPU device. Separate from the compatibility probe by design: the probe answers whether GPU
     * inference works at all here, this answers whether a given model has room. On a unified-memory
     * phone GPU the number is advisory — a share of system RAM, not a reservation — so it can rule
     * a model out, but does not guarantee that one fits.
     */
    fun gpuMemory(): LongArray?

    /** `[promptEvalMs, promptTokens, decodeMs, decodedTokens]` for the most recent [complete] on
     *  [handle], or null when [handle] is 0 or being freed — prefill and decode speed reported
     *  separately, which is what the benchmark page needs (prefill is where backends differ
     *  most). */
    fun lastTimings(handle: Long): LongArray?

    companion object {
        /** KV slot for grammar-constrained NLU completions — the stable system-prompt prefix. */
        const val SLOT_NLU = 0
        /** KV slot for free-text raw-prompt completions (satellite LLM hooks). */
        const val SLOT_RAW = 1
        /** The id of a completion no [cancel] is meant for: above every id a caller counts up to. */
        const val CALL_NEVER_CANCELLED = Long.MAX_VALUE
    }
}

/** The real JNI binding. [LibLlama.load] must have succeeded before any call. */
object LlamaBridgeImpl : LlamaBridge {

    override fun loadModel(path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int): Long =
        nativeLoadModel(path, nCtx, nThreads, nGpuLayers)

    override fun freeModel(handle: Long) = nativeFreeModel(handle)

    override fun jsonSchemaToGrammar(schemaJson: String): String {
        val grammar = nativeJsonSchemaToGrammar(schemaJson)
        check(grammar.isNotBlank()) { "schema converted to a blank grammar" }
        return grammar
    }

    override fun complete(
        handle: Long,
        systemPrompt: String,
        userText: String,
        grammarGbnf: String,
        maxTokens: Int,
        temperature: Float,
        slot: Int,
        call: Long
    ): String? =
        nativeComplete(handle, systemPrompt, userText, grammarGbnf, maxTokens, temperature, slot, call)

    override fun cancel(handle: Long, call: Long) = nativeCancel(handle, call)

    override fun clearMemory(handle: Long) = nativeClearMemory(handle)

    override fun contextTokenCount(handle: Long): Int = nativeContextTokenCount(handle)

    override fun lastTimings(handle: Long): LongArray? = nativeLastTimings(handle)

    override fun gpuMemory(): LongArray? = nativeGpuMemory()

    private external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int, nGpuLayers: Int): Long
    private external fun nativeFreeModel(handle: Long)
    private external fun nativeJsonSchemaToGrammar(schemaJson: String): String
    private external fun nativeComplete(
        handle: Long,
        systemPrompt: String,
        userText: String,
        grammarGbnf: String,
        maxTokens: Int,
        temperature: Float,
        slot: Int,
        call: Long
    ): String?
    private external fun nativeCancel(handle: Long, call: Long)
    private external fun nativeClearMemory(handle: Long)
    private external fun nativeContextTokenCount(handle: Long): Int
    private external fun nativeLastTimings(handle: Long): LongArray?
    private external fun nativeGpuMemory(): LongArray?
}
