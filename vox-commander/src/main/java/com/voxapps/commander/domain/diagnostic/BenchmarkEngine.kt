package com.voxapps.commander.domain.diagnostic

import android.content.Context
import com.voxapps.commander.data.local.dao.FastMapDao
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.domain.engine.google.GoogleSttEngine
import com.voxapps.commander.domain.engine.vosk.VoskSttEngine
import com.voxapps.commander.domain.engine.whisper.WhisperCppSttEngine
import com.voxapps.commander.data.remote.RemoteModelRegistry
import com.voxapps.commander.data.remote.ModelDownloader
import com.voxapps.commander.domain.intent.interpreter.LocalLlmInterpreter
import com.voxapps.commander.domain.intent.interpreter.OpenAiInterpreter
import com.voxapps.commander.domain.intent.model.NluIntent
import com.voxapps.commander.domain.model.AppModel
import com.voxapps.commander.domain.engine.whisper.WhisperSttEngine
import com.voxapps.commander.state.AppStateManager
import com.voxapps.commander.state.BenchmarkResult
import com.voxapps.commander.state.VoiceState
import com.voxapps.logging.Logger
import com.voxapps.commander.utils.Strings
import com.whispercpp.whisper.WhisperLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Isolated Benchmark Engine to avoid cluttering production VoiceManager.
 */
