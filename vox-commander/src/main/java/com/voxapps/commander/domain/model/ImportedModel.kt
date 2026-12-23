package com.voxapps.commander.domain.model

import java.io.File

/**
 * A model the user imported, listed beside the ones the schema declares.
 *
 * As a row it carries the same weight as a downloaded one — selected the same way, removed by the
 * same trash icon, and never loaded merely because it exists: it would run while the list marks
 * another model as chosen.
 *
 * [isBuiltIn] is false deliberately. The grouped picker hides both icons for a built-in model, and
 * this one wants no download arrow (there is nothing to fetch) but does want a delete.
 */
data class ImportedModel(
    override val id: String,
    override val label: String,
    override val sizeDescription: String,
    override val engineType: String,
    override val langCode: String? = null,
    override val isBuiltIn: Boolean = false,
    /** Nothing to fetch: the file is already on disk, put there by the import. */
    override val url: String = ""
) : AppModel {

    companion object {

        /** Built from the file itself, so the label and size describe what is actually there.
         *  [id] is passed in rather than derived: with several imports per engine the id carries
         *  the slug, and only the store knows which slug this file was imported under. */
        fun of(id: String, file: File, engineKey: String, langCode: String?): ImportedModel = ImportedModel(
            id = id,
            label = file.name,
            sizeDescription = describeSize(file),
            engineType = engineKey,
            langCode = langCode
        )

        /** A directory-packaged model is the sum of its parts; a single-file one is its own size. */
        private fun describeSize(file: File): String {
            val bytes = if (file.isDirectory) {
                file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            } else {
                file.length()
            }
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            return when {
                mb >= 1024 -> String.format("%.1f GB", mb / 1024)
                mb >= 1 -> "${mb.toInt()} MB"
                // Rounding a small model to "0 MB" reads as an empty import.
                else -> "${kb.toInt()} KB"
            }
        }
    }
}

/**
 * The id an imported model is listed and selected under. A slugged id is also the key of its path
 * in `CUSTOM_MODEL_PATHS_JSON`, so the two can never disagree; the path of a legacy one is stored
 * there under the engine key, followed by the language where the engine keeps one per language.
 *
 * Two forms share the grammar, told apart by segment count after the prefix:
 *  - legacy (one slot per engine): `custom:engine` / `custom:engine:lang` — parsed and selectable
 *    until the one-shot migration rewrites it;
 *  - slugged: `custom:engine:<lang-or-empty>:slug` — always three segments, so an empty language
 *    keeps its position and a slug can never be misread as a language. Slugs are sanitized to
 *    [a-z0-9._-], which also keeps ':' out of them.
 */
object ImportedModelId {

    private const val PREFIX = "custom:"

    fun of(engineKey: String, langCode: String? = null): String =
        if (langCode.isNullOrBlank()) "$PREFIX$engineKey" else "$PREFIX$engineKey:$langCode"

    /** The slugged form every new import gets. */
    fun of(engineKey: String, langCode: String?, slug: String): String =
        "$PREFIX$engineKey:${langCode.orEmpty()}:$slug"

    /** A filename stem reduced to the id-safe charset; never empty. */
    fun slugFrom(fileName: String): String =
        fileName.substringBeforeLast('.').lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "model" }

    fun isImported(modelId: String?): Boolean = modelId?.startsWith(PREFIX) == true

    private fun parts(modelId: String?): List<String>? =
        modelId?.takeIf { isImported(it) }?.removePrefix(PREFIX)?.split(':')

    /** The engine an imported id belongs to, or null when the id is not one. */
    fun engineOf(modelId: String?): String? = parts(modelId)?.firstOrNull()

    /** The language an imported id was stored for, for the engines that keep one per language. */
    fun langOf(modelId: String?): String? =
        parts(modelId)?.getOrNull(1)?.takeIf { it.isNotBlank() }

    /** The slug of a multi-import id, or null on a legacy single-slot id. */
    fun slugOf(modelId: String?): String? =
        parts(modelId)?.takeIf { it.size >= 3 }?.get(2)?.takeIf { it.isNotBlank() }
}
