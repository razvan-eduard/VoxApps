package com.voxapps.notes.data

import com.voxapps.datahygiene.CategoryFallback
import android.content.Context
import com.voxapps.attachments.AttachmentDao
import com.voxapps.attachments.AttachmentFileStore
import com.voxapps.logging.Logger
import com.voxapps.notes.domain.llm.DuplicateGroup
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import com.voxapps.design.color.VoxColorPalette

data class VoiceNoteResult(val noteId: Long, val categoryId: Long?, val categoryName: String?)

/**
 * Single write point for notes and categories over the Room DAOs (mirrors how vox-commander's
 * AppStateManager delegates persistence to SettingsRepository). NotesStateManager observes
 * [notesWithCategory] / [categories] and calls the suspend writers.
 */
class NotesRepository(
    private val noteDao: NoteDao,
    private val categoryDao: CategoryDao,
    private val attachmentDao: AttachmentDao,
    private val appContext: Context
) {
    val notes: Flow<List<Note>> = noteDao.observeAll()
    val notesWithCategory: Flow<List<NoteWithCategory>> =
        noteDao.observeNotesWithCategory().distinctUntilChanged()
    val categories: Flow<List<Category>> = categoryDao.observeAll().distinctUntilChanged()

    /** One-shot snapshot of every note, for the IPC read, export and import, and device sync. */
    suspend fun notesSnapshot(): List<Note> = noteDao.getAll()

    /** The stable sync identities behind a screen selection — what a manual "sync with device"
     *  push queues. */
    suspend fun uidsForIds(ids: Collection<Long>): List<String> =
        if (ids.isEmpty()) emptyList() else noteDao.getUidsByIds(ids.toList())

    /** One-shot day-scoped snapshot (Vox Calendar's day-tap summary, over the command bus). */
    suspend fun notesForDateRange(from: Long, to: Long): List<Note> = noteDao.getForDateRange(from, to)

    // --- Peer-to-peer sync (see :core:datahygiene's SyncMerge and NotesSyncHandler) ---

    suspend fun tombstonesSince(since: Long): List<NoteTombstone> = noteDao.getTombstonesSince(since)

    suspend fun getIdByUid(uid: String): Long? = noteDao.getIdByUid(uid)

    /** Insert-side of a sync merge: preserves [note]'s uid/updatedAt verbatim — unlike [addNote],
     *  which mints a fresh uid and stamps updatedAt to "now" unless it is given them (correct for a
     *  locally *created* row, wrong for one being replicated from a peer that already has real sync
     *  identity). */
    suspend fun insertSyncedNote(note: Note) { noteDao.insert(note.copy(id = 0)) }

    /** Update-side of a sync merge, and of a restore onto a note that is already here: writes [note]
     *  as it is, updatedAt included, since the peer's version won the last-write-wins comparison, or
     *  the backup's takes the place of the local one. [note] must already carry the *local* row's id
     *  (a merge resolves it via [getIdByUid] before calling this). */
    suspend fun updateSyncedNote(note: Note) = noteDao.update(note)

    /** Applies an incoming sync tombstone: deletes the local row by uid (a no-op if it's already
     *  gone or was never synced here) via the normal [deleteNoteById] path, so a fresh local
     *  tombstone is written too — letting the deletion propagate transitively to a third device. */
    suspend fun deleteNoteByUid(uid: String) {
        val id = noteDao.getIdByUid(uid) ?: return
        deleteNoteById(id)
    }

    // --- NOTES ---
    /** Returns the new row's id, or 0 if both [title] and [text] were blank (nothing inserted). */
    suspend fun addNote(
        title: String?,
        text: String,
        categoryId: Long?,
        createdAt: Long,
        textHtml: String? = null,
        isStub: Boolean = false,
        /** Only an import passes these: a backup that carries sync identity and provenance keeps
         *  them through a restore, so a later device sync still recognizes the rows instead of
         *  re-minting them as brand-new. Every other caller creates a fresh identity, which is what
         *  the defaults do. */
        uid: String? = null,
        updatedAtOverride: Long? = null,
        originDeviceId: String? = null,
        originDeviceName: String? = null
    ): Long {
        val clean = text.trim()
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        if (clean.isEmpty() && cleanTitle == null) return 0
        return noteDao.insert(
            Note(
                uid = uid ?: java.util.UUID.randomUUID().toString(),
                title = cleanTitle,
                text = clean,
                createdAt = createdAt,
                categoryId = categoryId,
                textHtml = textHtml,
                isStub = isStub,
                updatedAt = updatedAtOverride ?: System.currentTimeMillis(),
                originDeviceId = originDeviceId,
                originDeviceName = originDeviceName
            )
        )
    }

    /** A note whose scan couldn't be parsed into usable text but whose photo was kept anyway (see
     *  NotesSettings.scanImageRetention) — unlike [addNote], always inserts even with blank [text],
     *  since the point of this row is to exist so the photo isn't lost, pending manual review. Returns
     *  the new row's id so the caller can attach the image via AttachmentDao. */
    suspend fun addStubNote(title: String, createdAt: Long): Long =
        noteDao.insert(Note(title = title, text = "", createdAt = createdAt, isStub = true))

    /**
     * Headless voice-note insert: resolves the spoken category name (or the configured default) to a
     * category, saves, and returns the resolved category info (as [VoiceNoteResult.categoryId]/
     * [VoiceNoteResult.categoryName]) plus the new note's id, so a scan-cleanup caller can attach
     * the scanned image to it. When nothing resolves, [autoCreate] makes a category of the spoken
     * name; without it, or with no name spoken, the note is uncategorized.
     */
    suspend fun addVoiceNote(
        title: String?,
        text: String,
        spokenCategory: String?,
        defaultCategoryId: Long?,
        autoCreate: Boolean,
        createdAt: Long
    ): VoiceNoteResult {
        val cats = categoryDao.getAll()
        var resolved = VoiceCategoryResolver.resolve(spokenCategory, cats, defaultCategoryId)

        // Nothing resolved, not even a default, and the opt-in is on → create the spoken category
        // (auto-colored).
        val spoken = spokenCategory?.trim()?.takeIf { it.isNotEmpty() }
        if (resolved.categoryId == null && autoCreate && spoken != null) {
            val id = addCategory(spoken, VoxColorPalette.unusedOrRandomColor(cats.map { it.colorArgb }), cats.size, createdAt)
            if (id > 0) resolved = VoiceCategoryResolver.Resolved(id, spoken)
        }

        val noteId = addNote(title, text, resolved.categoryId, createdAt)
        return VoiceNoteResult(noteId, resolved.categoryId, resolved.categoryName)
    }

    /** Bumps [Note.updatedAt] to now — never trust a caller-supplied value here, since that's
     *  exactly the field peer-to-peer sync's last-write-wins conflict resolution relies on. */
    suspend fun updateNote(note: Note) = noteDao.update(note.copy(updatedAt = System.currentTimeMillis()))

    /** Update editable fields by id (keeps createdAt). Deletes the note if it ends up empty. */
    suspend fun updateNoteFields(id: Long, title: String?, text: String, categoryId: Long?, textHtml: String? = null) {
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val cleanText = text.trim()
        if (cleanTitle == null && cleanText.isEmpty()) deleteNoteById(id)
        else noteDao.updateFields(id, cleanTitle, cleanText, textHtml, categoryId, System.currentTimeMillis())
    }

    suspend fun deleteNote(note: Note) {
        noteDao.delete(note)
        noteDao.insertTombstone(NoteTombstone(note.uid, System.currentTimeMillis()))
        deleteAttachmentsFor(note.id)
    }

    suspend fun deleteNoteById(id: Long) {
        val uid = noteDao.getUidById(id)
        noteDao.deleteById(id)
        if (uid != null) noteDao.insertTombstone(NoteTombstone(uid, System.currentTimeMillis()))
        deleteAttachmentsFor(id)
    }

    /** Best-effort cleanup of this note's attachments (see :core:attachments) — a file-delete
     *  failure never blocks/rolls back the DB delete. Skips the physical delete when another row
     *  still references the same fileName (e.g. import re-inserting an attachment under a new note
     *  id, ahead of the "replace snapshot" delete of the note it was originally attached to). */
    private suspend fun deleteAttachmentsFor(noteId: Long) {
        val rows = attachmentDao.deleteAllFor(NotesAttachments.RECORD_TYPE, noteId)
        for (row in rows) {
            try {
                if (attachmentDao.countByFileName(NotesAttachments.RECORD_TYPE, row.fileName) == 0) {
                    AttachmentFileStore.delete(appContext, NotesAttachments.DIR, row.fileName)
                }
            } catch (e: Exception) {
                Logger.w("NotesRepository", "Failed to delete attachment file for note $noteId", e)
            }
        }
    }

    /**
     * Applies a user-approved note-deduplication resolution: for each [DuplicateGroup], deletes every
     * id in `duplicateIds` except `keepId` (in case the LLM redundantly listed the kept note as its
     * own duplicate). Unlike [mergeCategories], this is only ever called after explicit user
     * confirmation in the review UI — see [com.voxapps.notes.domain.llm.NoteDeduplicationRepository].
     */
    suspend fun applyNoteDeduplication(groups: List<DuplicateGroup>) {
        for (group in groups) {
            for (duplicateId in group.duplicateIds) {
                if (duplicateId == group.keepId) continue
                deleteNoteById(duplicateId)
            }
        }
    }

    // --- CATEGORIES ---
    suspend fun addCategory(name: String, colorArgb: Long, position: Int, createdAt: Long): Long {
        val clean = name.trim()
        if (clean.isEmpty()) return -1
        return categoryDao.insert(
            Category(name = clean, colorArgb = colorArgb, position = position, createdAt = createdAt)
        )
    }

    suspend fun updateCategory(category: Category) = categoryDao.update(category)

    /** Deleting a category leaves its notes intact — they move to the fallback category, or become
     *  uncategorized where there is none. */
    suspend fun deleteCategory(category: Category) {
        // The fallback is not deleted here: there has to be somewhere for the notes of a deleted
        // category to land, and silently electing a new one would move them without saying so.
        if (category.isDefault) return
        // The notes outlive the category — see CategoryFallback for why they land on the fallback
        // rather than on nothing at all.
        val destination = CategoryFallback.destinationFor(
            categories = categoryDao.getAll(),
            deletingId = category.id,
            idOf = { it.id },
            isFallback = { it.isDefault }
        )
        if (destination != null) noteDao.reassignCategory(category.id, destination.id, System.currentTimeMillis())
        else noteDao.clearCategory(category.id, System.currentTimeMillis())
        categoryDao.delete(category)
    }

    /** Moves the star: the row of [categoryId] gets it and every other row loses it. The table can be
     *  without one all the same, after a merge that deleted the starred row (see [mergeCategories]),
     *  and [deleteCategory] copes with that. */
    suspend fun setDefaultCategory(categoryId: Long) {
        categoryDao.getAll().forEach { category ->
            val shouldBe = category.id == categoryId
            if (category.isDefault != shouldBe) categoryDao.update(category.copy(isDefault = shouldBe))
        }
    }

    /**
     * Applies an LLM-suggested category merge mapping (old name -> canonical name), e.g. from the
     * Auto-Merge Categories feature. For each entry where both names resolve to an existing category
     * and they differ, reassigns all notes from the old category to the canonical one, then deletes
     * the old category. Case-insensitive name matching, without the fuzzy step of
     * [VoiceCategoryResolver]. Entries whose old or canonical name doesn't match any existing
     * category are silently skipped (the LLM may suggest names that no longer exist if categories
     * changed between the request and the reply).
     */
    suspend fun mergeCategories(mapping: Map<String, String>) {
        val cats = categoryDao.getAll()
        for ((oldName, canonicalName) in mapping) {
            if (oldName.equals(canonicalName, ignoreCase = true)) continue
            val old = cats.firstOrNull { it.name.equals(oldName, ignoreCase = true) } ?: continue
            val canonical = cats.firstOrNull { it.name.equals(canonicalName, ignoreCase = true) } ?: continue
            noteDao.reassignCategory(old.id, canonical.id, System.currentTimeMillis())
            categoryDao.delete(old)
        }
    }
}
