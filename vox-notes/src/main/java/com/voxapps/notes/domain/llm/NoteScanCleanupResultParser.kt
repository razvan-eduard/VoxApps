package com.voxapps.notes.domain.llm

import com.voxapps.datahygiene.optCleanString
import org.json.JSONObject

/**
 * Parses the LLM's cleanup of a scanned or a spoken note. Tolerant of a missing/blank title/category
 * — a note can do without a title, and a missing/unmatched category is resolved via the same
 * fallback/auto-create path voice notes use (see VoiceCategoryResolver/addVoiceNote).
 */
object NoteScanCleanupResultParser {
    data class Cleaned(val title: String?, val category: String?, val text: String)

    fun parse(json: String): Cleaned? = try {
        val o = JSONObject(json)
        val text = o.optString("text").takeIf { it.isNotBlank() } ?: return null
        val title = o.optCleanString("title")
        val category = o.optCleanString("category")
        Cleaned(title = title, category = category, text = text)
    } catch (e: Exception) {
        null
    }
}
