package com.voxapps.calendarapp.data

import androidx.room.Entity

/**
 * Records a locally-deleted entry's [uid] + [deletedAt] so a peer-to-peer sync can propagate the
 * deletion: the peer deletes its copy as it merges (see :core:datahygiene's merge helper). The merge
 * on this device does not look at its own tombstones, so a copy that the peer edited since the last
 * sync is inserted here again when it arrives ahead of that. Mirrors vox-expenses' ExpenseTombstone.
 * Kept as its own table rather than a soft-delete column on [CalendarEntry] so every existing
 * query/UI stays untouched.
 * Rows stay for good: [CalendarEntryDao.deleteStaleTombstones] can prune them past a retention
 * window, but nothing calls it.
 */
@Entity(tableName = "calendar_entry_tombstones", primaryKeys = ["uid"])
data class CalendarEntryTombstone(
    val uid: String,
    val deletedAt: Long
)
