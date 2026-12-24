package com.voxapps.commander.domain.engine

import com.voxapps.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The mechanics every engine needs and none should write for itself.
 *
 * Template Method, the same shape [com.voxapps.backup.VoxExportImportHandler] uses: the
 * orchestration here is `final`, and an engine has to supply only the two steps that genuinely
 * differ — [onLoad] and [onUnload]. The other hooks have a default.
 *
 * The load mutex in particular is deliberately *not* an abstract member: an engine that left it out
 * would let two callers into the same check-then-act, and both would load the model. Because
 * [load] is final, an engine cannot bypass it.
 */
abstract class BaseVoxEngine : VoxEngine {

    private val loadMutex = Mutex()

    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    final override val state: StateFlow<EngineState> = _state.asStateFlow()

    /** Guards against unloading underneath a running inference — see [withModel]. */
    private var inUse = 0
    private val useLock = Any()
    // A release that arrived while an inference was inside [withModel] — honored by the last
    // call out, so that it does not free native state under that inference.
    private var releasePending = false

    final override suspend fun load(spec: ModelSpec): Boolean = loadMutex.withLock {
        val current = _state.value
        if (current is EngineState.Ready && current.spec == spec) {
            // Same model already loaded. This is what makes "reload" unnecessary as a separate
            // operation: callers can hand over their current selection unconditionally.
            return@withLock true
        }
        if (current is EngineState.Ready) {
            Logger.log("$engineKey: switching model, releasing ${current.spec}", TAG)
            doUnload()
        }

        _state.value = EngineState.Loading(spec, System.currentTimeMillis())
        val ok = try {
            onLoad(spec)
        } catch (e: CancellationException) {
            // The caller abandoned the load; that is not an engine failure and must not be recorded
            // as one, or the next caller would see Failed for something that never went wrong.
            _state.value = EngineState.Idle
            throw e
        } catch (e: Exception) {
            Logger.log("$engineKey: load failed: ${e.message}", TAG)
            _state.value = EngineState.Failed(spec, e.message ?: e.javaClass.simpleName)
            return@withLock false
        }

        _state.value = if (ok) {
            EngineState.Ready(spec, System.currentTimeMillis())
        } else {
            EngineState.Failed(spec, failureReason() ?: "engine reported failure")
        }
        ok
    }

    /**
     * Why the last [onLoad] returned false, when the engine knows something more useful than
     * "engine reported failure" — "API key is missing", "speech recognition is unavailable".
     *
     * A hook rather than a richer [onLoad] return type: an expected failure stays `false` (throwing
     * for a missing credential would misreport a configuration state as a crash), and only the
     * engines that have something to add implement this. The reason is what the picker shows, so
     * "not available" and "you have not finished configuring it" stop looking the same.
     */
    protected open fun failureReason(): String? = null

    final override fun unload() {
        // The whole check-and-teardown holds the lock: releasing it between the inUse check and
        // doUnload() would let an inference begin in the gap and lose its model.
        synchronized(useLock) {
            if (inUse > 0) {
                // Tearing down native state under a running inference fails in the native layer
                // rather than throwing something catchable. Memory pressure is a request, not an
                // order — the model is released on the next attempt instead.
                Logger.log("$engineKey: unload skipped, engine is in use", TAG)
                return
            }
            if (_state.value is EngineState.Idle) return
            doUnload()
            _state.value = EngineState.Idle
        }
    }

    final override fun release() {
        synchronized(useLock) {
            if (inUse > 0) {
                Logger.log("$engineKey: release deferred, engine is in use", TAG)
                releasePending = true
                return
            }
            releasePending = false
            doUnload()
            _state.value = EngineState.Idle
        }
        onRelease()
    }

    final override fun releaseForMemoryPressure() {
        if (releasesUnderMemoryPressure()) unload()
    }

    /**
     * Whether this engine should give its model back when the system asks for memory.
     *
     * Default yes. An engine overrides it when it has a real reason not to — a model small enough
     * that reloading costs more than it frees, or a flow in progress that a release would break
     * even though no call is currently inside [withModel]. It is a reason to decline, not a place
     * to reimplement the release: what happens when the answer is yes stays final.
     */
    protected open fun releasesUnderMemoryPressure(): Boolean = true

    private fun doUnload() {
        try {
            onUnload()
        } catch (e: Exception) {
            Logger.log("$engineKey: unload failed: ${e.message}", TAG)
        }
    }

    /**
     * Runs [block] with the model pinned: a concurrent [unload] is skipped and a concurrent
     * [release] is put off to the last call out, so neither pulls the model out from underneath.
     * It is here for any engine to use: a busy flag of its own would have to get the order of its
     * reads against the teardown right by itself.
     */
    protected suspend fun <R> withModel(block: suspend () -> R): R {
        synchronized(useLock) { inUse++ }
        try {
            return block()
        } finally {
            val runDeferredRelease = synchronized(useLock) {
                inUse--
                releasePending && inUse == 0
            }
            if (runDeferredRelease) release()
        }
    }

    /** Reported into [EngineState.Loading]; the engine is the only thing that knows its progress. */
    protected fun reportProgress(fraction: Float) {
        val current = _state.value
        if (current is EngineState.Loading) {
            _state.value = current.copy(progress = fraction.coerceIn(0f, 1f))
        }
    }

    /** Load [spec]. Return false for an expected failure; throw for an unexpected one. */
    protected abstract suspend fun onLoad(spec: ModelSpec): Boolean

    /** Release the model. Must be safe to call when nothing is loaded. */
    protected abstract fun onUnload()

    /** Release platform resources beyond the model. Only called from [release]. */
    protected open fun onRelease() {}

    private companion object {
        const val TAG = "VoxEngine"
    }
}
