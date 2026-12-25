package com.voxapps.ipc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.voxapps.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.coroutines.resume

/**
 * Vox Hub's data-portability client: requests a satellite's full settings+data as JSON
 * ([requestExport]) or pushes a previously-exported JSON blob back into one ([requestImport]).
 * Same ordered-broadcast request/reply shape as [VoxAppsDiscovery.ping], but with a longer timeout —
 * serializing/writing a full notes or expenses database is heavier than a plain handshake.
 */
object VoxDataTransferClient {

    private const val TAG = "VoxDataTransferClient"
    private const val DEFAULT_TIMEOUT_MS = 10_000L

    /** The least that a large import is waited for: the satellite writes each of its records before
     *  it answers. */
    private const val LARGE_IMPORT_TIMEOUT_MS = 30_000L

    /**
     * Asks a satellite for its export. A large one comes back as a file (see [VoxTextFile]), which
     * is read here, so [VoxResult.text] holds the export either way.
     */
    suspend fun requestExport(
        context: Context,
        packageName: String,
        scope: String = VoxIpc.EXPORT_SCOPE_BOTH,
        includeSecrets: Boolean = false,
        includePhotos: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? {
        val result = send(
            context, packageName,
            VoxCommand(
                op = VoxIpc.OP_EXPORT, exportScope = scope, includeSecrets = includeSecrets,
                includePhotos = includePhotos, acceptsTextUri = true
            ),
            timeoutMs
        )
        val uri = result?.textUri ?: return result
        return withContext(Dispatchers.IO) {
            try {
                result.copy(text = VoxTextFile.read(context, uri), textUri = null)
            } catch (e: Exception) {
                Logger.w(TAG, "Could not read the export of $packageName", e)
                VoxResult(ok = false, text = "Could not read the export: ${e.message}")
            }
        }
    }

    /** Hands a satellite an export to take back, a large one as a file (see [VoxTextFile]), which is
     *  gone again once the satellite has answered or its time is up. Where the caller stops waiting
     *  before that, the satellite may still be on its way to the file, so it stays for
     *  [VoxTextFile.discardLeftovers]. */
    suspend fun requestImport(
        context: Context,
        packageName: String,
        payloadJson: String,
        importMode: String = VoxIpc.IMPORT_MODE_MERGE,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? {
        withContext(Dispatchers.IO) { VoxTextFile.discardLeftovers(context) }
        if (!VoxTextFile.isTooLargeInline(payloadJson)) {
            val command = VoxCommand(op = VoxIpc.OP_IMPORT, text = payloadJson, importMode = importMode)
            return send(context, packageName, command, timeoutMs)
        }
        val staged = try {
            withContext(Dispatchers.IO) {
                VoxTextFile.stage(context, VoxStagedFile.IMPORT_DIR, payloadJson, packageName)
            }
        } catch (e: IOException) {
            Logger.w(TAG, "Could not stage the import for $packageName", e)
            return VoxResult(ok = false, text = "Could not hand over the import: ${e.message}")
        }
        val result = importByFile(payloadJson, importMode, staged.uri.toString()) { command ->
            send(context, packageName, command, maxOf(timeoutMs, LARGE_IMPORT_TIMEOUT_MS))
        }
        withContext(Dispatchers.IO) { staged.discard(context) }
        return result
    }

    /**
     * The exchange of a large import by itself, with the [send] handed in.
     *
     * A satellite that does not know [VoxCommand.textUri] finds no text and refuses the import with
     * its data as it was. Its answer then lacks [VoxResult.textUriRead], and the import goes out
     * once more as text where a transaction can hold that. A refusal by a satellite that did read
     * the file stands: it may have written a part of the records already.
     */
    internal suspend fun importByFile(
        payloadJson: String,
        importMode: String,
        fileUri: String,
        send: suspend (VoxCommand) -> VoxResult?
    ): VoxResult? {
        val result = send(VoxCommand(op = VoxIpc.OP_IMPORT, textUri = fileUri, importMode = importMode))
        if (result == null || result.ok || result.textUriRead) return result
        val asText = VoxCommand(op = VoxIpc.OP_IMPORT, text = payloadJson, importMode = importMode)
        return if (VoxTextFile.fitsOneTransaction(asText)) send(asText) else result
    }

    /**
     * Peer-to-peer sync, export side: asks a satellite for one PAGE of everything that's changed
     * since [since] (0/null for a first-ever sync with this peer), restricted by the app's own sync
     * level (Calendar has none) and [scopeNames] (container names — null means every entry, an empty
     * list none, and at the level ALL the list is ignored), forced to include [forcedUids] (the manual
     * push queue), sliced to [pageSize] records starting after [cursor] (null for the first page; the
     * reply's `SyncDeltaKeys.NEXT_CURSOR` names the next one, absent on the last page). See
     * [VoxIpc.OP_SYNC_EXPORT].
     */
    suspend fun requestSyncExport(
        context: Context,
        packageName: String,
        since: Long?,
        scopeNames: List<String>? = null,
        forcedUids: List<String>? = null,
        cursor: String? = null,
        pageSize: Int? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(
        context, packageName,
        VoxCommand(
            op = VoxIpc.OP_SYNC_EXPORT, since = since, scopeNames = scopeNames,
            uids = forcedUids, cursor = cursor, limit = pageSize
        ),
        timeoutMs
    )

    /**
     * Peer-to-peer sync, merge side: hands a satellite a delta page ([deltaJson], the same shape
     * [requestSyncExport] returns) to apply via insert-if-new / last-write-wins-by-updatedAt /
     * delete-on-tombstone — a row that the page does not name stays, while [requestImport] can delete
     * it. Inserted rows are stamped with [sourceDeviceId]/[sourceDeviceName] as their provenance. See
     * [VoxIpc.OP_SYNC_MERGE].
     */
    suspend fun requestSyncMerge(
        context: Context,
        packageName: String,
        deltaJson: String,
        sourceDeviceId: String? = null,
        sourceDeviceName: String? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(
        context, packageName,
        VoxCommand(
            op = VoxIpc.OP_SYNC_MERGE, text = deltaJson,
            sourceDeviceId = sourceDeviceId, sourceDeviceName = sourceDeviceName
        ),
        timeoutMs
    )

    /**
     * The paired devices Hub knows, for a satellite's "sync with device" picker — a JSON array of
     * `{peerId, label}` in the reply's [VoxResult.text]. See [VoxIpc.OP_LIST_SYNC_PEERS].
     */
    suspend fun requestSyncPeers(
        context: Context,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(context, VoxIpc.HUB_PACKAGE, VoxCommand(op = VoxIpc.OP_LIST_SYNC_PEERS), timeoutMs)

    /**
     * Queues [uids] of [sourcePackage]'s records for a one-time push to [peerId] — Hub attempts a
     * session with that peer immediately, best-effort, and a session forces the uids that its caller
     * found queued into its export. [VoxIpc.OP_ENQUEUE_PUSH] says when the queue is cleared.
     */
    suspend fun enqueueSyncPush(
        context: Context,
        peerId: String,
        sourcePackage: String,
        uids: List<String>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(
        context, VoxIpc.HUB_PACKAGE,
        VoxCommand(op = VoxIpc.OP_ENQUEUE_PUSH, peerId = peerId, sourcePackage = sourcePackage, uids = uids),
        timeoutMs
    )

    /**
     * Fetches a satellite's [VoxSatelliteSchema] — its call-count contract, prompt template, and
     * schema version — over the same request-response channel as [requestExport]/[requestImport].
     * Called from Commander's Integrations "Refresh" button (proactive, cached), not per voice
     * command. Returns null on timeout, unreachable satellite, or a malformed/missing-contract reply.
     */
    suspend fun requestSchema(
        context: Context,
        packageName: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxSatelliteSchema? {
        val result = send(context, packageName, VoxCommand(op = VoxIpc.OP_GET_SCHEMA), timeoutMs)
        if (result?.ok != true) return null
        return VoxSatelliteSchema.fromJson(result.text)
    }

    /**
     * Day-scoped read: reuses the existing [VoxIpc.OP_READ] channel with [VoxCommand.dateFrom]/
     * [VoxCommand.dateTo] set, rather than a new op — a satellite that doesn't understand day-scoped
     * reads just ignores the extra fields and returns its normal full-snapshot text. Used by Vox
     * Calendar's day-tap summary to ask Notes/Expenses for that day's records.
     */
    suspend fun requestDayRead(
        context: Context,
        packageName: String,
        dateFrom: Long,
        dateTo: Long,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(context, packageName, VoxCommand(op = VoxIpc.OP_READ, dateFrom = dateFrom, dateTo = dateTo), timeoutMs)

    /**
     * Generic escape hatch: sends an arbitrary [VoxCommand] as-is and returns the raw [VoxResult] —
     * used by callers (the VoxConnect Bridge) that need to forward a command built elsewhere rather
     * than construct one of the named shapes above. Every named function in this object could be
     * written in terms of this one; they aren't, purely so each call site keeps its specific
     * field-by-field signature instead of a raw [VoxCommand].
     */
    suspend fun sendCommand(
        context: Context,
        packageName: String,
        command: VoxCommand,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): VoxResult? = send(context, packageName, command, timeoutMs)

    /**
     * Fire-and-forget push: a satellite calls this the instant its own dynamic context (categories,
     * currency, language, or equivalent) changes, so Commander's cache is corrected immediately
     * instead of waiting for a manual Refresh. Not a request-response — no reply is expected or
     * awaited. See [VoxIpc.ACTION_SCHEMA_CHANGED].
     */
    fun pushSchemaChanged(context: Context, schema: VoxSatelliteSchema) {
        val intent = voxBroadcast(VoxIpc.ACTION_SCHEMA_CHANGED, VoxAppsDiscovery.COMMANDER_PACKAGE).apply {
            putExtra(VoxIpc.EXTRA_SCHEMA_PAYLOAD, schema.toJson())
            putExtra(VoxIpc.EXTRA_SOURCE_PACKAGE, context.packageName)
        }
        context.sendBroadcast(intent)
    }

    private suspend fun send(context: Context, packageName: String, command: VoxCommand, timeoutMs: Long): VoxResult? {
        // That voxBroadcast reaches a stopped app matters in both directions here: Hub reaching a
        // satellite for a scheduled sync, and a satellite reaching Hub for a manual push — Hub can
        // be stopped like any other app. See [VoxAppsDiscovery.ping]'s comment for what it does not
        // cover.
        val intent = voxBroadcast(VoxIpc.ACTION_COMMAND, packageName).apply {
            putExtra(VoxIpc.EXTRA_PAYLOAD, command.toJson())
        }
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    context.sendOrderedBroadcast(
                        intent,
                        null,
                        object : BroadcastReceiver() {
                            override fun onReceive(c: Context, i: Intent) {
                                if (cont.isActive) cont.resume(VoxResult.fromJson(resultData))
                            }
                        },
                        null,
                        0,
                        null,
                        null as Bundle?
                    )
                } catch (e: RuntimeException) {
                    // Android throws out of the send where the Intent does not fit into a binder
                    // transaction. Only an import carries its text as a file, see [requestImport].
                    Logger.w(TAG, "Could not send ${command.op} to $packageName", e)
                    cont.resume(VoxResult(ok = false, text = "Could not send the request: ${e.message}"))
                }
            }
        }
    }
}
