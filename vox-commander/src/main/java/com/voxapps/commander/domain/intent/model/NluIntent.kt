package com.voxapps.commander.domain.intent.model

import androidx.compose.runtime.Immutable

/**
 * Anatomy-based NLU intent produced by all interpreters (LLM + FastMap).
 *
 * The sentence is dissected into grammatical/logical roles:
 * - [actionVerb]:    The main predicate (e.g. "play", "search", "say", "stop")
 * - [logicalSubject]: The core entity/topic, stripped of verbs/adverbs/prepositions (e.g. "Japan",
 *                     "Scorpions"). In a satellite's create, the content of the record as it was
 *                     said, verbs included. From a FastMap rule, the rule's query words, or what is
 *                     left of the sentence without its trigger
 * - [modifiers]:     Adverbs/adjectives that modify HOW the action should be done (e.g. "quickly", "slowly")
 * - [contextWords]:  Remaining words indicating location, app, or platform (e.g. "on spotify", "în Ploiești")
 *
 * Routing metadata (domain, action, targetApp, category) is inferred by the LLM: [NluIntentParser]
 * takes it from the reply, and maps synonyms of a domain or an action to the taxonomy's words. A
 * FastMap rule that matched sets its own domain, action and target app, and no category.
 *
 * @param domain          Broad category, such as "audio", "settings", "maps", "messaging" or
 *                        "search". intents.json has the list, and satellites and the user add to
 *                        it. A FastMap rule made for an app has "custom".
 * @param action          Specific action, such as "play", "volume_up", "flashlight_on", "navigate",
 *                        "send" or "query". The list is in intents.json too, and satellites add to
 *                        it. A FastMap rule made for an app has "launch".
 * @param targetApp       Explicitly requested app (e.g. "spotify", "youtube", "waze"). null = use default.
 * @param category        Search category: "general", "news", "knowledge", "weather". In a domain
 *                        of a satellite, the target its hint asks for (a list, a calendar). The
 *                        handlers of the other domains do not read it.
 * @param confidence      LLM confidence 0.0–1.0. FastMap rules always 1.0.
 * @param extras          Optional domain-specific key-values (e.g. message_body) that don't fit the anatomy.
 * @param intentAction    Android intent action to fire (used by FastMap rules). null = handler decides.
 * @param uriTemplate     URI template for ACTION_VIEW intents (from the FastMap rule).
 * @param mediaControlType How media keys are sent: "active_session" (default), "default_app", "audio_button".
 * @param mediaType        For domain="audio"/action="play" only: "track" (default), "album", or "artist" —
 *                          distinguishes "play the album X"/"play the artist X" from a plain track request.
 *                          null is treated as "track". Not populated by FastMap rules (user-authored rules
 *                          have no notion of this); [NluIntentParser] takes it from the reply.
 */
@Immutable
data class NluIntent(
    // Defaulted like every other field here. Gson reads a manual intent into this class
    // (MainViewModel.routeManualIntent), and goes through the constructor only when *every*
    // parameter has a default. Without that, each string, list and map the JSON leaves out arrives
    // null, whatever its type says — `modifiers` and `extras` included, which the handlers read. A
    // missing verb is better handled as an empty one downstream than as a crash there.
    val actionVerb: String = "",
    val logicalSubject: String? = null,
    val modifiers: List<String> = emptyList(),
    val contextWords: List<String> = emptyList(),
    val domain: String = "",
    val action: String = "",
    val targetApp: String? = null,
    val category: String? = null,
    val confidence: Float = 1.0f,
    val extras: Map<String, String> = emptyMap(),
    val intentAction: String? = null,
    val uriTemplate: String? = null,
    val mediaControlType: String? = null,
    val mediaType: String? = null
) {
    /**
     * Serializes the full anatomy (not just [logicalSubject]) for a satellite's extraction pass —
     * the substitution text for [com.voxapps.ipc.VoxSatelliteSchema.buildPrompt]. From
     * [logicalSubject] alone, that second LLM call could not tell the [actionVerb], [modifiers] and
     * [contextWords], which the first one has already worked out.
     */
    fun toDecompositionText(): String = buildString {
        appendLine("action: $actionVerb")
        logicalSubject?.takeIf { it.isNotBlank() }?.let { appendLine("subject: $it") }
        if (modifiers.isNotEmpty()) appendLine("modifiers: ${modifiers.joinToString(", ")}")
        if (contextWords.isNotEmpty()) appendLine("context: ${contextWords.joinToString(", ")}")
        // Some satellites reuse `category` for an explicitly-named target (e.g. Calendar's "target
        // calendar" hint) rather than a search/routing category — forwarded verbatim like every other
        // anatomy field so the satellite's extraction pass sees it.
        category?.takeIf { it.isNotBlank() }?.let { appendLine("target: $it") }
    }.trim()

    companion object {
        const val EXTRA_MESSAGE_BODY = "message_body"
    }
}
