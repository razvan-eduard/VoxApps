package com.voxapps.expenses.data

import androidx.room.Entity

/**
 * Records a locally-deleted expense's [uid] + [deletedAt] so a peer-to-peer sync can propagate the
 * deletion: the peer deletes its copy as it merges (see :core:datahygiene's merge helper). The merge
 * on this device does not look at its own tombstones, so a copy that the peer edited since the last
 * sync is inserted here again when it arrives ahead of that. Kept as its own table rather than a
 * soft-delete column on [Expense] so that no query or UI has to leave deleted rows out — only sync
 * code ever reads this table. Rows stay for good: [ExpenseDao.deleteStaleTombstones] can prune those
 * past a retention window, but nothing calls it.
 */
@Entity(tableName = "expense_tombstones", primaryKeys = ["uid"])
data class ExpenseTombstone(
    val uid: String,
    val deletedAt: Long
)
