package com.voxapps.notes.receiver

import android.content.Context
import com.voxapps.attachments.AttachmentDao
import com.voxapps.attachments.restoreFromBackup
import com.voxapps.attachments.toBackupJson
import com.voxapps.backup.VoxBiometricGate
import com.voxapps.backup.VoxExportImportHandler
import com.voxapps.backup.mergeByName
import com.voxapps.backup.optStringOrNull
import com.voxapps.backup.VoxImportMode
import com.voxapps.backup.VoxSettingsRoundTrip
import com.voxapps.backup.VoxSnapshotReplaceImporter
import com.voxapps.notes.data.Category
import com.voxapps.notes.data.NotesAttachments
import com.voxapps.notes.data.NotesRepository
import com.voxapps.notes.data.preferences.NotesSettings
import com.voxapps.notes.data.preferences.NotesSettingsRepository
import com.voxapps.notes.state.SessionManager
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * Backup export/import for this app, asked for by Vox Hub and by the app's own backup settings, kept
 * out of the BroadcastReceiver so it's unit-testable without Android (mirrors [NotesReadResponder]).
 * Respects the same biometric-lock gate as reads — an export/import request while the app is locked
 * never touches the DB.
 */
class NotesExportImportHandler(
    context: Context,
    private val settingsRepo: NotesSettingsRepository,
    private val sessionManager: SessionManager,
    private val notesRepo: NotesRepository,
    private val attachmentDao: AttachmentDao,
    override val lockedMessage: String
) : VoxExportImportHandler(context, NotesAttachments.DIR, NotesAttachments.FILE_PROVIDER_AUTHORITY) {

    override suspend fun isLocked(): Boolean {
        val settings = settingsRepo.getSnapshot()
        return VoxBiometricGate.isLocked(
            settings.isBiometricRequired, settings.sessionTimeoutMinutes, sessionManager::isSessionValid
        )
    }

    override suspend fun exportSettings(): JSONObject = settingsRepo.getSnapshot().toJson()

    override suspend fun restoreSettings(settings: JSONObject) =
        settingsRepo.restoreSettings(settings.toNotesSettings())

    override suspend fun exportData(json: JSONObject): List<String> {
        val categories = notesRepo.categories.first()
        val notes = notesRepo.notesSnapshot()
        json.put("categories", JSONArray(categories.map { it.toJson() }))
        val allFileNames = mutableListOf<String>()
        json.put(
            "notes",
            JSONArray(
                notes.map { note ->
                    val attachments = attachmentDao.getFor(NotesAttachments.RECORD_TYPE, note.id)
                    allFileNames += attachments.map { it.fileName }
                    JSONObject().apply {
                        put("id", note.id)
                        // Sync identity and provenance ride along so a restore keeps the rows
                        // recognizable to a later device sync instead of re-minting them as
                        // brand-new — see importData()'s uid reconciliation.
                        put("uid", note.uid)
                        put("updatedAt", note.updatedAt)
                        note.originDeviceId?.let { put("originDeviceId", it) }
                        note.originDeviceName?.let { put("originDeviceName", it) }
                        put("title", note.title)
                        put("text", note.text)
                        put("textHtml", note.textHtml)
                        put("isStub", note.isStub)
                        put("createdAt", note.createdAt)
                        put("categoryId", note.categoryId)
                        put("attachments", JSONArray(attachments.map { it.toBackupJson() }))
                    }
                }
            )
        )
        return allFileNames
    }

    override suspend fun importData(root: JSONObject, exportedAt: Long, mode: VoxImportMode): String {
        val importedCategories = root.optJSONArray("categories") ?: JSONArray()
        val merge = mergeByName(
            imported = importedCategories,
            existing = notesRepo.categories.first(),
            nameOf = { it.name },
            idOf = { it.id },
            importedNameOf = { it.optStringOrNull("name") ?: "" },
            create = { c, name ->
                notesRepo.addCategory(
                    name,
                    c.optLong("colorArgb"),
                    c.optInt("position"),
                    c.optLong("createdAt", System.currentTimeMillis())
                )
            }
        )
        val importedIdToLocalId = merge.idMap
        val categoriesCreated = merge.created
        // Which category is the fallback is a property of the set rather than of one row, so it is
        // restored after the merge, onto whichever local row the imported one turned out to be.
        (0 until importedCategories.length())
            .map { importedCategories.getJSONObject(it) }
            .firstOrNull { it.optBoolean("isDefault") }
            ?.let { importedIdToLocalId[it.optLong("id")] }
            ?.let { notesRepo.setDefaultCategory(it) }

        var notesCreated = 0
        if (root.has("notes")) {
            // Importing a notes payload is a restore of that snapshot, not a merge with whatever's
            // already on this device — so instead of per-note duplicate detection, snapshot the
            // pre-existing notes, restore the imported ones, then delete pre-existing ones as [mode]
            // says. MERGE deletes only those that plausibly existed when the export was taken
            // (createdAt <= exportedAt) — anything created on this device after the backup, but
            // before this import ran, is presumed unrelated to the restore and survives.
            // FULL_OVERRIDE deletes them all, ADDITIVE none. No mode deletes a note that the backup
            // claims by uid (see importedUids below).
            // Categories are untouched here (they already merge safely by name above).
            val preExistingNotes = notesRepo.notesSnapshot()
            val preExistingByUid = preExistingNotes.associateBy { it.uid }
            val importedNotes = root.optJSONArray("notes") ?: JSONArray()
            val importedList = (0 until importedNotes.length()).map { importedNotes.getJSONObject(it) }
            // Rows the backup claims by uid are updated IN PLACE below: deleting them in the
            // reconcile pass would destroy the very rows just restored, and their deletion would
            // mint tombstones a later device sync faithfully replays against every paired phone.
            val importedUids = importedList
                .mapNotNull { it.optStringOrNull("uid")?.takeIf { u -> u.isNotBlank() } }
                .toSet()

            notesCreated = VoxSnapshotReplaceImporter.restore(
                mode = mode,
                imported = importedList,
                preExisting = preExistingNotes,
                exportedAt = exportedAt,
                createdAtOf = { it.createdAt },
                insert = insert@{ n ->
                    val text = n.optStringOrNull("text") ?: ""
                    val title = n.optStringOrNull("title")
                    if (text.isBlank() && title.isNullOrBlank()) return@insert 0L
                    val importedCategoryId = if (n.has("categoryId") && !n.isNull("categoryId")) n.optLong("categoryId") else null
                    val categoryId = importedCategoryId?.let { importedIdToLocalId[it] }

                    val uid = n.optStringOrNull("uid")?.takeIf { it.isNotBlank() }
                    val existing = uid?.let { preExistingByUid[it] }
                    if (existing != null) {
                        // The same note, already on this device: the backup's version takes its
                        // place — no delete-then-reinsert churn, no tombstone, the local row id
                        // (what attachment rows reference) stays.
                        notesRepo.updateSyncedNote(
                            existing.copy(
                                title = title?.trim()?.takeIf { it.isNotEmpty() },
                                text = text.trim(),
                                textHtml = n.optStringOrNull("textHtml"),
                                categoryId = categoryId,
                                isStub = n.optBoolean("isStub", existing.isStub),
                                createdAt = n.optLong("createdAt", existing.createdAt),
                                updatedAt = n.optLong("updatedAt", existing.updatedAt),
                                originDeviceId = n.optStringOrNull("originDeviceId") ?: existing.originDeviceId,
                                originDeviceName = n.optStringOrNull("originDeviceName") ?: existing.originDeviceName
                            )
                        )
                        attachmentDao.restoreFromBackup(
                            NotesAttachments.RECORD_TYPE, existing.id, n.optJSONArray("attachments") ?: JSONArray()
                        )
                        return@insert existing.id
                    }

                    val newNoteId = notesRepo.addNote(
                        title = title,
                        text = text,
                        textHtml = n.optStringOrNull("textHtml"),
                        categoryId = categoryId,
                        // Preserved from the source device, not re-stamped to the time of this
                        // import. A re-stamped note would count as created after the backup (see the
                        // exportedAt comment above), so a second MERGE import of the same file would
                        // keep it and, where the file holds no uid to match it by, add a copy.
                        createdAt = n.optLong("createdAt", System.currentTimeMillis()),
                        isStub = n.optBoolean("isStub", false),
                        // Identity and provenance survive the round trip. A note that the backup
                        // holds without them gets a fresh uid and updatedAt, and no origin.
                        uid = uid,
                        updatedAtOverride = n.optLong("updatedAt").takeIf { n.has("updatedAt") },
                        originDeviceId = n.optStringOrNull("originDeviceId"),
                        originDeviceName = n.optStringOrNull("originDeviceName")
                    )
                    if (newNoteId > 0) {
                        attachmentDao.restoreFromBackup(
                            NotesAttachments.RECORD_TYPE, newNoteId, n.optJSONArray("attachments") ?: JSONArray()
                        )
                    }
                    newNoteId
                },
                // A row claimed by uid was just updated in place — it is the restored data now, and
                // removing it would both destroy the restore and tombstone a uid every paired phone
                // then deletes too.
                delete = { if (it.uid !in importedUids) notesRepo.deleteNoteById(it.id) }
            )
        }

        return "$notesCreated notes imported, $categoriesCreated new categories " +
            "(${importedCategories.length() - categoriesCreated} matched existing)"
    }
}

