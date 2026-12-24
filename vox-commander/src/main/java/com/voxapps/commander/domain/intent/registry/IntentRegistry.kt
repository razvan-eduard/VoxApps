package com.voxapps.commander.domain.intent.registry

/**
 * A fixed list of categories and their actions, which nothing reads. The vocabulary of the prompt,
 * the rules and the handlers is [com.voxapps.commander.domain.intent.taxonomy.IntentTaxonomy],
 * which takes its lists from [IntentCatalog].
 */
object IntentRegistry {
    private val categories: Map<String, List<String>> = mapOf(
        "audio" to listOf(
            "audio_youtube", 
            "audio_spotify", 
            "media_pause", 
            "media_play", 
            "media_next", 
            "media_prev"
        ),
        "settings" to listOf(
            "vol_up", 
            "vol_down", 
            "wifi_toggle", 
            "bluetooth_toggle"
        ),
        "maps" to listOf(
            "waze_nav", 
            "maps_nav"
        ),
        "home" to listOf(
            "home_toggle", 
            "home_status"
        ),
        "app" to listOf(
            "app_open", 
            "app_close"
        )
    )

    fun getAllCategories(): List<String> = categories.keys.toList()

    fun getActionsForCategory(category: String): List<String> =
        categories[category] ?: emptyList()
}
