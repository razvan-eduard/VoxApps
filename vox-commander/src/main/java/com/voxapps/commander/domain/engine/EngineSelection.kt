package com.voxapps.commander.domain.engine

/**
 * An engine and the model to run on it — the pair every domain stores and each one spells
 * differently (`aiProcessor`/`activeIntentModelId`, `voiceProcessor`/`activeVoiceModelId`,
 * `wakeWordEngineType`/`activeWakeModelId`, `ttsEngineType`/`piperVoiceModelId`).
 *
 * It exists as a type because a selection has to be *passed*, not looked up. An engine that reads
 * the user's active model from settings can only ever run the active model: an intent fallback on
 * another model of the same engine would load `activeIntentModelId`, the primary's model, and
 * re-run what has just failed.
 *
 * With a null [modelId] an on-device engine has nothing to load. An engine whose model is not ours
 * to choose, such as a cloud API, is handed no selection at all.
 */
data class EngineSelection(val engineKey: String, val modelId: String? = null)
