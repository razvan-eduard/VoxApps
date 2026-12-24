package com.voxapps.expenses.domain.llm

import com.voxapps.expenses.data.ExpensesAttachments
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.voxapps.ipc.VoxAppsDiscovery
import com.voxapps.ipc.VoxCapabilityClient
import com.voxapps.logging.Logger
import java.io.File

private const val TAG = "MultimodalAttachmentResolver"
private const val EXPENSES_FILE_PROVIDER_AUTHORITY = com.voxapps.expenses.data.ExpensesAttachments.FILE_PROVIDER_AUTHORITY

/**
 * Turns a staged photo into a content:// URI Commander can read, for a request of
 * [ExpenseScanCleanupRequestSender] to carry beside the OCR text. [resolve] takes the downscaled
 * copy of a receipt image, where one stands beside it (`filesDir/receipts/<name>_ai.jpg`, see
 * [aiCopyFileName]), deliberately *not* the full-resolution `<name>.jpg` used for the receipt
 * record. The "Retry cleanup" banner of [com.voxapps.expenses.ui.ExpenseEditScreen] calls it for a
 * stub that has a receipt image and no attachments. [resolveArbitraryFile] takes a file as it is.
 *
 * Gated on both the caller's own toggle (`attachEnabled` — Expenses' `attachPhotoOnScan` or
 * `attachPhotoOnRetry` setting, which the caller reads and passes in) and the configured engine
 * actually being multimodal. The OCR text goes into the request whatever this returns; it only
 * decides whether the photo is *additionally* attached. Fails safe to null on any error (toggle off,
 * unreachable Commander, missing file, grant failure), and the request then carries the text alone.
 */
object MultimodalAttachmentResolver {
    /** `rec_<uuid>.jpg` -> `rec_<uuid>_ai.jpg` — mirrors the existing `.txt` sibling-file convention
     *  ([com.voxapps.expenses.receiver.OcrResultReceiver] already names the OCR-text sibling this way). */
    fun aiCopyFileName(imageName: String): String = imageName.substringBeforeLast('.') + "_ai.jpg"

    suspend fun resolve(context: Context, imageName: String?, attachEnabled: Boolean): String? {
        if (!attachEnabled || imageName == null) return null
        val file = File(File(context.filesDir, ExpensesAttachments.RECEIPTS_DIR), aiCopyFileName(imageName))
        if (!file.exists()) return null // no downscaled copy stands beside this receipt
        return grantToCommander(context, file)
    }

    /** Same idea as [resolve], but for a file that is sent as it is rather than as a downscaled
     *  copy: an attachment (see :core:attachments) has no `_ai.jpg` beside it, and for a receipt
     *  image that is rescanned none is looked for. Every caller but the banner named above comes
     *  through here. */
    suspend fun resolveArbitraryFile(context: Context, dirName: String, fileName: String, attachEnabled: Boolean): String? {
        if (!attachEnabled) return null
        val file = File(File(context.filesDir, dirName), fileName)
        if (!file.exists()) return null
        return grantToCommander(context, file)
    }

    private suspend fun grantToCommander(context: Context, file: File): String? {
        if (!VoxCapabilityClient.isMultimodal(context)) return null
        return try {
            val uri = FileProvider.getUriForFile(context, EXPENSES_FILE_PROVIDER_AUTHORITY, file)
            context.grantUriPermission(VoxAppsDiscovery.COMMANDER_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            uri.toString()
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to grant Commander access to the attachment image", e)
            null
        }
    }
}
