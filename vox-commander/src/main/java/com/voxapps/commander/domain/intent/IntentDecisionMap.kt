package com.voxapps.commander.domain.intent

import com.voxapps.commander.domain.intent.interpreter.AssistantEngine
import com.voxapps.commander.domain.intent.model.NluIntent
import com.voxapps.commander.data.preferences.AppSettings
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.utils.Strings
import com.voxapps.logging.Logger

/**
 * Master orchestrator for command interpretation.
 * Implements the Advanced Triple AI Architecture:
 * L1 (Fast Trigger Map - Regex) 
 *  -> L2 (Primary Selected Model - Could be Cloud or Local)
 *  -> L3 (User-defined Default Offline Fallback)
 */
class IntentDecisionMap(
    private val l1Engine: AssistantEngine,
    private val l2CloudEngine: AssistantEngine,
    private val l3LocalEngines: List<com.voxapps.commander.domain.intent.interpreter.LocalLlmEngine>,
    private val settingsRepo: SettingsRepository
) : AssistantEngine {

    private val TAG = Strings.Tags.INTENT_DECISION_MAP

    /** Single source of truth for processor-key -> engine, shared by L2, L3 and [rawPrompt]. */
    private val resolver = AiEngineResolver(
        openAiEngine = l2CloudEngine,
        localLlmEngines = l3LocalEngines
    )

    override suspend fun processCommand(spokenText: String, modelFilterLang: String?): NluIntent? {
        if (spokenText.isBlank()) return null

        Logger.log("🧠 Processing '$spokenText'", TAG)

        val snapshot = settingsRepo.getSettingsSnapshot()
        val stages = stagesFor(snapshot)

        // firstNotNullOfOrNull over an explicit stage list: the levels differ only in the engine
        // and the model they ask and in what they log, so the cascade is data. A fallback that is
        // the same work as the primary is never built as a stage (see stagesFor), so nothing here
        // looks for it.
        val match = stages.firstNotNullOfOrNull { stage ->
            Logger.log("🔍 Trying ${stage.label}...", TAG)
            val result = try {
                stage.call.invoke(spokenText, modelFilterLang)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Never swallowed: this is the caller abandoning the command, not an engine failing.
                // Treating it as a miss would send the request on to the next level after the scope
                // that wanted it is already gone.
                throw e
            } catch (e: Exception) {
                // A failing level is a miss, not a failed command — the next level still gets a go.
                // That holds for every level alike: one engine blowing up shouldn't cost the user
                // the other two.
                Logger.log("${stage.label} failed: ${e.message}", TAG)
                null
            }
            result?.also { Logger.log("✅ ${stage.label} MATCH: $it", TAG) }
        }

        if (match == null) Logger.log("🚫 NO INTENT DETECTED at any level.", TAG)
        return match
    }

    private data class Stage(val label: String, val call: AiEngineResolver.Call)

    /**
     * The engines to try, in order: the local regex trigger map, then the user's primary AI
     * processor, then their configured offline fallback.
     *
     * A level is simply absent when it can't run — an unset fallback, an engine whose key resolves
     * to nothing, or a cloud engine while cloud intelligence is off (see [AiEngineResolver]) — so
     * the loop above never has to ask why.
     *
     * A fallback that can run is dropped only when it is the *same work* as the primary: same
     * engine instance and same selection. Engine identity alone cannot decide that, because a level
     * carries its own selection: an on-device fallback on a *different* model is a real fallback
     * (the primary's model failing to load is exactly when you want the smaller one), so only an
     * identical selection is skipped. The engine key is part of that comparison because it is part
     * of where the model file is looked up, so two keys naming one model id are two lookups, not
     * one — a mismatched pair from an imported backup fails fast rather than re-inferring.
     */
    private fun stagesFor(snapshot: AppSettings): List<Stage> {
        val cloudOk = snapshot.cloudIntelligenceEnabled
        val primary = snapshot.aiProcessor
        val fallback = snapshot.defaultIntentFallbackProcessor

        val stages = mutableListOf(Stage("L1 (trigger map)", AiEngineResolver.Call(l1Engine, null)))
        val primaryCall = resolver.callFor(primary, snapshot.activeIntentModelId, cloudOk)
        primaryCall?.let { stages += Stage("L2 ($primary)", it) }

        val fallbackModel = snapshot.defaultIntentFallbackModel
        if (fallback != null && fallbackModel != null) {
            val fallbackCall = resolver.callFor(fallback, fallbackModel, cloudOk)
            if (fallbackCall != null && (primaryCall == null || !fallbackCall.isSameWorkAs(primaryCall))) {
                stages += Stage("L3 fallback ($fallback / $fallbackModel)", fallbackCall)
            }
        }
        return stages
    }

    /**
     * Delegates to whichever engine the current `aiProcessor` selects — the same engine L2 would
     * use, without the L1/L3 cascade, since a raw prompt has no regex or fallback stage to run.
     *
     * Satellite prompts take another way, [LlmHookEngineSelector]. But this type is an
     * [AssistantEngine] too, and a caller that holds it as one would silently get no answer from a
     * null here, although the selected engine can give one.
     */
    override suspend fun rawPrompt(promptText: String, imageUri: String?): String? {
        val snapshot = settingsRepo.getSettingsSnapshot()
        return resolver.engineFor(snapshot.aiProcessor, snapshot.cloudIntelligenceEnabled)
            ?.rawPrompt(promptText, imageUri)
    }
}
