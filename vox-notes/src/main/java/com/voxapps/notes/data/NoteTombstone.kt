package com.voxapps.notes.data

import androidx.room.Entity

/**
 * Records a locally-deleted note's [uid] + [deletedAt] so a peer-to-peer sync can propagate the
 * deletion: the peer deletes its copy as it merges (see :core:datahygiene's merge helper). The merge
 * on this device does not look at its own tombstones, so a copy that the peer edited since the last
 * sync is inserted here again when it arrives ahead of that. Mirrors vox-expenses' ExpenseTombstone.
 * Kept as its own table rather than a soft-delete column on [Note] so that no query or UI has to
 * leave deleted rows out. Rows stay for good: [NoteDao.deleteStaleTombstones] can prune those past a
 * retention window, but nothing calls it.
 */
@Entity(tableName = "note_tombstones", primaryKeys = ["uid"])
data class NoteTombstone(
    val uid: String,
    val deletedAt: Long
)
