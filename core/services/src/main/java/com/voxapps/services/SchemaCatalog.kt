package com.voxapps.services

import com.voxapps.logging.Logger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Every [RemoteSchema] this app actually loads, without anyone writing the list down.
 *
 * A [RemoteSchema] enters here by existing — each registry constructs one, which is the thing it
 * would do anyway — so "refresh the schemas" and "reset the schemas" mean *all of them* by
 * construction. A list typed out at each call site would miss any schema that nobody added to it.
 *
 * Only initialised schemas take part: an app links a module whose registry it never starts, and a
 * schema nothing has claimed is one this app does not read.
 */
object SchemaCatalog {

    private const val TAG = "SchemaCatalog"

    private val registered = CopyOnWriteArrayList<RemoteSchema<*>>()

    /** Held for a whole check. Two at once would write the same files side by side. */
    private val checking = Mutex()

    /** Held for each step that changes what is in force, and never over a request: [resetAll] runs
     *  on the main thread and must not wait for the network. */
    private val inForce = Any()

    /** How often [resetAll] ran. Read and written under [inForce]. */
    private var resets = 0

    internal fun register(schema: RemoteSchema<*>) {
        registered += schema
    }

    /** The schemas this app has claimed, in the order they were constructed. */
    fun all(): List<RemoteSchema<*>> = registered.filter { it.isInitialised }

    /**
     * Asks the repository for every schema, adopting whichever ones actually changed.
     *
     * Returns what happened per file so a caller can report it rather than guess — "3 updated, 2
     * unchanged, 1 unreachable" is a different message from "done".
     *
     * Checks run one after the other. A [resetAll] ends the one that runs and each that waits: the
     * user wants what the app shipped with, so nothing more is adopted or saved, and the files that
     * the check had not settled are missing from the answer.
     */
    suspend fun refreshAll(baseUrl: String): Map<String, RemoteSchema.Refreshed> {
        // Read ahead of the wait, so that a reset during it counts.
        val resetsBefore = synchronized(inForce) { resets }
        return checking.withLock {
            // Once per cycle, not once per schema: every file is covered by the same signed
            // manifest, so fetching it here costs its requests once for the whole refresh rather
            // than once a file.
            val manifest = SchemaSignature.fetchManifest(baseUrl)
            val results = linkedMapOf<String, RemoteSchema.Refreshed>()
            for (schema in all()) {
                results[schema.fileName] = schema.refresh(baseUrl, manifest) { step ->
                    synchronized(inForce) { if (resets == resetsBefore) step() else null }
                } ?: break
            }
            results
        }
    }

    /** Throws away every accepted copy, returning the app to what it shipped with, and ends a check
     *  that runs meanwhile — see [refreshAll]. */
    fun resetAll(): List<String> = synchronized(inForce) {
        resets++
        all().filter { it.resetToBundled() }.map { it.fileName }
    }

    /**
     * Deletes every saved copy, once.
     *
     * [RemoteSchema] takes a copy in `filesDir` for one that the repository served. A copy left by
     * an older scheme can also be one that the app wrote there from its assets, and nothing in the
     * file says which. Rather than label it wrongly, the app starts from what it shipped with; the
     * next check re-adopts anything the repository genuinely offers.
     *
     * [alreadyDone] is the caller's stored flag, and [markDone] records that this ran, so it happens
     * once per install rather than on every launch.
     */
    fun discardCopiesFromOlderScheme(alreadyDone: Boolean, markDone: () -> Unit) {
        if (alreadyDone) return
        val discarded = resetAll()
        if (discarded.isNotEmpty()) {
            Logger.log("Discarded copies left by an older scheme: $discarded", TAG)
        }
        markDone()
    }

    /** What is in force for each schema, for a screen that shows the user where they stand. */
    fun provenance(): List<Provenance> = all().map {
        Provenance(it.fileName, it.source, it.acceptedAt)
    }

    data class Provenance(
        val fileName: String,
        val source: RemoteSchema.Source,
        val acceptedAt: Long?
    )
}
