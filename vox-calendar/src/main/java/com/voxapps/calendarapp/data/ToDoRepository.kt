package com.voxapps.calendarapp.data

import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import com.voxapps.design.color.VoxColorPalette
import com.voxapps.textmatch.FuzzyNameMatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Reads and writes to-do lists and their items (mirrors [CalendarRepository]'s role for calendar
 * entries). A to-do item IS a [CalendarEntry] row with [CalendarEntry.listId] set (see [ToDoItem]'s
 * doc comment), so creating/updating an item just creates/updates its own row directly, and a backup
 * restore, a device sync and a bulk action on the calendar grid write the same rows through
 * [CalendarRepository]. Reminder-affecting writes are delegated to [calendarRepository] (via
 * [CalendarRepository.updateEntry] and [CalendarRepository.deleteEntry]) so scheduling logic stays in
 * exactly one place; plain metadata writes (text, color, importance, comments, location, position,
 * done) go straight through [entryDao] since they never touch reminders and must NOT risk wiping them
 * (see [setItemDueDate]'s doc comment).
 */
class ToDoRepository(
    private val listDao: ToDoListDao,
    private val entryDao: CalendarEntryDao,
    private val calendarRepository: CalendarRepository
) {
    val lists: Flow<List<ToDoList>> = listDao.observeAll().distinctUntilChanged()

    fun itemsForList(listId: Long): Flow<List<ToDoItem>> =
        entryDao.observeForList(listId).map { entries -> entries.map { it.toToDoItem() } }
            .distinctUntilChanged()

    /** Every list's items keyed by list id, one stream — see [CalendarEntryDao.observeAllListItems]. */
    val allItems: Flow<Map<Long, List<ToDoItem>>> =
        entryDao.observeAllListItems()
            .map { entries -> entries.map { it.toToDoItem() }.groupBy { it.listId } }
            .distinctUntilChanged()

    suspend fun createList(title: String, layerId: Long): Long {
        val now = System.currentTimeMillis()
        val existingColors = lists.first().map { it.colorArgb }
        return listDao.insert(
            ToDoList(
                uid = UUID.randomUUID().toString(),
                title = title.trim(),
                colorArgb = VoxColorPalette.unusedOrRandomColor(existingColors),
                layerId = layerId,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun renameList(list: ToDoList, title: String) {
        listDao.update(list.copy(title = title.trim(), updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateListColor(list: ToDoList, colorArgb: Long) {
        listDao.update(list.copy(colorArgb = colorArgb, updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateListRoutineDays(
        list: ToDoList,
        daysMask: Int,
        today: java.time.LocalDate = java.time.LocalDate.now()
    ) {
        val clamped = daysMask and WeekdayMask.ALL
        // A routine switched on mid-day starts with TOMORROW's midnight — stamping today as already
        // reset keeps the very next wake from wiping checkmarks made earlier the same day.
        val lastResetDay = if (list.routineDaysMask == 0 && clamped != 0) {
            today.toEpochDay()
        } else {
            list.routineLastResetDay
        }
        listDao.update(
            list.copy(
                routineDaysMask = clamped,
                routineLastResetDay = lastResetDay,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    /**
     * The routine-list midnight reset (see [ToDoList.routineDaysMask]): for every routine list whose
     * mask contains [today]'s weekday and that hasn't reset today yet, clear every undated item's
     * done flag. Idempotent per local day via [ToDoList.routineLastResetDay], so the midnight worker
     * and the on-resume catch-up can both call it freely — whichever runs first does the work.
     * Returns true when at least one list was reset.
     */
    suspend fun resetRoutinesForToday(today: java.time.LocalDate = java.time.LocalDate.now()): Boolean {
        val epochDay = today.toEpochDay()
        var anyReset = false
        listDao.getAll().forEach { list ->
            if (list.routineDaysMask == 0) return@forEach
            if (!WeekdayMask.contains(list.routineDaysMask, today.dayOfWeek)) return@forEach
            if (list.routineLastResetDay >= epochDay) return@forEach
            entryDao.clearCompletedUndatedForList(list.id, System.currentTimeMillis())
            listDao.update(list.copy(routineLastResetDay = epochDay, updatedAt = System.currentTimeMillis()))
            anyReset = true
        }
        return anyReset
    }

    /** Deletes every item's underlying [CalendarEntry] row via [calendarRepository] (so reminders,
     *  tombstones, and attachments are cleaned up the same way any entry delete is), then the list
     *  itself. */
    suspend fun deleteList(list: ToDoList) {
        val items = entryDao.getForList(list.id)
        for (item in items) calendarRepository.deleteEntry(item)
        listDao.delete(list)
    }

    /** [atPosition] inserts before the existing item currently at that index (0 = start, size = end);
     *  `null` appends at the end. Every other item at or after the insertion point shifts down one.
     *  The index is taken as a [ToDoItem.position] value, so it is exact only while the positions
     *  have no gap: a delete that does not go through [deleteItem], such as a bulk delete on the
     *  calendar grid or a sync tombstone, leaves one. The append is therefore computed from the
     *  highest position in use rather than `existing.size`, which would let the new item land before
     *  the current last one. */
    suspend fun addItem(listId: Long, text: String, atPosition: Int? = null): Long {
        val now = System.currentTimeMillis()
        val list = listDao.getById(listId) ?: error("No such to-do list: $listId")
        val existing = entryDao.getForList(listId)
        val insertAt = atPosition?.coerceIn(0, existing.size) ?: ((existing.maxOfOrNull { it.position } ?: -1) + 1)
        for (item in existing) {
            if (item.position >= insertAt) entryDao.update(item.copy(position = item.position + 1, updatedAt = now))
        }
        return entryDao.insert(
            CalendarEntry(
                uid = UUID.randomUUID().toString(),
                type = CalendarEntryType.TASK,
                title = text.trim(),
                startMillis = null,
                allDay = false,
                completed = false,
                layerId = list.layerId,
                listId = listId,
                position = insertAt,
                colorArgb = VoxColorPalette.unusedOrRandomColor(existing.mapNotNull { it.colorArgb }),
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun updateItemText(item: ToDoItem, text: String) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(title = text.trim(), updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateItemColor(item: ToDoItem, colorArgb: Long) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(colorArgb = colorArgb, updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateItemImportant(item: ToDoItem, isImportant: Boolean) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(isImportant = isImportant, updatedAt = System.currentTimeMillis()))
    }

    /** A single item by id, or null when it doesn't exist or isn't a to-do row. */
    suspend fun getItem(id: Long): ToDoItem? =
        entryDao.getById(id)?.takeIf { it.listId != null }?.toToDoItem()

    suspend fun updateItemLocation(item: ToDoItem, location: String?) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(location = location?.trim()?.takeIf { it.isNotEmpty() }, updatedAt = System.currentTimeMillis()))
    }

    suspend fun toggleDone(item: ToDoItem) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(completed = !entry.completed, updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateItemComments(item: ToDoItem, comments: String?) {
        val entry = entryDao.getById(item.id) ?: return
        entryDao.update(entry.copy(comments = comments?.trim()?.takeIf { it.isNotEmpty() }, updatedAt = System.currentTimeMillis()))
    }

    /**
     * Drops a row that was created for an editor and never named.
     *
     * A row exists from the moment "+" is tapped, because the inline editor edits a stored item
     * rather than a draft. Leaving without naming it therefore has to remove it, or the list keeps a
     * line nobody can identify and nobody chose to make.
     *
     * Runs on the repository's own scope rather than a screen's: the cleanup is triggered by the
     * screen going away, and a coroutine launched on something already leaving takes the delete with
     * it — the row survives exactly when the user most expects it not to.
     */
    fun discardIfUnnamed(item: ToDoItem) {
        if (item.text.isNotEmpty()) return
        ownScope.launch { deleteItem(item) }
    }

    private val ownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Renormalizes the remaining items' [ToDoItem.position] to a contiguous 0-based sequence after
     *  the delete — otherwise a gap is left in [item]'s place, which throws off a later [addItem] at a
     *  given index and any code that assumes positions and list size stay in lockstep. */
    suspend fun deleteItem(item: ToDoItem) {
        val entry = entryDao.getById(item.id) ?: return
        calendarRepository.deleteEntry(entry)
        val now = System.currentTimeMillis()
        entryDao.getForList(item.listId).forEachIndexed { index, remaining ->
            if (remaining.position != index) entryDao.update(remaining.copy(position = index, updatedAt = now))
        }
    }

    /** [orderedItems] is the full item list for one [ToDoList] in its new desired order; persists
     *  0-based [ToDoItem.position] for each. */
    suspend fun reorderItems(orderedItems: List<ToDoItem>) {
        orderedItems.forEachIndexed { index, item ->
            if (item.position != index) {
                val entry = entryDao.getById(item.id) ?: return@forEachIndexed
                entryDao.update(entry.copy(position = index, updatedAt = System.currentTimeMillis()))
            }
        }
    }

    /**
     * Sets/clears [ToDoItem.dueMillis] directly on the item's own row (`null` clears it). Goes through
     * [calendarRepository] (not a raw DAO update) so [CalendarRepository.updateEntry]'s reminder
     * scheduling reacts to the date change — but re-supplies the item's CURRENT reminder offsets
     * rather than an empty list, since [CalendarRepository.updateEntry] always replaces reminders
     * wholesale from whatever offsets list is passed in; passing `emptyList()` here would silently
     * wipe any reminder the user already set on this item.
     */
    suspend fun setItemDueDate(item: ToDoItem, dueMillis: Long?, list: ToDoList) {
        val entry = entryDao.getById(item.id) ?: return
        val currentOffsets = calendarRepository.getRemindersForEntry(item.id).map { it.offsetMinutesBefore }
        calendarRepository.updateEntry(entry.copy(startMillis = dueMillis), emptyList(), currentOffsets)
    }

    suspend fun getReminderOffsetsForItem(item: ToDoItem): List<Int> =
        calendarRepository.getRemindersForEntry(item.id).map { it.offsetMinutesBefore }

    suspend fun setItemReminders(item: ToDoItem, offsetsMinutes: List<Int>) {
        val entry = entryDao.getById(item.id) ?: return
        calendarRepository.updateEntry(entry, emptyList(), offsetsMinutes)
    }

    /**
     * Headless item insert from a parsed voice/LLM/scan result: resolves the spoken/suggested list
     * name (exact match, then fuzzy match via the shared `:core:textmatch` resolver — same algorithm
     * [CalendarRepository.addParsedEntry] uses for layer resolution) or falls back to the
     * most-recently-created list ([ToDoListDao.observeAll] is `ORDER BY createdAt DESC`, so
     * `lists.first()` is exactly that) — auto-creating a single bootstrap list if none exist yet at
     * all (a one-time act, not a repeated fuzzy-miss action, so safe to do unconditionally rather than
     * gating behind a setting). Creates the item, and — only if a date was actually given — attaches
     * it via [setItemDueDate].
     */
    suspend fun addParsedItem(spokenListName: String?, text: String, dueMillis: Long?, defaultLayerId: Long?): Long {
        val existingLists = lists.first()
        val list = if (existingLists.isEmpty()) {
            val layers = calendarRepository.layersSnapshot()
            val layerId = defaultLayerId ?: layers.firstOrNull { it.isDefault }?.id ?: layers.firstOrNull()?.id
                ?: error("No calendar layer exists to assign this to-do list to")
            val title = spokenListName?.trim()?.takeIf { it.isNotEmpty() } ?: "Tasks"
            val newListId = createList(title, layerId)
            listDao.getById(newListId) ?: error("Failed to create bootstrap to-do list")
        } else {
            val resolved = FuzzyNameMatcher.resolve(
                spokenName = spokenListName,
                candidates = existingLists.map { FuzzyNameMatcher.Candidate(it.id, it.title) },
                defaultId = existingLists.first().id
            )
            existingLists.firstOrNull { it.id == resolved.id } ?: existingLists.first()
        }
        val itemId = addItem(list.id, text)
        if (dueMillis != null) {
            val item = entryDao.getForList(list.id).first { it.id == itemId }.toToDoItem()
            setItemDueDate(item, dueMillis, list)
        }
        return itemId
    }
}

/** Public so callers outside [ToDoRepository] (e.g. `CalendarScreen`, drawing a to-do-flavored grid
 *  row with the to-do list's own chip) can map a raw [CalendarEntry] to the view-model the to-do UI
 *  expects, without duplicating the mapping. */
fun CalendarEntry.toToDoItem(): ToDoItem = ToDoItem(
    id = id,
    listId = listId ?: error("CalendarEntry $id has no listId — not a to-do item"),
    text = title,
    position = position,
    colorArgb = colorArgb ?: 0xFF9E9E9EL,
    dueMillis = startMillis,
    done = completed,
    isImportant = isImportant,
    comments = comments,
    location = location,
    createdAt = createdAt,
    updatedAt = updatedAt
)