class BenchmarkEngine(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val appStateManager: AppStateManager,
    private val modelDownloader: ModelDownloader,
    private val fastMapDao: FastMapDao,
    private val localLlmEngine: com.voxapps.commander.domain.intent.interpreter.LocalLlmEngine? = null
) {
    companion object {
        private const val TAG = "BenchmarkEngine"
        private const val DUMMY_AUDIO_DURATION_MS = 5000L
        private val SAMPLE_RATE = com.voxapps.audio.VOICE_SAMPLE_RATE_HZ

        // Standardized test command for intent engines — exercises audio category with artist/track extraction
        private const val INTENT_TEST_COMMAND = "play bohemian rhapsody by queen on youtube"
        private const val INTENT_TEST_EXPECTED_CATEGORY = "audio"
        private const val INTENT_TEST_EXPECTED_ACTION = "audio_youtube"
    }

    suspend fun runFullBenchmark() = withContext(Dispatchers.Default) {
        appStateManager.setVoiceState(VoiceState.BENCHMARKING)
        appStateManager.clearBenchmarkResults()

        // Dummy audio: silence, DUMMY_AUDIO_DURATION_MS long. A local model is loaded ahead of the
        // clock, so what is timed is the transcription.
        val dummyAudio = ByteArray(SAMPLE_RATE * 2 * (DUMMY_AUDIO_DURATION_MS / 1000).toInt()) { 0 }

        val diagInfo = StringBuilder()
        val snapshot = settingsRepo.getSettingsSnapshot()

        // --- 1. HARDWARE INFO ---
        diagInfo.append("--- HARDWARE CAPABILITIES ---\n")
        // getSystemInfo() is a native method, so the Whisper libraries have to be loaded before it
        // is reached. They are loaded together with a Whisper model, so with another voice engine
        // selected they may not be in this process yet, and a call without them throws an
        // UnsatisfiedLinkError that nothing on the way up to the settings button catches.
        val whisperLibDir = com.voxapps.commander.data.remote.WhisperEngineManager.libDir(context).absolutePath
        diagInfo.append(
            if (WhisperLib.load(whisperLibDir)) WhisperLib.getSystemInfo()
            else "Whisper engine not installed — enable it in Advanced settings for hardware details"
        )
        diagInfo.append("\n")

        // --- 2. WHISPER GPU STATUS ---
        diagInfo.append("--- WHISPER VULKAN COMPATIBILITY ---\n")
        if (snapshot.whisperGpuIncompatible) {
            diagInfo.append("Status: INCOMPATIBLE (GPU crashes during Whisper inference)\n")
        } else if (snapshot.whisperGpuRuntimeVerified) {
            diagInfo.append("Status: VERIFIED (GPU inference tested successfully)\n")
        } else if (snapshot.whisperGpuProbeDone) {
            diagInfo.append("Status: COMPATIBLE (probe passed, inference not yet verified)\n")
        } else {
            diagInfo.append("Status: UNKNOWN (probe not yet run)\n")
        }
        diagInfo.append("\n")

        // --- 3. WHISPER STT BENCHMARKS (CPU + GPU per downloaded model) ---
        // Skip if Whisper engine is not enabled
        if (snapshot.isWhisperSystemEnabled) {
            val whisperKey = com.voxapps.commander.domain.engine.whisper.WhisperCppSttEngine.ENGINE_KEY
            val downloadedWhisperModels = RemoteModelRegistry.getModels(whisperKey).filter {
                snapshot.isModelDownloaded(it.id)
            }

            if (downloadedWhisperModels.isNotEmpty()) {
                diagInfo.append("--- WHISPER MODELS DETECTED ---\n")
                downloadedWhisperModels.forEach {
                    diagInfo.append("ID: ${it.id} | Size: ${it.sizeDescription} | Label: ${it.label}\n")
                }
                diagInfo.append("\n")
            }

            for (model in downloadedWhisperModels) {
                runSingleWhisperBenchmark(model, forceGpu = false, dummyAudio)
                if (settingsRepo.getSettingsSnapshot().whisperGpuIncompatible) {
                    appStateManager.updateBenchmarkResult(BenchmarkResult(
                        engine = "Whisper GPU",
                        model = model.label,
                        inferenceTimeMs = 0,
                        rtf = 0f,
                        isSuccess = false,
                        error = "Skipped (Hardware Incompatible)"
                    ))
                } else {
                    runSingleWhisperBenchmark(model, forceGpu = true, dummyAudio)
                }
            }
        } else {
            diagInfo.append("--- WHISPER STT: Skipped (engine disabled) ---\n\n")
        }

        // --- 4. VOSK STT BENCHMARKS (all downloaded Vosk models) ---
        val voskKey = com.voxapps.commander.domain.engine.vosk.VoskSttEngine.ENGINE_KEY
        val downloadedVoskModels = RemoteModelRegistry.getModels(voskKey).filter {
            snapshot.isModelDownloaded(it.id)
        }

        if (downloadedVoskModels.isNotEmpty()) {
            diagInfo.append("--- VOSK MODELS DETECTED ---\n")
            downloadedVoskModels.forEach {
                diagInfo.append("ID: ${it.id} | Label: ${it.label} | Lang: ${it.langCode ?: "multi"}\n")
            }
            diagInfo.append("Backend: Kaldi-based (libvosk.so)\n\n")

            for (model in downloadedVoskModels) {
                val langCode = model.langCode ?: snapshot.modelFilterLang
                runVoskBenchmark(model.id, model.label, langCode, dummyAudio)
            }
        }

        // --- 5. WHISPER API STT BENCHMARK ---
        val apiKey = settingsRepo.getCredentialsSnapshot().forEngine(WhisperSttEngine.ENGINE_KEY)
        if (!apiKey.isNullOrBlank()) {
            diagInfo.append("--- CLOUD CONNECTIVITY ---\n")
            diagInfo.append("Whisper API: Active (Endpoint: OpenAI)\n")
            diagInfo.append("Key Masked: ${apiKey.take(4)}...${apiKey.takeLast(4)}\n\n")
            runApiBenchmark(apiKey, dummyAudio)
        }

        // --- 6. GOOGLE STT (Initialization-only — intent-based, no direct API) ---
        runGoogleBenchmark()

        // --- 7. LOCAL LLM INTENT BENCHMARK ---
        // Reuse the shared interpreter from AppContainer to avoid a native crash — two separate
        // engine instances loading the same model concurrently is the exact hazard each
        // interpreter's Mutex exists to prevent (see their own doc comments). Which interpreter
        // that is follows the selected engine's backend.
        diagInfo.append("--- LOCAL LLM DIAGNOSTICS ---\n")
        if (localLlmEngine != null) {
            val activeModelId = snapshot.activeIntentModelId
            // The interpreter resolves its model file with the *active processor's* key, so this
            // only measures anything when that processor is actually a local LLM. With a cloud
            // processor selected the path is built from an engine that has no extension, the load
            // fails, and the timing reported would be of nothing at all.
            val processorIsLocalLlm = RemoteModelRegistry.isLlmEngine(snapshot.aiProcessor)
            if (activeModelId != null && processorIsLocalLlm) {
                // activeModelId alone doesn't say which local-LLM-capable engine it belongs to —
                // search every local-LLM engine's model list rather than assuming the first one.
                val activeModel = RemoteModelRegistry.getLlmEngineKeys()
                    .asSequence()
                    .flatMap { RemoteModelRegistry.getModels(it).asSequence() }
                    .find { it.id == activeModelId }
                val modelLabel = activeModel?.label ?: activeModelId
                diagInfo.append("Model: $activeModelId | Label: $modelLabel (active)\n")
                runLocalLlmBenchmark(modelLabel, localLlmEngine, snapshot.llamaGpuIncompatible, diagInfo)
            } else if (!processorIsLocalLlm) {
                diagInfo.append("NLU Model: skipped — active processor '${snapshot.aiProcessor}' is not a local LLM\n")
            } else {
                diagInfo.append("NLU Model: No active model selected\n")
            }
        } else {
            diagInfo.append("NLU Model: Interpreter not available\n")
        }
        diagInfo.append("\n")

        // --- 8. OPENAI INTENT BENCHMARK (Cloud) ---
        if (!apiKey.isNullOrBlank() && snapshot.cloudIntelligenceEnabled) {
            diagInfo.append("--- OPENAI INTENT ENGINE ---\n")
            runOpenAiIntentBenchmark()
            diagInfo.append("\n")
        }

        appStateManager.setSystemInfo(diagInfo.toString())
        appStateManager.setVoiceState(VoiceState.IDLE)
    }

    private suspend fun runSingleWhisperBenchmark(model: AppModel, forceGpu: Boolean, audioData: ByteArray) {
        val label = if (forceGpu) "Whisper GPU" else "Whisper NEON"
        try {
            val engine = WhisperCppSttEngine(context, settingsRepo, gpuOverride = forceGpu)
            val spec = com.voxapps.commander.domain.engine.EngineSpecs.build(
                context, settingsRepo, engine.engineKey, model.id, settingsRepo.getSettingsSnapshot().voiceLanguage
            )
            if (spec == null || !engine.load(spec)) {
                appStateManager.updateBenchmarkResult(BenchmarkResult(label, model.label, 0, 0f, false, "model not loadable"))
                return
            }
            val start = System.currentTimeMillis()
            engine.transcribe(audioData)
            val end = System.currentTimeMillis()
            appStateManager.updateBenchmarkResult(BenchmarkResult(label, model.label, end - start, (end - start).toFloat() / 5000f, true))
            engine.release()
        } catch (e: Exception) {
            appStateManager.updateBenchmarkResult(BenchmarkResult(label, model.label, 0, 0f, false, e.message))
        }
    }

    private suspend fun runVoskBenchmark(modelId: String, modelLabel: String, langCode: String, audioData: ByteArray) {
        try {
            val engine = VoskSttEngine(context)
            // This engine does not load itself on first use, so the benchmark must load the model
            // it means to measure — and it measures *this* model, not whichever one is selected.
            val spec = com.voxapps.commander.domain.engine.EngineSpecs.build(
                context, settingsRepo, engine.engineKey, modelId, langCode, langCode
            )
            if (spec == null || !engine.load(spec)) {
                appStateManager.updateBenchmarkResult(BenchmarkResult("Vosk", "$modelLabel ($langCode)", 0, 0f, false, "model not loadable"))
                return
            }
            val start = System.currentTimeMillis()
            engine.transcribe(audioData)
            val end = System.currentTimeMillis()
            val elapsed = end - start
            appStateManager.updateBenchmarkResult(BenchmarkResult("Vosk", "$modelLabel ($langCode)", elapsed, elapsed.toFloat() / DUMMY_AUDIO_DURATION_MS, true))
            engine.release()
        } catch (e: Exception) {
            appStateManager.updateBenchmarkResult(BenchmarkResult("Vosk", "$modelLabel ($langCode)", 0, 0f, false, e.message))
        }
    }

    private suspend fun runGoogleBenchmark() {
        try {
            val start = System.currentTimeMillis()
            val engine = GoogleSttEngine(context, settingsRepo)
            val end = System.currentTimeMillis()
            val available = engine.isAvailable
            engine.release()
            appStateManager.updateBenchmarkResult(BenchmarkResult(
                "Google STT",
                "Intent-based",
                end - start,
                0f,
                available,
                if (available) null else "SpeechRecognizer not available"
            ))
        } catch (e: Exception) {
            appStateManager.updateBenchmarkResult(BenchmarkResult("Google STT", "Intent-based", 0, 0f, false, e.message))
        }
    }

    private suspend fun runApiBenchmark(apiKey: String, audioData: ByteArray) {
        try {
            val engine = WhisperSttEngine(apiKey, settingsRepo)
            val start = System.currentTimeMillis()
            engine.transcribe(audioData)
            val end = System.currentTimeMillis()
            val elapsed = end - start
            appStateManager.updateBenchmarkResult(BenchmarkResult("Whisper API", "Cloud", elapsed, elapsed.toFloat() / DUMMY_AUDIO_DURATION_MS, true))
            engine.release()
        } catch (e: Exception) {
            appStateManager.updateBenchmarkResult(BenchmarkResult("Whisper API", "Cloud", 0, 0f, false, e.message))
        }
    }

    /**
     * With llama.cpp: both backends, two cases each. The CPU cases always run, the GPU cases unless
     * the device is already ruled out (then a symmetric "Skipped" row, like whisper's). Everything
     * goes through the one shared interpreter (its mutex the sole serializer), never a second
     * instance loading the same multi-GB model. The prompt-eval / decode split — where the backends
     * differ most — is written to the detailed report; the table row carries the total.
     *
     * The CPU/GPU pair and its per-stage token timings come from llama.cpp's own instrumentation,
     * so an engine on another backend is measured the only way it can be: one CPU row per case,
     * timed end to end. Reporting a GPU row it has no path for would be an invented measurement.
     */
    private suspend fun runLocalLlmBenchmark(
        modelLabel: String,
        engine: com.voxapps.commander.domain.intent.interpreter.LocalLlmEngine,
        gpuIncompatible: Boolean,
        diagInfo: StringBuilder
    ) {
        val interpreter = engine as? LocalLlmInterpreter
        if (interpreter == null) {
            runPlainLocalLlmBenchmark(modelLabel, engine, diagInfo)
            return
        }
        // The interactive NLU command, then a receipt-scale raw prompt — the heaviest thing the
        // engine actually parses (Vision stitches multi-photo OCR into thousands of tokens), and
        // the case that makes or breaks the 3B on this hardware.
        val cases = listOf(
            Triple("NLU", INTENT_TEST_COMMAND, false),
            Triple("Receipt", syntheticReceiptPrompt(), true)
        )
        for (gpu in listOf(false, true)) {
            val backend = if (gpu) "GPU" else "CPU"
            if (gpu && gpuIncompatible) {
                appStateManager.updateBenchmarkResult(BenchmarkResult(
                    engine = "Local LLM ($backend)", model = modelLabel,
                    inferenceTimeMs = 0, rtf = 0f, isSuccess = false,
                    error = "Skipped (Hardware Incompatible)"
                ))
                continue
            }
            for ((caseName, prompt, raw) in cases) {
                try {
                    val run = interpreter.runForBenchmark(prompt, forceGpu = gpu, raw = raw)
                    if (run == null) {
                        appStateManager.updateBenchmarkResult(BenchmarkResult(
                            engine = "Local LLM ($backend/$caseName)", model = modelLabel,
                            inferenceTimeMs = 0, rtf = 0f, isSuccess = false,
                            error = "no result (busy/timeout)"
                        ))
                        continue
                    }
                    val ok = if (raw) !run.text.isNullOrBlank() else validateIntentPayload(run.intent).isSuccess
                    val prefillTps = if (run.promptEvalMs > 0) run.promptTokens * 1000f / run.promptEvalMs else 0f
                    val decodeTps = if (run.decodeMs > 0) run.decodeTokens * 1000f / run.decodeMs else 0f
                    diagInfo.append(
                        "LLM $backend/$caseName: total=${run.totalMs}ms " +
                            "prefill=${run.promptTokens}tok/${run.promptEvalMs}ms (${"%.1f".format(prefillTps)} tok/s) " +
                            "decode=${run.decodeTokens}tok/${run.decodeMs}ms (${"%.1f".format(decodeTps)} tok/s)\n"
                    )
                    appStateManager.updateBenchmarkResult(BenchmarkResult(
                        engine = "Local LLM ($backend/$caseName)", model = modelLabel,
                        inferenceTimeMs = run.totalMs, rtf = prefillTps,
                        isSuccess = ok, error = if (ok) null else "invalid/empty output"
                    ))
                } catch (e: Exception) {
                    appStateManager.updateBenchmarkResult(BenchmarkResult(
                        engine = "Local LLM ($backend/$caseName)", model = modelLabel,
                        inferenceTimeMs = 0, rtf = 0f, isSuccess = false, error = e.message
                    ))
                }
            }
        }
    }

    /**
     * The same two cases against an engine that exposes no per-stage instrumentation: wall-clock
     * only, CPU only. Success is the same question — did the NLU case produce a valid intent, did
     * the receipt case produce any text at all.
     */
    private suspend fun runPlainLocalLlmBenchmark(
        modelLabel: String,
        engine: com.voxapps.commander.domain.intent.interpreter.LocalLlmEngine,
        diagInfo: StringBuilder
    ) {
        val cases = listOf(
            Triple("NLU", INTENT_TEST_COMMAND, false),
            Triple("Receipt", syntheticReceiptPrompt(), true)
        )
        for ((caseName, prompt, raw) in cases) {
            try {
                val started = System.currentTimeMillis()
                val ok = if (raw) {
                    !engine.rawPrompt(prompt).isNullOrBlank()
                } else {
                    validateIntentPayload(engine.processCommand(prompt)).isSuccess
                }
                val elapsed = System.currentTimeMillis() - started
                diagInfo.append("LLM CPU/$caseName: total=${elapsed}ms\n")
                appStateManager.updateBenchmarkResult(BenchmarkResult(
                    engine = "Local LLM (CPU/$caseName)", model = modelLabel,
                    inferenceTimeMs = elapsed, rtf = 0f,
                    isSuccess = ok, error = if (ok) null else "invalid/empty output"
                ))
            } catch (e: Exception) {
                appStateManager.updateBenchmarkResult(BenchmarkResult(
                    engine = "Local LLM (CPU/$caseName)", model = modelLabel,
                    inferenceTimeMs = 0, rtf = 0f, isSuccess = false, error = e.message
                ))
            }
        }
    }

    /** ~1500 tokens of receipt-shaped lines — a stand-in for a stitched multi-photo Vision OCR,
     *  the largest raw prompt the engine sees in production. */
    private fun syntheticReceiptPrompt(): String {
        val header = "Parse this receipt into structured JSON.\nSTORE: MEGA MART #4471\nDATE: 2026-08-12\n"
        val line = StringBuilder(header)
        var i = 1
        // ~40 items keeps it in the low-thousands of tokens without risking the 4096 context ceiling.
        while (i <= 40) {
            line.append("ITEM $i  Product name ${'A' + (i % 26)} large  QTY 1  UNIT 3.4$i  TOTAL 3.4$i\n")
            i++
        }
        line.append("SUBTOTAL 137.55\nVAT 19% 26.13\nTOTAL 163.68\nCARD **** 1234 APPROVED\n")
        return line.toString()
    }

    private suspend fun runOpenAiIntentBenchmark() {
        try {
            val engine = OpenAiInterpreter(context, settingsRepo, fastMapDao)
            val start = System.currentTimeMillis()
            val result = engine.processCommand(INTENT_TEST_COMMAND)
            val end = System.currentTimeMillis()
            val elapsed = end - start

            val validation = validateIntentPayload(result)
            appStateManager.updateBenchmarkResult(BenchmarkResult(
                engine = "OpenAI Intent",
                model = Strings.Models.GPT_4O_MINI,
                inferenceTimeMs = elapsed,
                rtf = 0f,
                isSuccess = validation.isSuccess,
                error = validation.error
            ))
        } catch (e: Exception) {
            appStateManager.updateBenchmarkResult(BenchmarkResult(
                engine = "OpenAI Intent",
                model = Strings.Models.GPT_4O_MINI,
                inferenceTimeMs = 0,
                rtf = 0f,
                isSuccess = false,
                error = e.message
            ))
        }
    }

    private data class IntentValidation(val isSuccess: Boolean, val error: String?)

    private fun validateIntentPayload(payload: NluIntent?): IntentValidation {
        if (payload == null) {
            return IntentValidation(false, "Returned null (no JSON generated)")
        }
        if (payload.domain.isBlank()) {
            return IntentValidation(false, "domain is blank")
        }
        if (payload.action.isBlank()) {
            return IntentValidation(false, "action is blank")
        }
        // Check if domain/action match expected values for the test command
        if (payload.domain != INTENT_TEST_EXPECTED_CATEGORY) {
            return IntentValidation(false, "domain='${payload.domain}' (expected '$INTENT_TEST_EXPECTED_CATEGORY')")
        }
        if (payload.action != "play") {
            return IntentValidation(false, "action='${payload.action}' (expected 'play')")
        }
        return IntentValidation(true, null)
    }
}
