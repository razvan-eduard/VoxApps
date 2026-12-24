package com.voxapps.commander.domain.engine

/**
 * What a speech-to-text engine does. What it *is* — key, state, load/unload/release — comes from
 * [VoxEngine], and the mechanics of living come from [BaseVoxEngine].
 *
 * There is one hook for giving the model back, [BaseVoxEngine.onUnload], and the base decides when
 * it runs: on an unload, on a release and before another model loads.
 */
interface SttEngine : VoxEngine {

    /**
     * Transcribes audio data to text.
     *
     * [langCode] is null for auto-detection. Engines that cannot be told a language ignore it, so a
     * caller passes it without asking which engine it holds.
     */
    suspend fun transcribe(audio: ByteArray, langCode: String? = null): String

    /**
     * Processes a chunk of audio and returns a partial transcription if available.
     */
    suspend fun processChunk(audio: ByteArray): String? = null
}
