package com.voxapps.notes.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.voxapps.schema.VoxExtractionSchema
import java.util.UUID

/**
 * A single note. [categoryId] is null when the note is uncategorized. Deleting a category moves its
 * notes to the fallback category, or clears their [categoryId] where there is none. That is done in
 * code (NotesRepository.deleteCategory) rather than via a DB foreign key, which could clear the
 * column but not pick the fallback row.
 *
 * Annotated `@VoxExtractionSchema` for uniformity with Expenses/Calendar, though nothing reads the
 * schema generated from it: the model pass over a spoken or scanned note answers in the shape of
 * [com.voxapps.notes.domain.llm.NoteScanCleanupResultParser.Cleaned], not of this class.
 *
 * [uid]/[updatedAt] back the peer-to-peer sync merge (see :core:datahygiene's merge helper), mirroring
 * Expense's identical pair — see that entity's doc comment for the full rationale. NotesDatabase's
 * MIGRATION_2_3 gives both to the rows it finds.
 *
 * [isStub] mirrors Expense.isStub: set on the note that stands in for a scan whose LLM cleanup
 * failed or gave no usable text, when the scanned image is kept per the
 * NotesSettings.scanImageRetention setting — [text] is `""` in that case, [title] asks for a manual
 * review, and the photo is the note's only content until the user edits it. NotesDatabase's
 * MIGRATION_4_5 sets it to `false` on the rows it finds.
 */
@Entity(
    tableName = "notes",
    indices = [Index("categoryId"), Index(value = ["uid"], unique = true)]
)
@VoxExtractionSchema(version = 1)
data class Note(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uid: String = UUID.randomUUID().toString(),
    val title: String? = null,
    val text: String,
    /** The same text with its formatting, as HTML — null for a note that no editor has saved, such as
     *  a spoken or a scanned one; the editor stores it for unstyled text too. The plain [text] stays
     *  the record that the widget, voice and scan capture, the model prompts and the IPC reads go by;
     *  this column is there so the editor, and the card of a note with media in its body, can give
     *  back what was styled. */
    val textHtml: String? = null,
    val createdAt: Long,
    @ColumnInfo(name = "categoryId") val categoryId: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val isStub: Boolean = false,

    /**
     * Which paired device this record arrived from, or null for one made here.
     *
     * Stamped when a peer-to-peer sync merge INSERTS the row, and rewritten by no later merge —
     * an update from the peer changes what the record says, not where it came from, and the stamp
     * itself never travels on the sync wire. A backup does carry it, and a restore puts the
     * backup's stamp back. [originDeviceName] is the peer's self-declared display name at stamp
     * time, denormalized so that showing it needs no registry lookup.
     */
    val originDeviceId: String? = null,
    val originDeviceName: String? = null
)
