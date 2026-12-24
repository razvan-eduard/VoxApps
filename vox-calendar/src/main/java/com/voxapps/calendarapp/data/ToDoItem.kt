package com.voxapps.calendarapp.data

/**
 * One checkable step within a [ToDoList] — a plain view-model, NOT a Room entity: it's a projection
 * of a [CalendarEntry] row with [CalendarEntry.listId] set, mapped by [toToDoItem]. A to-do item has
 * no table of its own: its due date is that row's [CalendarEntry.startMillis], and its reminders
 * hang off that row like any other entry's. [id] is the underlying [CalendarEntry.id]. [colorArgb]
 * is the item's own per-item chip color, independent of the parent list's color, assigned from the
 * shared `VoxColorPalette` on creation.
 */
data class ToDoItem(
    val id: Long,
    val listId: Long,
    val text: String,
    val position: Int = 0,
    val colorArgb: Long,
    val dueMillis: Long? = null,
    val done: Boolean = false,
    val isImportant: Boolean = false,
    val comments: String? = null,
    val location: String? = null,
    val createdAt: Long,
    val updatedAt: Long
)
