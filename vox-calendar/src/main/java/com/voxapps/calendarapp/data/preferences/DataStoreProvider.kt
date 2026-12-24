package com.voxapps.calendarapp.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.voxapps.preferences.VoxDataStore

/**
 * This app's settings store. Only the name lives here; the instance-per-file caching is in
 * [VoxDataStore], which every app uses.
 *
 * STORE_NAME is the on-disk identity of the user's settings and must never change.
 */
object DataStoreProvider {
    private const val STORE_NAME = "vox_calendar_settings"

    fun get(context: Context): DataStore<Preferences> = VoxDataStore.get(context, STORE_NAME)
}
