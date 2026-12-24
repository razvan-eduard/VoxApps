package com.voxapps.calendarapp.domain.reminders

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.voxapps.calendarapp.CalendarApplication
import com.voxapps.calendarapp.data.RecurrenceFrequency
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "ReminderReceiver"

/**
 * Handles two distinct triggers:
 *  - An alarm firing (explicit intent built by [ReminderScheduler], carrying reminder/entry ids):
 *    look up the entry and post a notification.
 *  - [Intent.ACTION_BOOT_COMPLETED] (implicit system broadcast, declared in the manifest): exact
 *    alarms are cleared on reboot, so the stored reminders are scheduled again.
 * Uses [goAsync] + a coroutine since DB access can't happen synchronously inside [onReceive].
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
                    rescheduleAll(context)
                } else {
                    fireReminder(context, intent)
                }
            } catch (e: Exception) {
                Logger.w(TAG, "Failed to handle reminder broadcast", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun fireReminder(context: Context, intent: Intent) {
        val container = (context.applicationContext as CalendarApplication).container
        val reminderId = ReminderScheduler.reminderIdFrom(intent)
        val entryId = ReminderScheduler.entryIdFrom(intent)
        if (reminderId < 0 || entryId < 0) return

        val entry = container.calendarRepository.getEntryById(entryId) ?: return
        val settings = container.settingsRepository.getSnapshot()
        ReminderNotifier.notify(context, container.languageManager, reminderId, entry, settings)

        // AlarmManager's own repeating alarms are inexact and take a fixed interval — for a recurring
        // entry, schedule the same reminder row again right after this one fires. "Now" is
        // approximately this occurrence's trigger time (start - offset) regardless of the offset's
        // size, since the offset cancels out of the search math in triggerAtMillis — padding it a
        // minute past "now" takes the search past the start that just fired. An occurrence that runs
        // longer than that minute is found again all the same (see
        // RecurrenceExpander.nextOccurrenceOnOrAfter). Its trigger has passed, so schedule() sets no
        // alarm, and the reminder is not armed again here.
        if (entry.recurrenceFrequency != RecurrenceFrequency.NONE) {
            val reminder = container.calendarRepository.getReminderById(reminderId) ?: return
            ReminderScheduler.schedule(context, reminder, entry, fromMillis = System.currentTimeMillis() + 60_000L)
        }
    }

    private suspend fun rescheduleAll(context: Context) {
        val container = (context.applicationContext as CalendarApplication).container
        val reminders = container.calendarRepository.getAllReminders()
        for (reminder in reminders) {
            val entry = container.calendarRepository.getEntryById(reminder.entryId) ?: continue
            ReminderScheduler.schedule(context, reminder, entry)
        }
    }
}
