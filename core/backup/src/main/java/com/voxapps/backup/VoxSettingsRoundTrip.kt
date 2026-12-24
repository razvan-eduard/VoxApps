package com.voxapps.backup

import com.google.gson.Gson
import com.google.gson.JsonSyntaxException

/**
 * One shared Gson instance and round-trip pair, instead of a private `val gson = Gson()` per app's
 * export/import handler. A JSON key that's explicitly present but `null` bypasses Kotlin's non-null
 * guarantee via Gson's reflective construction: under the key of a non-null String or collection
 * the property is genuinely `null` at runtime, while a Boolean or a number keeps its default.
 * [toJson] leaves a `null` property out, so a payload with such a key was not written by it. The
 * `coalesce` parameter of [parseOrNull] and [parseOrDefault] is where a caller puts these fields
 * back to their defaults. Keeping it an explicit parameter, rather than trying to infer it, keeps
 * that per-field list visible at each call site instead of buried at the bottom of an unrelated
 * handler file.
 *
 * A merely *missing* key is another case. Where every constructor parameter has a default, Kotlin
 * also generates a constructor without arguments, and Gson builds the object through that one, so
 * the property keeps its default. Without it the property is left `null`, zero or false.
 * Commander, Notes and Calendar keep their whole settings class by a rule of their own. Expenses
 * and Hub have `consumer-rules.pro` alone, which names the fields and not that constructor, so in a
 * minified build of these two a caller can't count on the default.
 */
object VoxSettingsRoundTrip {
    private val gson = Gson()

    fun toJson(settings: Any): String = gson.toJson(settings)

    /** Returns `null` on malformed JSON, or where Gson can't read a value into its field — the
     *  caller must skip restoring rather than apply bare defaults (Commander's contract: settings
     *  or rules that don't parse leave the stored ones as they are, each apart from the other). A
     *  foreign JSON object does parse as a settings class: its unknown keys are skipped, and it
     *  comes out as the defaults. [coalesce] defaults to identity for settings classes with no
     *  at-risk fields (all-primitive, or already fully nullable). */
    fun <T : Any> parseOrNull(
        json: String,
        clazz: Class<T>,
        coalesce: (T) -> T = { it }
    ): T? = try {
        gson.fromJson(json, clazz)?.let(coalesce)
    } catch (e: JsonSyntaxException) {
        null
    }

    /** Returns [default] on malformed JSON instead of `null` (the contract of Expenses, Notes,
     *  Calendar and Hub — used only where the call site restores that default rather than
     *  skipping). */
    fun <T : Any> parseOrDefault(
        json: String,
        clazz: Class<T>,
        default: T,
        coalesce: (T) -> T = { it }
    ): T = parseOrNull(json, clazz, coalesce) ?: default
}
