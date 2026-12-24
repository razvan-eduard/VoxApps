package com.voxapps.backup

/**
 * How an import reconciles imported rows against what's already on this device, for entity types
 * that support snapshot-replace semantics (leaf records like notes/expenses/calendar entries,
 * and Commander's FastMapRule). Reference-table entity types (categories/layers/todoLists) merge by
 * name unconditionally regardless of this setting — they're additive by construction and don't go
 * through this importer at all.
 *
 * In every mode the app's handler matches notes, expenses and calendar entries by uid, Calendar its
 * events and its to-do items each among themselves. A row whose uid the file holds is updated in
 * place, or left as it is where the file's item is invalid: the `insert` and `delete` that the
 * handler hands to [VoxSnapshotReplaceImporter.restore] neither insert it a second time nor delete
 * it.
 */
enum class VoxImportMode {
    /** Deletes every pre-existing row but those that the file holds by uid, regardless of when it
     *  was created — the imported file becomes the complete truth for this entity type. */
    FULL_OVERRIDE,

    /** Deletes only pre-existing rows created at or before the export's own timestamp — the
     *  default mode. Anything created on this device after the backup was taken, but before this
     *  import ran, survives untouched. A FastMapRule has no creation time to compare, so all of
     *  those go, as under [FULL_OVERRIDE]. */
    MERGE,

    /** Never deletes anything — every valid imported row that matches none by uid is inserted on
     *  top of whatever's already there. Can produce duplicates of rows that carry no uid if the
     *  same file (or overlapping files) is imported more than once; that's an accepted trade-off of
     *  choosing this mode explicitly. */
    ADDITIVE;

    /** The reverse of [fromWireValue] — what to persist in a settings field or send over IPC. */
    val wireValue: String
        get() = when (this) {
            FULL_OVERRIDE -> "full_override"
            MERGE -> "merge"
            ADDITIVE -> "additive"
        }

    companion object {
        /**
         * Maps [com.voxapps.ipc.VoxCommand.importMode]'s wire string to this enum. The literals are
         * those of `VoxIpc.IMPORT_MODE_*`, written out again here and in [wireValue], and have to
         * stay equal to them. Unrecognized or null values default to [MERGE].
         */
        fun fromWireValue(value: String?): VoxImportMode = when (value) {
            "full_override" -> FULL_OVERRIDE
            "additive" -> ADDITIVE
            else -> MERGE
        }
    }
}

/**
 * The "restore a full-table snapshot" idiom shared by Notes/Expenses/Calendar/Commander's imports.
 * Deliberately does NOT cover merge-by-name-insert-only (categories/layers/todoLists),
 * merge-by-name-with-field-update (DuplicateRuleEntity), or upsert-by-key (learned memories)
 * — those are genuinely different strategies, which delete nothing regardless of [VoxImportMode].
 * The first of them is [mergeByName]; the others stay hand-written in the app that has them.
 */
object VoxSnapshotReplaceImporter {

    /**
     * Inserts every item in [imported] via [insert], then deletes a subset of [preExisting] (a
     * snapshot taken by the caller BEFORE this runs) per [mode] via [delete]:
     *  - [VoxImportMode.FULL_OVERRIDE]: every pre-existing item.
     *  - [VoxImportMode.MERGE]: only items whose [createdAtOf] is <= [exportedAt].
     *  - [VoxImportMode.ADDITIVE]: nothing.
     * Returns the count of items that [insert] took, whether inserted or updated in place ([insert]
     * returning <= 0 counts as skipped, which is how a handler passes over an invalid item).
     */
    suspend fun <TImported, TExisting> restore(
        mode: VoxImportMode,
        imported: List<TImported>,
        preExisting: List<TExisting>,
        exportedAt: Long = 0L,
        createdAtOf: (TExisting) -> Long = { 0L },
        insert: suspend (TImported) -> Long,
        delete: suspend (TExisting) -> Unit
    ): Int {
        var count = 0
        for (item in imported) if (insert(item) > 0) count++
        val toDelete = when (mode) {
            VoxImportMode.FULL_OVERRIDE -> preExisting
            VoxImportMode.MERGE -> preExisting.filter { createdAtOf(it) <= exportedAt }
            VoxImportMode.ADDITIVE -> emptyList()
        }
        toDelete.forEach { delete(it) }
        return count
    }
}
