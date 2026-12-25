package com.voxapps.backup

import android.content.BroadcastReceiver
import android.content.Context
import com.voxapps.ipc.VoxCommand
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxResult
import com.voxapps.ipc.VoxStagedFile
import com.voxapps.ipc.VoxTextFile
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
 *
 * A text that is too large for a broadcast travels as a file in both directions, see [VoxTextFile]:
 * that of an import is read here ahead of the work, and that of an export written after it.
 */
object VoxBackupDispatch {
    /** [block] gets the text of the command, which is the payload of an import and empty for an
     *  export. */
    fun dispatch(
        receiver: BroadcastReceiver,
        context: Context,
        command: VoxCommand,
        block: suspend (text: String) -> VoxResult
    ) {
        val pending = receiver.goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                pending.setResultData(answer(context, command, block).toJson())
            } finally {
                pending.finish()
            }
        }
    }

    internal suspend fun answer(
        context: Context,
        command: VoxCommand,
        block: suspend (text: String) -> VoxResult
    ): VoxResult {
        VoxTextFile.discardLeftovers(context)
        val text = try {
            VoxTextFile.textOf(context, command)
        } catch (e: Exception) {
            // Without the mark that the file was read, so the sender can try the text itself.
            Logger.w(TAG, "Could not read the text of ${command.op}", e)
            return VoxResult(ok = false, text = e.message ?: "Could not read the text")
        }
        val result = try {
            block(text)
        } catch (e: Exception) {
            // [block] parses peer-supplied JSON and writes to Room, so it genuinely can throw
            // (malformed payload, constraint violation). Without this catch the exception
            // escapes an ad-hoc scope that has no CoroutineExceptionHandler, reaching the
            // default uncaught handler and killing the whole app process — while the caller
            // just sees a timeout with no idea why. Answer with a failed result instead.
            Logger.w(TAG, "Backup IPC failed", e)
            VoxResult(ok = false, text = e.message ?: "Backup operation failed")
        }
        return asItFits(context, command, result.copy(textUriRead = command.textUri != null))
    }

    /**
     * [result] with its text in a file where it is too large for the answer and the sender of
     * [command] reads files. The right to read it goes to Hub, which is the only sender of an
     * export. Where the file cannot be written, the text goes back inside the answer, as it does to
     * a sender that reads no files.
     */
    internal fun asItFits(context: Context, command: VoxCommand, result: VoxResult): VoxResult {
        if (!command.acceptsTextUri || !VoxTextFile.isTooLargeInline(result.text)) return result
        return try {
            val staged = VoxTextFile.stage(context, VoxStagedFile.EXPORT_DIR, result.text, VoxIpc.HUB_PACKAGE)
            result.copy(text = "", textUri = staged.uri.toString())
        } catch (e: Exception) {
            Logger.w(TAG, "Could not hand the export over as a file", e)
            result
        }
    }
}
