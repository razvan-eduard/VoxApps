package com.voxapps.commander.service

import com.voxapps.commander.domain.engine.VoxEngine

/**
 * What a wake-word engine does. What it *is* — key, state, load/unload/release — comes from
 * [VoxEngine], and the mechanics from [com.voxapps.commander.domain.engine.BaseVoxEngine].
 *
 * The model and the phrase arrive together when the engine loads, in
 * [com.voxapps.commander.domain.engine.ModelSpec.WakeWordModel].
 *
 * Memory pressure needs no method here: the base releases the model, unless the engine has a reason
 * to keep it and says so in `releasesUnderMemoryPressure()`.
 */
interface IWakeWordEngine : VoxEngine {
    fun startListening(): Boolean
    fun stopListening()
    fun stopService()
}
