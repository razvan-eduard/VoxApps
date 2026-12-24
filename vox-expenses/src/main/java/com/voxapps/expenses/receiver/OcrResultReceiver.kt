package com.voxapps.expenses.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.voxapps.attachments.AttachmentEntity
import com.voxapps.attachments.AttachmentFileStore
import com.voxapps.attachments.AttachmentSource
import com.voxapps.expenses.ExpensesApplication
import com.voxapps.expenses.data.ExpensesAttachments
import com.voxapps.expenses.di.ExpensesContainer
import com.voxapps.expenses.domain.llm.ExpenseScanCleanupRequestSender
import com.voxapps.expenses.domain.llm.ExpenseScanRequestSender
import com.voxapps.expenses.domain.llm.LineItemsRescanCombiner
import com.voxapps.expenses.domain.llm.LlmTasks
import com.voxapps.expenses.domain.llm.MultimodalAttachmentResolver
import com.voxapps.expenses.domain.llm.PendingFileScanTask
import com.voxapps.ipc.VoxAppsDiscovery
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxOcrResult
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private const val TAG = "OcrResultReceiver"

/**
 * Handles incoming raw OCR results from Vision for [LlmTasks.EXPENSE_SCAN_CLEANUP] (create a new
 * expense, or retry a stub) / [LlmTasks.EXPENSE_LINEITEMS_RESCAN] (re-read an existing
 * attachment) / [LlmTasks.EXPENSE_ATTACHMENT_CAPTURE] (add a photo to an existing expense) before
 * handing the OCR text to [ExpenseScanCleanupRequestSender], and for [LlmTasks.SHADE_OCR] (fill the
 * redacted stubs in review). The shape of a live capture's reply (how many
 * [VoxOcrResult.imageUris], whether [VoxOcrResult.rawText] is present) tells this receiver which of
 * Vision's capture modes produced it — see [com.voxapps.ipc.VoxOcrRequest.captureMode] — without
 * needing a marker in the task string itself: a null [VoxOcrResult.rawText] always means a batch
 * reply (one text per photo, in [VoxOcrResult.rawTexts]), and a non-null one always means single or
 * stitch (exactly one already-known text describing everything just captured).
 */
class OcrResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != VoxIpc.ACTION_OCR_RESULT) return
        val result = VoxOcrResult.fromJson(intent.getStringExtra(VoxIpc.EXTRA_OCR_PAYLOAD)) ?: return
        val taskParts = result.task.split(":")
        val baseTask = taskParts.getOrNull(0)
        // "EXPENSE_SCAN_CLEANUP:retry:$expenseId:$dirName:$fileName" — StubRetryBanner asked for a
        // re-read of every photo attached to a stub, and this is the reply for one of them (see
        // ExpenseScanRequestSender.sendHeadlessRetryOcr's doc comment). Same same-named-sibling .txt
        // write as EXPENSE_LINEITEMS_RESCAN below, but it combines the photos of the WHOLE stub
        // (not just one groupId), as soon as each has a .txt sibling, which can be that of an
        // earlier reading. The combined text goes to the scan cleanup, not into a review
        // suggestion — a stub has nothing reviewed yet to protect. It goes out without a receipt
        // image name, and then the sender leaves the id of the stub out of the request too (see
        // ExpenseScanCleanupRequestSender).
        val isRetryWithPhoto = baseTask == LlmTasks.EXPENSE_SCAN_CLEANUP && taskParts.getOrNull(1) == "retry"
        val isAttachmentCapture = baseTask == LlmTasks.EXPENSE_ATTACHMENT_CAPTURE
        // "EXPENSE_SCAN_CLEANUP:pending-create" — Vision's single reply for the main-menu/widget Scan
        // button, any capture mode. A null rawText means batch (see handlePendingScanCreate); a
        // non-null one means single or stitch — either way exactly one already-known text for
        // everything captured, so one new expense gets created directly.
        val isPendingScanCreate = baseTask == LlmTasks.EXPENSE_SCAN_CLEANUP && taskParts.getOrNull(1) == "pending-create"
        // "EXPENSE_SCAN_CLEANUP:pending-create-file:…" — one headless reply for a file the user
        // picked from local storage (see PendingFileScanTask). Always batch-shaped: rawTexts carries
        // one entry per requested page, and the reply's own imageUris (Vision's re-staged copies) are
        // ignored — the originals were staged by the sender before the request ever left.
        val isPendingFileCreate = baseTask == LlmTasks.EXPENSE_SCAN_CLEANUP && taskParts.getOrNull(1) == PendingFileScanTask.SEGMENT
        // "EXPENSE_LINEITEMS_RESCAN:<id>:<dir>:<f1,f2,…>" — a whole group rescanned in ONE request
        // (see ExpenseScanRequestSender.sendHeadlessGroupRescan); the single-file shape has no comma.
        val isGroupRescan = baseTask == LlmTasks.EXPENSE_LINEITEMS_RESCAN &&
            taskParts.getOrNull(3)?.contains(",") == true
        // A batch-shaped reply carries its text in rawTexts — no rawText needed to proceed; every
        // other family requires it. Computed once here since several guards below need to branch on
        // it.
        val isBatchReply = (isAttachmentCapture || isPendingScanCreate || isPendingFileCreate || isGroupRescan) &&
            result.rawText == null

        // The shade-recovery fallback: recognised text off a notification-shade screenshot, matched
        // back onto the redacted stubs waiting in review. Creates no record, so it never joins the
        // scan-cleanup machinery below — it fills what it can and lets go of the staged image.
        if (baseTask == LlmTasks.SHADE_OCR) {
            if (result.status == VoxOcrResult.STATUS_SUCCESS) {
                RedactedStubRecovery.fillFromOcrText(context, result.rawText)
            } else {
                Logger.w(TAG, "shade OCR failed: ${result.error}")
                ShadeOcrBridge.cleanup(context)
            }
            return
        }

        if (baseTask != LlmTasks.EXPENSE_SCAN_CLEANUP && baseTask != LlmTasks.EXPENSE_LINEITEMS_RESCAN && !isAttachmentCapture) {
            Logger.d(TAG, "Ignoring unknown OCR task: ${result.task}")
            return
        }

        val rawText = result.rawText
        if (result.status != VoxOcrResult.STATUS_SUCCESS || (rawText.isNullOrBlank() && !isBatchReply)) {
            Logger.w(TAG, "Scan failed or empty: ${result.error}")
            if (isPendingFileCreate) {
                // Unlike the camera families (whose files only get staged AFTER a successful reply),
                // the picked file and its pages were staged by the sender — a failed reply must take
                // them back out or they leak with no record to ever own them.
                PendingFileScanTask.parse(taskParts)?.let { parsed ->
                    PendingFileScanTask.linkNames(parsed).forEach {
                        AttachmentFileStore.delete(context, ExpensesAttachments.DIR, it)
                    }
                }
            }
            val languageManager = (context.applicationContext as ExpensesApplication).container.languageManager
            Toast.makeText(context, languageManager.getString("scan_save_failed"), Toast.LENGTH_SHORT).show()
            return
        }
        if ((isAttachmentCapture || isPendingScanCreate) && result.imageUris.isEmpty()) {
            Logger.w(TAG, "Capture succeeded with no image — nothing to stage")
            return
        }

        val container = (context.applicationContext as ExpensesApplication).container
        // Rare for a scan, since the Scan entry points check this before the capture starts, but
        // Commander could still get uninstalled mid-scan. A re-read of a stored photo (a rescan,
        // the retry of a stub) is not checked earlier. Either ends here without it, whatever the
        // level, so tell the user why. Attachment capture's own downstream Commander calls (see
        // handleAttachmentCapture below) happen after staging regardless, so this upfront check
        // would only block staging unnecessarily — skipped for that family. A batch-shaped reply is
        // not checked either.
        if (!isAttachmentCapture && !isBatchReply && !VoxAppsDiscovery.isCommanderInstalled(context)) {
            Toast.makeText(context, container.languageManager.getString("commander_required_message"), Toast.LENGTH_SHORT).show()
            return
        }

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (isAttachmentCapture) {
                    handleAttachmentCapture(context, container, taskParts, result.imageUris, rawText, result.rawTexts)
                    return@launch
                }
                if (isPendingFileCreate) {
                    handlePendingFileCreate(context, container, taskParts, result.rawTexts)
                    return@launch
                }
                if (isGroupRescan) {
                    handleGroupRescan(context, container, taskParts, result.rawTexts)
                    return@launch
                }
                if (isPendingScanCreate) {
                    handlePendingScanCreate(context, container, result.imageUris, rawText, result.rawTexts)
                    return@launch
                }
                // Every other task family already required non-blank text to reach this point (see
                // the guard above) — Kotlin just can't track that conditional guarantee across the
                // isAttachmentCapture/isPendingScanCreate branches, so re-bind it non-null here.
                val text = rawText!!
                if (isRetryWithPhoto) {
                    val expenseId = taskParts.getOrNull(2)?.toLongOrNull()
                    val attachDirName = taskParts.getOrNull(3)
                    val attachFileName = taskParts.getOrNull(4)
                    if (expenseId == null || attachDirName == null || attachFileName == null) {
                        Logger.w(TAG, "Retry-with-photo OCR result missing expenseId/dirName/fileName: ${result.task}")
                        return@launch
                    }
                    Logger.d(TAG, "Retry-with-photo OCR result received for expense $expenseId, forwarding to Commander for cleanup")
                    writeOcrTextSibling(context, attachDirName, attachFileName, text)
                    val settings = container.settingsRepository.getSnapshot()
                    val batch = container.attachmentDao.getFor(ExpensesAttachments.RECORD_TYPE, expenseId)
                    val batchFileNames = batch.map { it.fileName }
                    val combinedText = LineItemsRescanCombiner.combineGroupText(context, attachDirName, batchFileNames)
                    if (combinedText == null) {
                        Logger.d(TAG, "Stub retry for expense $expenseId: waiting on remaining photos")
                        return@launch
                    }
                    val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(
                        context, attachDirName, LineItemsRescanCombiner.ocrEligible(batchFileNames).first(), settings.attachPhotoOnRetry
                    )
                    ExpenseScanCleanupRequestSender.send(context, container, combinedText, imageName = null, retryOfExpenseId = expenseId, attachmentUri = attachmentUri)
                    return@launch
                }
                if (baseTask == LlmTasks.EXPENSE_LINEITEMS_RESCAN) {
                    // The request already named the exact attachment file this OCR run is for (see
                    // ExpenseScanRequestSender.sendHeadlessRescan) — no separate copy of the image is
                    // staged here: the .txt sibling is written right next to that existing file, tied
                    // to it purely by sharing its name, same convention every attachment/receipt uses.
                    val expenseId = taskParts.getOrNull(1)?.toLongOrNull()
                    val attachDirName = taskParts.getOrNull(2)
                    val attachFileName = taskParts.getOrNull(3)
                    if (expenseId == null || attachDirName == null || attachFileName == null) {
                        Logger.w(TAG, "Line-items rescan OCR result missing expenseId/dirName/fileName: ${result.task}")
                        return@launch
                    }
                    Logger.d(TAG, "Rescan OCR result received for expense $expenseId, forwarding to Commander for cleanup")
                    writeOcrTextSibling(context, attachDirName, attachFileName, text)
                    // Same toggle retry uses ("attachPhotoOnRetry"), not attachPhotoOnScan — this is
                    // a photo attached well after the original scan (if there even was one), a
                    // distinct decision from whether to attach on the very first scan.
                    val settings = container.settingsRepository.getSnapshot()

                    // The re-read photo may be a member of a group. A group with several readable
                    // images is asked for and answered as a whole (see handleGroupRescan), so here
                    // it is the one readable image of its group, such as the only page of a picked
                    // PDF, whose original is a member too. The combined LLM request goes out once
                    // every readable member has its own .txt sibling. A group of one (or an
                    // ungrouped/batch-independent attachment) sends immediately.
                    val expenseAttachments = container.attachmentDao.getFor(ExpensesAttachments.RECORD_TYPE, expenseId)
                    val groupId = expenseAttachments.firstOrNull { it.fileName == attachFileName }?.groupId
                    val groupMembers = groupId?.let { gid -> expenseAttachments.filter { it.groupId == gid }.sortedBy { it.groupOrder } }

                    if (groupMembers == null || groupMembers.size <= 1) {
                        val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(context, attachDirName, attachFileName, settings.attachPhotoOnRetry)
                        ExpenseScanCleanupRequestSender.sendLineItemsRescan(context, container, expenseId, text, attachmentUri, groupId)
                    } else {
                        // The sibling written above is the one that this waits for, so each re-read
                        // of the photo sends a request of its own. Nothing goes out where that
                        // write failed and no earlier reading left a sibling.
                        val sent = LineItemsRescanCombiner.combineAndSendRescan(
                            context, container, expenseId, attachDirName, groupMembers.map { it.fileName }, settings.attachPhotoOnRetry, groupId
                        )
                        if (!sent) {
                            Logger.d(TAG, "Group rescan for expense $expenseId: waiting on remaining pages")
                        }
                    }
                } else {
                    Logger.d(TAG, "Ignoring unhandled OCR task: ${result.task}")
                }
            } finally {
                pending.finish()
            }
        }
    }

    /** Writes [rawText] as a same-named .txt sibling next to an existing attachment file — the one
     *  place every task family (fresh-scan create, rescan, retry, attachment capture) stores OCR
     *  text, so [LineItemsRescanCombiner] can always find it by filename alone. */
    private fun writeOcrTextSibling(context: Context, dirName: String, fileName: String, rawText: String) {
        try {
            val dir = File(context.filesDir, dirName).apply { mkdirs() }
            File(dir, fileName.substringBeforeLast('.') + ".txt").writeText(rawText)
        } catch (e: Exception) {
            Logger.e(TAG, "Failed to save OCR text sibling for $dirName/$fileName", e)
        }
    }

    /**
     * Attachment-capture task family (see [LlmTasks.EXPENSE_ATTACHMENT_CAPTURE]) — dispatches purely
     * on whether the reply carries one text for everything (see this class's own doc comment):
     *
     * - [rawText] null (batch — see [com.voxapps.ipc.VoxOcrRequest.CAPTURE_MODE_BATCH]): every
     *   photo is independent, never combined with each other or with the record's existing data.
     *   Each gets staged ungrouped, and where the entry of [rawTexts] at its index holds a text,
     *   that goes out as a rescan of its own via
     *   [ExpenseScanCleanupRequestSender.sendLineItemsRescan] — the exact same "own OCR, own LLM
     *   JSON per photo" mechanic the create-record batch flow uses (see [handlePendingScanCreate]),
     *   just producing a review suggestion on this existing expense instead of a new one.
     * - [rawText] non-null (single, or a stitch group — see [com.voxapps.ipc.VoxOcrRequest.
     *   CAPTURE_MODE_STITCH]): exactly one already-known, continuity-verified text describes
     *   everything just staged. A group (2+ photos) is marked [AttachmentSource.STITCHED] — the zoom
     *   view only offers whole-group delete for it, never per-photo, since it's conceptually one
     *   document split across shots (unlike a same-groupId gallery multi-select, which stays
     *   [AttachmentSource.MANUAL] and keeps per-photo delete). Only the group's first file gets the
     *   .txt sibling — see this class's own doc comment on why one text, one file.
     *   Whether to *also* auto-fire an LLM suggestion from that text is gated exactly like a gallery
     *   pick already is (see [com.voxapps.expenses.ui.ExpenseEditScreen]'s `handlePickedUris`): only
     *   when this was the expense's very first attachment AND `autoRescanOnFirstAttachment` is on.
     */
    private suspend fun handleAttachmentCapture(
        context: Context,
        container: ExpensesContainer,
        taskParts: List<String>,
        imageUris: List<String>,
        rawText: String?,
        rawTexts: List<String> = emptyList()
    ) {
        val expenseId = taskParts.getOrNull(1)?.toLongOrNull()
        if (expenseId == null) {
            Logger.w(TAG, "Attachment capture missing expenseId: ${taskParts.joinToString(":")}")
            return
        }
        val wasEmpty = container.attachmentDao.getFor(ExpensesAttachments.RECORD_TYPE, expenseId).isEmpty()
        val stagedFileNames = imageUris.mapNotNull { AttachmentFileStore.stage(context, Uri.parse(it), ExpensesAttachments.DIR) }
        if (stagedFileNames.isEmpty()) {
            Logger.e(TAG, "Failed to stage any attachment capture image")
            withContext(Dispatchers.Main) {
                Toast.makeText(context, container.languageManager.getString("scan_save_failed"), Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (rawText == null) {
            // Vision OCRs every batch photo itself before replying (see VoxOcrResult.rawTexts' doc
            // comment), so nothing more is asked of it: each photo with a text goes straight to a
            // rescan of its own.
            stagedFileNames.forEachIndexed { index, fileName ->
                container.attachmentDao.insert(
                    AttachmentEntity(
                        recordType = ExpensesAttachments.RECORD_TYPE,
                        recordId = expenseId,
                        fileName = fileName,
                        source = AttachmentSource.MANUAL,
                        createdAt = System.currentTimeMillis(),
                        groupId = null,
                        groupOrder = 0
                    )
                )
                val text = rawTexts.getOrNull(index)
                if (!text.isNullOrBlank()) {
                    writeOcrTextSibling(context, ExpensesAttachments.DIR, fileName, text)
                    val settings = container.settingsRepository.getSnapshot()
                    val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(context, ExpensesAttachments.DIR, fileName, settings.attachPhotoOnRetry)
                    ExpenseScanCleanupRequestSender.sendLineItemsRescan(context, container, expenseId, text, attachmentUri)
                }
            }
            Logger.d(TAG, "Batch attachment capture staged ${stagedFileNames.size} independent photo(s) for expense $expenseId")
            return
        }

        val groupId = if (stagedFileNames.size > 1) UUID.randomUUID().toString() else null
        val source = if (groupId != null) AttachmentSource.STITCHED else AttachmentSource.MANUAL
        stagedFileNames.forEachIndexed { index, fileName ->
            container.attachmentDao.insert(
                AttachmentEntity(
                    recordType = ExpensesAttachments.RECORD_TYPE,
                    recordId = expenseId,
                    fileName = fileName,
                    source = source,
                    createdAt = System.currentTimeMillis(),
                    groupId = groupId,
                    groupOrder = index
                )
            )
        }
        writeOcrTextSibling(context, ExpensesAttachments.DIR, stagedFileNames.first(), rawText)
        Logger.d(TAG, "Attachment capture staged ${stagedFileNames.size} photo(s) for expense $expenseId (group=$groupId)")

        val settings = container.settingsRepository.getSnapshot()
        if (wasEmpty && settings.autoRescanOnFirstAttachment) {
            val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(context, ExpensesAttachments.DIR, stagedFileNames.first(), settings.attachPhotoOnRetry)
            ExpenseScanCleanupRequestSender.sendLineItemsRescan(context, container, expenseId, rawText, attachmentUri)
        }
    }

    /**
     * A whole group's rescan reply, batch-shaped (see
     * [ExpenseScanRequestSender.sendHeadlessGroupRescan]): each page's fresh text becomes its `.txt`
     * sibling; a page whose read failed contributes an empty entry and keeps whatever text it already
     * had. Then the same combine+suggest step the per-file shape uses, once, off those siblings. A
     * page without any text holds the whole group back: nothing is sent.
     */
    private suspend fun handleGroupRescan(
        context: Context,
        container: ExpensesContainer,
        taskParts: List<String>,
        rawTexts: List<String>
    ) {
        val expenseId = taskParts.getOrNull(1)?.toLongOrNull()
        val dirName = taskParts.getOrNull(2)
        val fileNames = taskParts.getOrNull(3)?.split(",")?.filter { it.isNotBlank() }
        if (expenseId == null || dirName == null || fileNames.isNullOrEmpty()) {
            Logger.w(TAG, "Malformed group rescan task: ${taskParts.joinToString(":")}")
            return
        }
        fileNames.forEachIndexed { index, fileName ->
            rawTexts.getOrNull(index)?.takeIf { it.isNotBlank() }?.let {
                writeOcrTextSibling(context, dirName, fileName, it)
            }
        }
        val settings = container.settingsRepository.getSnapshot()
        val groupId = container.attachmentDao.getFor(ExpensesAttachments.RECORD_TYPE, expenseId)
            .firstOrNull { it.fileName == fileNames.first() }?.groupId
        val sent = LineItemsRescanCombiner.combineAndSendRescan(
            context, container, expenseId, dirName, fileNames, settings.attachPhotoOnRetry, groupId
        )
        if (!sent) {
            Logger.w(TAG, "Group rescan for expense $expenseId: some pages still have no text, not combining")
        }
    }

    /**
     * The picked-local-file family (see [PendingFileScanTask]): the sender already staged the
     * original file and its OCR page images, so unlike every camera family nothing gets staged here —
     * the reply's own imageUris are Vision's re-staged copies and are deliberately ignored (same
     * convention as [LlmTasks.EXPENSE_LINEITEMS_RESCAN]). Pages get their .txt siblings (so later
     * group rescans work), the page texts combine into ONE document, and ONE expense creation goes
     * through [ExpenseScanCleanupRequestSender.sendPendingCreate] — a PDF's pages are one document,
     * never batch's N independent records. All-blank OCR takes the staged files back out.
     */
    private suspend fun handlePendingFileCreate(
        context: Context,
        container: ExpensesContainer,
        taskParts: List<String>,
        rawTexts: List<String>
    ) {
        val parsed = PendingFileScanTask.parse(taskParts)
        if (parsed == null) {
            Logger.w(TAG, "Malformed picked-file scan task: ${taskParts.joinToString(":")}")
            return
        }
        parsed.pageFileNames.forEachIndexed { index, fileName ->
            rawTexts.getOrNull(index)?.takeIf { it.isNotBlank() }?.let {
                writeOcrTextSibling(context, ExpensesAttachments.DIR, fileName, it)
            }
        }
        val combined = LineItemsRescanCombiner.combinePageTexts(rawTexts)
        val linkNames = PendingFileScanTask.linkNames(parsed)
        if (combined == null) {
            Logger.w(TAG, "Picked-file scan produced no text — taking the staged files back out")
            linkNames.forEach { AttachmentFileStore.delete(context, ExpensesAttachments.DIR, it) }
            withContext(Dispatchers.Main) {
                Toast.makeText(context, container.languageManager.getString("scan_save_failed"), Toast.LENGTH_SHORT).show()
            }
            return
        }
        val groupId = if (linkNames.size > 1) UUID.randomUUID().toString() else null
        val settings = container.settingsRepository.getSnapshot()
        val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(
            context, ExpensesAttachments.DIR, parsed.pageFileNames.first(), settings.attachPhotoOnScan
        )
        ExpenseScanCleanupRequestSender.sendPendingCreate(context, container, combined, linkNames, groupId, attachmentUri)
        Logger.d(TAG, "Picked-file scan (${parsed.pageFileNames.size} page(s)) forwarded for creation")
    }

    /**
     * Vision's single reply for a Scan-button capture session, any mode (see
     * [com.voxapps.ipc.VoxOcrRequest.captureMode]) — dispatches the same way [handleAttachmentCapture]
     * does:
     * - [rawText] null (batch): every photo is independent — stage, then start one creation for
     *   each photo with a text, directly off the entry of [rawTexts] at its index, with no waiting
     *   on/combining with siblings at all.
     * - [rawText] non-null (single, or a stitch session already combined+verified by Vision): stage
     *   everything, write that one text as the (possible) group's first file's sibling, and create
     *   ONE new expense from it directly — no headless round trip needed, Vision already did the OCR.
     */
    private suspend fun handlePendingScanCreate(context: Context, container: ExpensesContainer, imageUris: List<String>, rawText: String?, rawTexts: List<String> = emptyList()) {
        val fileNames = imageUris.mapNotNull { AttachmentFileStore.stage(context, Uri.parse(it), ExpensesAttachments.DIR) }
        if (fileNames.isEmpty()) {
            Logger.e(TAG, "Failed to stage any pending scan image")
            withContext(Dispatchers.Main) {
                Toast.makeText(context, container.languageManager.getString("scan_save_failed"), Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (rawText == null) {
            // Vision OCRs every batch photo itself before replying (see VoxOcrResult.rawTexts' doc
            // comment), so nothing more is asked of it: each photo with a text goes straight to a
            // creation of its own.
            val settings = container.settingsRepository.getSnapshot()
            fileNames.forEachIndexed { index, fileName ->
                val text = rawTexts.getOrNull(index)
                if (!text.isNullOrBlank()) {
                    writeOcrTextSibling(context, ExpensesAttachments.DIR, fileName, text)
                    val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(context, ExpensesAttachments.DIR, fileName, settings.attachPhotoOnScan)
                    ExpenseScanCleanupRequestSender.sendPendingCreate(context, container, text, listOf(fileName), groupId = null, attachmentUri = attachmentUri)
                }
            }
            Logger.d(TAG, "Pending scan batch: created ${fileNames.count { rawTexts.getOrNull(fileNames.indexOf(it))?.isNotBlank() == true }} expense(s) from ${fileNames.size} photo(s)")
            return
        }

        writeOcrTextSibling(context, ExpensesAttachments.DIR, fileNames.first(), rawText)
        val groupId = if (fileNames.size > 1) UUID.randomUUID().toString() else null
        val settings = container.settingsRepository.getSnapshot()
        val attachmentUri = MultimodalAttachmentResolver.resolveArbitraryFile(context, ExpensesAttachments.DIR, fileNames.first(), settings.attachPhotoOnScan)
        ExpenseScanCleanupRequestSender.sendPendingCreate(context, container, rawText, fileNames, groupId, attachmentUri)
        Logger.d(TAG, "Pending scan (${fileNames.size} photo(s)) staged and creation request sent")
    }
}
