package com.voxapps.commander.service

import android.content.Context
import com.rementia.openwakeword.lib.WakeWordEngine
import com.rementia.openwakeword.lib.model.DetectionMode
import com.rementia.openwakeword.lib.model.WakeWordDetection
import com.rementia.openwakeword.lib.model.WakeWordModel
import com.voxapps.commander.data.remote.RemoteModelRegistry
import com.voxapps.commander.state.AppStateManager
import com.voxapps.commander.state.VoiceState
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class OpenWakeWordEngine(
    private val context: Context,
    private val appStateManager: AppStateManager,
    private val onWakeWordDetected: () -> Unit
) : com.voxapps.commander.domain.engine.BaseVoxEngine(), IWakeWordEngine {

    override val engineKey: String = ENGINE_KEY


    private var engine: WakeWordEngine? = null
    private var detectionJob: Job? = null
    /** Volatile because it is written from more than one thread: the service starts and stops the
     *  engine on the main thread, and a detection stops it from an [engineScope] coroutine, through
     *  [onWakeWordDetected]. A start that missed that write would return without listening. */
    @Volatile private var isListening = false
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var listenStartMs = 0L

    companion object {
        private const val TAG = "OpenWakeWordEngine"

        // Priming window after each start(): OpenWakeWord's mel/embedding feature buffers aren't
        // filled yet, so the first inferences emit spurious high scores. Ignoring detections during
        // this window prevents a self-triggering loop (detect → command → re-arm → instant re-detect).
        private const val WARMUP_MS = 1000L // a longer window would drop early valid detections too

        // Music/media playback leaks a broadband AEC residual through far more than TTS's own voice
        // does (platform AEC is speech-band tuned) — require a much higher confidence score before
        // accepting a detection while any app has the music stream active, to cut ghost triggers
        // without lowering sensitivity for genuine speech the rest of the time. User-toggleable
        // (wakeWordMusicDuckEnabled).
        private const val MUSIC_PLAYBACK_MIN_SCORE = 0.85f

        const val ENGINE_KEY = "wake_openwakeword"
    }

    override suspend fun onLoad(spec: com.voxapps.commander.domain.engine.ModelSpec): Boolean = withContext(Dispatchers.IO) {
        val wake = spec as? com.voxapps.commander.domain.engine.ModelSpec.WakeWordModel ?: run {
            Logger.log("Wake word engines need a WakeWordModel spec", TAG)
            return@withContext false
        }
        val modelPath = wake.entryPoint?.absolutePath ?: wake.modelId.orEmpty()
        val wakeWord = wake.keyword

        try {
            engine?.release()
            engine = null

            // modelPath is a model id (e.g. "alexa_v0.1.onnx"), which the loaded models.json need
            // not declare, or, for an import, the absolute path of its file. Blank means the
            // default model.
            val modelId = modelPath.ifBlank { "alexa_v0.1.onnx" }
            val modelName = wakeWord.ifBlank { modelId.removeSuffix(".onnx") }

            // Look up the model in the registry
            val registryModel = RemoteModelRegistry.getModels(ENGINE_KEY).find { it.id == modelId }
            val resolvedPath = if (registryModel != null) {
                // The declared path, relative to the assets (e.g. "openwakeword/alexa_v0.1.onnx")
                registryModel.url
            } else {
                // Fallback: check internal storage for custom model
                val customFile = File(context.filesDir, "openwakeword_models/$modelId")
                if (customFile.exists()) {
                    customFile.absolutePath
                } else {
                    // Fallback: try assets path
                    "openwakeword/$modelId"
                }
            }

            // Map the user's Wake Word Sensitivity setting to the detection threshold
            // (lower threshold = easier trigger = more sensitive). Applied at model
            // construction, so a sensitivity change only takes effect on the model's next load.
            val sensitivity = appStateManager.uiState.value.wakeWordSensitivity
            val threshold = WakeWordSensitivity.openWakeWordThreshold(sensitivity)
            Logger.log("Initializing OpenWakeWord with model: $modelId (resolvedPath=$resolvedPath, sensitivity=$sensitivity, threshold=$threshold)", TAG)

            val models = listOf(
                WakeWordModel(
                    name = modelName,
                    modelPath = resolvedPath,
                    threshold = threshold
                )
            )

            // Same AEC toggle as the Vosk/Porcupine engines — without it, this engine would score
            // raw, un-cancelled mic audio (including the device's own speaker output during
            // TTS/music playback) with no echo cancellation at all, regardless of the user's
            // setting.
            val aecEnabled = appStateManager.uiState.value.wakeWordAecEnabled
            val audioSource = if (aecEnabled) {
                android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                android.media.MediaRecorder.AudioSource.MIC
            }
            Logger.log("OpenWakeWord audio source: ${if (aecEnabled) "VOICE_COMMUNICATION (AEC on)" else "MIC (AEC off)"}", TAG)

            engine = WakeWordEngine(
                context = context,
                models = models,
                detectionMode = DetectionMode.SINGLE_BEST,
                detectionCooldownMs = 2000L,
                scope = engineScope,
                rmsGate = WakeWordSensitivity.openWakeWordRmsGate(sensitivity),
                noiseGateMargin = WakeWordSensitivity.noiseGateMargin(sensitivity),
                audioSource = audioSource
            )

            Logger.log("OpenWakeWord engine initialized successfully", TAG)
            return@withContext true
        } catch (e: Exception) {
            Logger.log("OpenWakeWord init failed: ${e.message}", TAG)
            return@withContext false
        }
    }

    override fun startListening(): Boolean {
        if (isListening) return true
        val eng = engine ?: run {
            Logger.log("OpenWakeWord not initialized", TAG)
            return false
        }

        try {
            if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return false
            }

            isListening = true
            appStateManager.setWakeWordServiceListening(true)
            appStateManager.setVoiceState(VoiceState.LISTENING_WAKEWORD)

            listenStartMs = android.os.SystemClock.elapsedRealtime()
            eng.start()

            // Collect detections from the Flow
            detectionJob = engineScope.launch {
                eng.detections.collect { detection: WakeWordDetection ->
                    val sinceStart = android.os.SystemClock.elapsedRealtime() - listenStartMs
                    if (sinceStart < WARMUP_MS) {
                        // Feature buffers still priming — this is a startup transient, not a real hit.
                        Logger.log("OpenWakeWord warmup: ignoring detection ${detection.model.name} (score=${detection.score}, ${sinceStart}ms after start)", TAG)
                        return@collect
                    }

                    val musicDuckEnabled = appStateManager.uiState.value.wakeWordMusicDuckEnabled
                    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    val isMusicActive = audioManager?.isMusicActive == true
                    
                    if (musicDuckEnabled && isMusicActive && detection.score < MUSIC_PLAYBACK_MIN_SCORE) {
                        Logger.log("OpenWakeWord: IGNORED detection during music playback " +
                            "(score=${detection.score} < $MUSIC_PLAYBACK_MIN_SCORE) — model=${detection.model.name}", TAG)
                        return@collect
                    }

                    Logger.log("OpenWakeWord: ACCEPTED detection: ${detection.model.name} (score=${detection.score}, threshold=${detection.model.threshold}, musicActive=$isMusicActive)", TAG)
                    onWakeWordDetected()
                }
            }

            Logger.log("OpenWakeWord started listening", TAG)
            return true
        } catch (e: Exception) {
            Logger.log("OpenWakeWord start error: ${e.message}", TAG)
            isListening = false
            return false
        }
    }

    override fun stopListening() {
        if (!isListening) return
        Logger.log("Stopping OpenWakeWord listening", TAG)
        isListening = false

        try {
            detectionJob?.cancel()
            detectionJob = null
            engine?.stop()
        } catch (e: Exception) {
            Logger.log("Error stopping OpenWakeWord: ${e.message}", TAG)
        }
    }

    override fun stopService() {
        stopListening()
        appStateManager.setWakeWordServiceListening(false)
        appStateManager.setVoiceState(VoiceState.IDLE)
    }

    override fun onRelease() {
        stopService()
        try {
            engine?.release()
        } catch (e: Exception) {
            Logger.log("OpenWakeWord release error: ${e.message}", TAG)
        }
        engine = null
    }

    /** The models are small: reloading them would cost more than releasing them frees. */
    override fun releasesUnderMemoryPressure(): Boolean = false

    override fun onUnload() {
        try { engine?.release() } catch (e: Exception) { Logger.log("OpenWakeWord release error: ${e.message}", TAG) }
        engine = null
    }
}
