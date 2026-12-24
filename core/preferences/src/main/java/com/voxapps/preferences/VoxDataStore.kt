package com.voxapps.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import java.io.File

/**
 * The one place a preferences [DataStore] is created, for every app in the repo.
 *
 * The usual `by preferencesDataStore(name = ...)` delegate can't be shared, because the delegate
 * *is* the per-store singleton: it has to be declared once per store, at file scope, with the name
 * fixed at compile time. Taking the name as a parameter means holding the instances here instead.
 *
 * DataStore enforces that a given file is backed by at most one instance per process and throws if
 * that is violated, so the caching below is not an optimisation — it is the invariant the delegate
 * form provides structurally. [stores] is guarded because [get] is reachable from whichever
 * thread first touches settings (an app's `init`, a widget's update, a headless IPC receiver), and
 * two racing callers must not each build one.
 */
object VoxDataStore {
    private val stores = HashMap<String, DataStore<Preferences>>()

    /** The dispatcher of every store: its file work and the whole of its read path. */
    private val dispatcher = Dispatchers.IO

    /** Matches the delegate's own scope: IO for the file work, SupervisorJob so one store's failure
     *  can't cancel another's. Process-lifetime by design — these are never disposed. */
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    /**
     * @param name the store's file name, without extension — e.g. `"vox_notes_settings"`. Must stay
     *   stable across releases: it is the on-disk identity of the user's settings.
     */
    fun get(context: Context, name: String): DataStore<Preferences> {
        val appContext = context.applicationContext
        return synchronized(stores) {
            stores.getOrPut(name) { create { appContext.preferencesDataStoreFile(name) } }
        }
    }

    /** Builds the store of one file. [get] adds the one-instance-per-file caching on top. */
    internal fun create(produceFile: () -> File): DataStore<Preferences> =
        StoreDispatcherReads(
            PreferenceDataStoreFactory.create(scope = scope, produceFile = produceFile),
            dispatcher
        )

    /**
     * Runs the read path of [delegate] on [dispatcher], whatever context collects [data].
     *
     * A collection of the bare store's `data` takes the store's init lock in the collector's own
     * context, and resumes there with the lock still held. A collector on the main dispatcher then
     * needs the main thread to release the lock, and a `runBlocking` read on that thread, waiting
     * for the same lock, never yields it. Behind `flowOn` the lock is held, and waited for, only by
     * coroutines of [dispatcher]; the collector receives values and nothing else.
     *
     * `conflate` keeps [data] what the bare store's flow is: the latest state, with no queue of
     * older ones for a slow collector.
     */
    private class StoreDispatcherReads(
        private val delegate: DataStore<Preferences>,
        dispatcher: CoroutineDispatcher
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> = delegate.data.flowOn(dispatcher).conflate()

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            delegate.updateData(transform)
    }
}
