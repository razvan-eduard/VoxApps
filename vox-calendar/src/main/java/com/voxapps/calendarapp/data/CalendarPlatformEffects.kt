package com.voxapps.calendarapp.data

import android.content.Context
import com.voxapps.attachments.AttachmentFileStore
import com.voxapps.calendarapp.domain.reminders.ReminderScheduler

/**
 * The two things [CalendarRepository] does that aren't database work: arming AlarmManager for an
 * entry's reminders, and deleting an attachment's file from disk.
 *
 * They sit behind an interface so that the repository's write paths do not reach into Android
 * themselves. A test passes a fake and can assert on the reminder it is asked to schedule; with a
 * direct call of `ReminderScheduler.schedule`, a fixture entry would need a `startMillis` in the
 * past, where the scheduler returns at its own trigger-time check before touching a real
 * AlarmManager.
 *
 * Kept as one small interface rather than split into per-concern use cases: these are side effects
 * the repository fires as it writes, not operations a caller composes, so all it takes is a seam to
 * substitute — not a new layer.
 */
interface CalendarPlatformEffects {
    fun scheduleReminder(reminder: CalendarReminder, entry: CalendarEntry)
    fun cancelReminder(reminderId: Long)

    /** Best-effort; the caller treats a failure as non-fatal and never rolls back the DB delete. */
    fun deleteAttachmentFile(dirName: String, fileName: String)
}

/** The real implementation, and [CalendarRepository]'s default. */
class AndroidCalendarPlatformEffects(private val context: Context) : CalendarPlatformEffects {
    override fun scheduleReminder(reminder: CalendarReminder, entry: CalendarEntry) =
        ReminderScheduler.schedule(context, reminder, entry)

    override fun cancelReminder(reminderId: Long) =
        ReminderScheduler.cancel(context, reminderId)

    override fun deleteAttachmentFile(dirName: String, fileName: String) =
        AttachmentFileStore.delete(context, dirName, fileName)
}
