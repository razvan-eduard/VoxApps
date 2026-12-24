package com.voxapps.expenses.receiver

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.voxapps.expenses.data.preferences.DataStoreProvider
import kotlinx.coroutines.flow.first
import org.json.JSONArray

/**
 * Tracks which notifications [PaymentNotificationListenerService] is done with, so its
 * `onListenerConnected()` catch-up (`getActiveNotifications()`, for notifications posted while the
 * service process was killed, as the background-app hibernation of some OEMs does) doesn't process
 * a still-visible notification again. The service makes the mark for one it settled itself, and
 * [LlmResultReceiver] for one that Commander was asked about, once the answer arrives. An error
 * reply is no answer and leaves no mark.
 *
 * Keyed on the notification's key *and* a fingerprint of what was actually read from it, not the key
 * alone. A key survives an in-place update: a wallet can post a placeholder that names no merchant
 * and then update the same notification with the payment itself. Keyed on the bare key, the mark of
 * the placeholder would make that update invisible, and the record would be stuck with whatever the
 * placeholder could read. A key paired with its content lets a same-key repost through when the
 * content actually changed, while still deduping a genuine repost of the same message (a ranking
 * change, a rebind) whose content is identical. An update that gets through can belong to a payment
 * that is filed or queued already; that question is the capture flow's, see
 * [com.voxapps.expenses.domain.llm.NotificationExpenseFlow].
 *
 * Stored as an ordered JSON array (oldest first) rather than a DataStore string-set, so it can be
 * FIFO-capped at [MAX_KEYS] — a plain string-set has no defined iteration order to evict by.
 */
class ProcessedNotificationKeysStore(context: Context) {

    private val dataStore = DataStoreProvider.get(context)

    private object Keys {
        val PROCESSED_KEYS = stringPreferencesKey("processed_notification_keys")
    }

    suspend fun isProcessed(key: String, contentHash: Int): Boolean =
        decode(dataStore.data.first()[Keys.PROCESSED_KEYS]).contains(entryFor(key, contentHash))

    suspend fun markProcessed(key: String, contentHash: Int) {
        dataStore.edit {
            val updated = (decode(it[Keys.PROCESSED_KEYS]) + entryFor(key, contentHash)).takeLast(MAX_KEYS)
            it[Keys.PROCESSED_KEYS] = JSONArray(updated).toString()
        }
    }

    // The fingerprint is an Int and holds no "#", so a plain join is unambiguous without needing to
    // escape either side, also where the key holds one: Android composes it from the package name,
    // an app-chosen tag and more (see StatusBarNotification.getKey()).
    private fun entryFor(key: String, contentHash: Int) = "$key#$contentHash"

    /** Wipes the whole processed-keys history, after which every payment notification still in the
     *  shade counts as unseen. Nothing calls it: the "force-check notifications" settings button
     *  wipes nothing, it passes the guard for its one run, see
     *  [PaymentNotificationListenerService.forceRecheckNow]. */
    suspend fun clearAll() {
        dataStore.edit { it[Keys.PROCESSED_KEYS] = JSONArray(emptyList<String>()).toString() }
    }

    private fun decode(json: String?): List<String> {
        if (json == null) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).map { array.getString(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val MAX_KEYS = 100
    }
}
