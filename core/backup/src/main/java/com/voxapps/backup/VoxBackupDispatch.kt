package com.voxapps.backup

import android.content.BroadcastReceiver
import com.voxapps.ipc.VoxResult
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TAG = "VoxBackupDispatch"

/**
 * Runs the `OP_EXPORT` or `OP_IMPORT` work of a `VoxCommandReceiver` in the background and answers
 * the broadcast with its result: `goAsync()`, a coroutine on [Dispatchers.IO], and `finish()` on
 * every way out. Only these two ops go through here; for their other asynchronous ones (`OP_READ`,
 * `OP_SYNC_EXPORT`, etc.) the receivers write the shape out by hand, without the catch below.
 *
 * Must use the [android.content.BroadcastReceiver.PendingResult]'s own `setResultData`, not the
 * inherited `BroadcastReceiver.setResult()` — the latter throws once called outside `onReceive()`'s
 * synchronous window, which `goAsync()`'s whole point is to let this do.
 */
object VoxBackupDispatch {
    fun dispatch(receiver: BroadcastReceiver, block: suspend () -> VoxResult) {
        val pending = receiver.goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                pending.setResultData(block().toJson())
            } catch (e: Exception) {
                // [block] parses peer-supplied JSON and writes to Room, so it genuinely can throw
                // (malformed payload, constraint violation). Without this catch the exception
                // escapes an ad-hoc scope that has no CoroutineExceptionHandler, reaching the
                // default uncaught handler and killing the whole app process — while the caller
                // just sees a timeout with no idea why. Answer with a failed result instead.
                Logger.w(TAG, "Backup IPC failed", e)
                runCatching { pending.setResultData(VoxResult(ok = false, text = e.message ?: "Backup operation failed").toJson()) }
            } finally {
                pending.finish()
            }
        }
    }
}
