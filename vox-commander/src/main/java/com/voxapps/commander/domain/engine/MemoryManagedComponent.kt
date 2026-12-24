package com.voxapps.commander.domain.engine

/**
 * Contract for components that may hold heavy native resources (models, native
 * contexts, GPU delegates) which should be released under system memory pressure
 * (Application/Service onTrimMemory) without tearing down the whole component.
 *
 * The released resource has to be loaded again before the next use. An on-device LLM
 * interpreter does that itself, and so does the Vosk wake-word engine when it is told to
 * listen; any other [BaseVoxEngine] needs a load() from whoever owns it.
 * Implementations must guard against releasing while actively in use
 * (e.g. mid-transcription/mid-generation) to avoid crashing an in-flight native call.
 *
 * Default implementation is a no-op, so lightweight components such as the cloud
 * interpreter don't need to override this.
 */
interface MemoryManagedComponent {
    fun releaseForMemoryPressure() { /* no-op by default */ }
}
