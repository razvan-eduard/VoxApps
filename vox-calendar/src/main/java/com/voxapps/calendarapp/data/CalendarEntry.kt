package com.voxapps.calendarapp.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class CalendarEntryType { EVENT, TASK }

/** Deliberately minimal — no RRULE engine, no per-occurrence rows. See [RecurrenceExpander]. */
enum class RecurrenceFrequency { NONE, DAILY, WEEKLY, MONTHLY, YEARLY }

/**
 * A single Event, Task, or to-do checklist item — the one record type this app models (see
 * [CalendarEntryType]). [title] is the only field the editor insists on. [layerId] is a plain non-FK
 * column like `Note.categoryId`/`Expense.categoryId`, but unlike those it is non-nullable: every
 * entry belongs to exactly one layer, and deleting a layer either moves its entries to the Main
 * calendar or deletes them with it (see [CalendarRepository.deleteLayer]) rather than orphaning them.
 * [uid] is the entry's identity outside this table: the ICS `UID`, and what a device sync, a
 * subscription sync and a backup restore match rows by. An entry created here gets a random UUID, an
 * imported one keeps the UID of its file. [endMillis] is null where no end is set. An all-day entry
 * has its [startMillis], and its [endMillis] if it has one, at the start of a day. [startMillis]
 * itself is nullable only because a to-do checklist item ([listId] != null) frequently has no due
 * date at all — a plain Event/Task gets one from the editor, from a parsed reply and from an ICS
 * file. [completed] only has meaning for [CalendarEntryType.TASK] and to-do items.
 * [recurrenceInterval] is the step count between occurrences (e.g. 2 + WEEKLY = every 2 weeks); 1,
 * the default, is every single period. [recurrenceDaysMask] (see [WeekdayMask]) narrows a WEEKLY
 * recurrence to an explicit set of weekdays (e.g. Mon–Fri); 0 leaves it on the weekday of the start
 * date, and every other frequency ignores the mask.
 *
 * [listId]/[position]/[comments]/[colorArgb] are the to-do-specific fields (null/default for a plain
 * Event/Task): a row with [listId] != null is a checklist item belonging to that `todo_lists` row —
 * [position] orders it within the list, [colorArgb] is its own per-item chip color (a plain entry
 * shows its layer's color), [comments] is a free-text note. [isImportant] is not one of them: the
 * editor sets it on an ordinary Event/Task too.
 *
 * [individualReminderOffsetsMinutes] (see [ReminderOffsetsCodec]) is this entry's own reminder choice,
 * stored even while its calendar's [CalendarLayer.reminderOffsetsMinutes] is overriding what's
 * actually scheduled — see [CalendarRepository.effectiveOffsetsFor]. Never read directly for
 * scheduling; only the effective (calendar-overrides-item) result ever reaches [CalendarReminder].
 */
@Entity(
    tableName = "calendar_entries",
    indices = [Index("layerId"), Index("startMillis"), Index("listId")]
)
data class CalendarEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uid: String,
    val type: CalendarEntryType,
    val title: String,
    val description: String? = null,
    val location: String? = null,
    val startMillis: Long?,
    val endMillis: Long? = null,
    val allDay: Boolean = false,
    val completed: Boolean = false,
    val recurrenceFrequency: RecurrenceFrequency = RecurrenceFrequency.NONE,
    val recurrenceInterval: Int = 1,
    val recurrenceUntilMillis: Long? = null,
    val recurrenceDaysMask: Int = 0,
    @ColumnInfo(name = "layerId") val layerId: Long,
    val isImportant: Boolean = false,
    val comments: String? = null,
    @ColumnInfo(name = "listId") val listId: Long? = null,
    val position: Int = 0,
    val colorArgb: Long? = null,
    /**
     * Which paired device this record arrived from, or null for one made here.
     *
     * Stamped when a peer-to-peer sync merge INSERTS the row. A later merge never rewrites it — an
     * update from the peer changes what the record says, not where it came from — and the stamp
     * itself never travels on the sync wire. A backup carries it, and a restore writes it back.
     * [originDeviceName] is the peer's self-declared display name at stamp time, a copy that needs no
     * lookup in the registry of paired devices, which Vox Hub holds. No list or filter of this app
     * reads the stamp.
     */
    val originDeviceId: String? = null,
    val originDeviceName: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val individualReminderOffsetsMinutes: String? = null
)