// Gson reflection over the whole data class, not a hand-maintained field list — a manual allowlist
// silently falls behind every time a new setting is added. onboardingCompleted is the one deliberate
// exclusion (device-local UI state, not portable user data — see its own doc comment): the export
// always says false, and restoreSettings does not write it. Mirrors vox-commander's
// CommanderExportHandler.
private fun NotesSettings.toJson(): JSONObject =
    JSONObject(VoxSettingsRoundTrip.toJson(copy(onboardingCompleted = false)))

/** Returns the defaults of [NotesSettings] where [this] doesn't parse as one: a value that Gson can't
 *  read into its field throws there, and [VoxSettingsRoundTrip] catches it. A missing key keeps its
 *  default and an unknown one is skipped, so a foreign object gives the defaults as well. A null
 *  under the key of a non-null String setting arrives as null, past Kotlin's types (see
 *  [VoxSettingsRoundTrip]'s doc): [NotesSettings.scanLlmLevel]/[NotesSettings.voiceLlmLevel] alone
 *  are coalesced back to their default, and for any other one copy() throws. */
private fun JSONObject.toNotesSettings(): NotesSettings =
    VoxSettingsRoundTrip.parseOrDefault(toString(), NotesSettings::class.java, NotesSettings()) { parsed ->
        parsed.copy(
            scanLlmLevel = parsed.scanLlmLevel ?: NotesSettings().scanLlmLevel,
            voiceLlmLevel = parsed.voiceLlmLevel ?: NotesSettings().voiceLlmLevel
        )
    }

private fun Category.toJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("name", name)
    put("colorArgb", colorArgb)
    put("position", position)
    put("createdAt", createdAt)
    put("isDefault", isDefault)
}

