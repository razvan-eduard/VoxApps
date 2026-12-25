package com.voxapps.datahygiene

import com.voxapps.logging.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * The one canonical JSON-extraction helper every satellite's LLM-reply parser should use for a
 * nullable string field, instead of a bare `JSONObject.optString(key)` (which silently stringifies
 * a genuine JSON `null` into the literal text "null" via `JSONObject.NULL.toString()` — the exact
 * bug this module exists to prevent). The JSONObject-specific `isNull`/`has` presence guard stays
 * here; the actual "is this value garbage" predicate is [FieldCleaner.clean], shared with every
 * other cleanup path (manual UI, [RecordSanitizer]).
 */
fun JSONObject.optCleanString(key: String, fieldName: String? = key, recordLabel: String? = null): String? {
    if (isNull(key) || !has(key)) return null
    return FieldCleaner.clean(optString(key), fieldName, recordLabel)
}

/**
 * The entries of a list that an app stored as a JSON array of objects, each taken apart by [read].
 *
 * An entry that [read] throws on is left out and logged, and a text that is no array gives an empty
 * list: one damaged entry must not take the rest of the list with it, nor the screen that shows it.
 * [what] names the list in the log.
 */
fun <T> readStoredList(raw: String, what: String, read: (JSONObject) -> T): List<T> {
    val array = try {
        JSONArray(raw)
    } catch (e: Exception) {
        Logger.w(STORED_LIST_TAG, "The stored $what are not a list", e)
        return emptyList()
    }
    return (0 until array.length()).mapNotNull { index ->
        try {
            read(array.getJSONObject(index))
        } catch (e: Exception) {
            Logger.w(STORED_LIST_TAG, "Left out entry $index of the stored $what", e)
            null
        }
    }
}

private const val STORED_LIST_TAG = "StoredList"
