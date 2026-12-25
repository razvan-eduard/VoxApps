package com.voxapps.expenses.domain.llm

import com.voxapps.docread.ReceiptTemplates
import com.voxapps.docread.ReceiptTotalRegexParser
import com.voxapps.docread.ScanItemsReader
import com.voxapps.docread.ScanReading
import com.voxapps.docread.TableItemsPreParse
import android.content.Context
import com.voxapps.expenses.data.preferences.accountCurrencyFor
import com.voxapps.expenses.data.preferences.knownCurrencies
import com.voxapps.expenses.di.ExpensesContainer
import com.voxapps.ipc.VoxAppsDiscovery.COMMANDER_PACKAGE
import com.voxapps.logging.Logger
import kotlinx.coroutines.flow.first

private const val TAG = "ExpenseScanCleanupRequestSender"

/**
 * Builds and fires the generic-LLM-hook request that turns raw receipt OCR text into structured
 * expense fields (see [ExpenseScanCleanupPromptBuilder]). Shared by [com.voxapps.expenses.receiver.OcrResultReceiver]
 * (text that Vision has just read) and the stub-expense "Retry cleanup" action (re-sends a
 * receipt's already-staged raw text without physically rescanning). [send] embeds the id of a
 * retried expense in the task metadata beside the image name, so that
 * [com.voxapps.expenses.receiver.LlmResultReceiver] updates the existing stub row in place instead
 * of inserting a new one. A retry without an image name sends no id.
 */
object ExpenseScanCleanupRequestSender {
    /**
     * [attachmentUri] optionally attaches a staged photo of the document alongside the OCR text.
     * The caller gets it from [MultimodalAttachmentResolver], which asks whether Commander's
     * configured engine is multimodal (see [com.voxapps.ipc.VoxCapabilityClient.isMultimodal]) and
     * grants Commander read access to the file. This is additive, not a replacement: the OCR text
     * is in the prompt either way, and the date, the totals and the rows are read from it on this
     * device.
     */
    suspend fun send(
        context: Context,
        container: ExpensesContainer,
        rawText: String,
        imageName: String?,
        retryOfExpenseId: Long? = null,
        attachmentUri: String? = null
    ) {
        val existingCategories = container.expensesRepository.categories.first().map { it.name }
        val settings = container.settingsRepository.getSnapshot()

        // Prompts and regex parsers see the PLAIN reading-order text — the appended table
        // reconstruction (see TableItemsPreParse.TABLE_SECTION_MARKER) exists only for the
        // deterministic items gate, so a reconstruction misfire can never degrade the LLM's input.
        val plainText = TableItemsPreParse.plainText(rawText)
        val preParsed = DateTimeRegexParser.parse(plainText)
        val reading = readScanFor(context, rawText, plainText)

        val totals = reading.totals
        val preParsedTotal = totals.total
        // Every deterministic reading of the items, not just the columnar one — see ScanItemsReader.
        val preParsedItems = reading.items

        val taskWithMeta = when {
            imageName != null && retryOfExpenseId != null -> "${LlmTasks.EXPENSE_SCAN_CLEANUP}:$imageName:$retryOfExpenseId"
            imageName != null -> "${LlmTasks.EXPENSE_SCAN_CLEANUP}:$imageName"
            else -> LlmTasks.EXPENSE_SCAN_CLEANUP
        }

        // One flow, whatever the level: the shared template reads the page, decides who answers what
        // it could not prove, and either writes the expense, leaves it for a person, or asks. The
        // promise that nothing leaves the device is kept inside it, before a prompt exists.
        com.voxapps.recordflow.RecordFlow.dispatch(
            spec = ExpenseScanFlow(context, container, imageName),
            input = ScannedPage(rawText, plainText),
            level = com.voxapps.expenses.data.preferences.ExpensesSettings.scanLevelOf(settings.scanModelUse)
        ) { _, promptText ->
            Logger.d(TAG, "Sending ACTION_LLM_PROCESS to $COMMANDER_PACKAGE for scan cleanup (retryOfExpenseId=$retryOfExpenseId, multimodal=${attachmentUri != null})")
            val requestId = container.pendingLlmRequestQueue.enqueueAndSend(
                context = context,
                sourcePackage = context.packageName,
                task = taskWithMeta,
                promptText = promptText,
                targetPackage = COMMANDER_PACKAGE,
                data = listOf(rawText),
                attachmentUri = attachmentUri
            )
            rememberPreParse(container, requestId, preParsed, preParsedTotal, totals, preParsedItems, accountFrom(container, plainText))
        }
    }

    /**
     * A photo attached to an already-saved expense after the fact — see
     * [LlmTasks.EXPENSE_LINEITEMS_RESCAN]. By this point Vision has already OCR'd that photo (see
     * [com.voxapps.expenses.receiver.OcrResultReceiver]'s EXPENSE_LINEITEMS_RESCAN branch) exactly
     * like a fresh scan or a stub retry — this is the same two-step "OCR text, then LLM cleanup"
     * shape as [send], just tagged with a task family
     * [com.voxapps.expenses.receiver.LlmResultReceiver] routes into a review-and-apply suggestion
     * instead of overwriting the record directly (unlike retry, which only ever targets a
     * never-reviewed stub). [attachmentUri] is optional and additive, same as everywhere else —
     * gated by the caller on `attachPhotoOnRetry`, not required for this to do anything useful.
     *
     * [sourceGroupId] is the attachment group (see `AttachmentEntity.groupId`) this rescan's
     * photo(s) belong to, if any — embedded in the task string so
     * [com.voxapps.expenses.receiver.LlmResultReceiver] can stamp it onto the suggestions it
     * offers, letting a dismiss of the offered line items also remove the scan that produced them.
     */
    suspend fun sendLineItemsRescan(context: Context, container: ExpensesContainer, expenseId: Long, rawText: String, attachmentUri: String? = null, sourceGroupId: String? = null) {
        val existingCategories = container.expensesRepository.categories.first().map { it.name }
        val settings = container.settingsRepository.getSnapshot()
        // Prompts and regex parsers see the PLAIN reading-order text — the appended table
        // reconstruction (see TableItemsPreParse.TABLE_SECTION_MARKER) exists only for the
        // deterministic items gate, so a reconstruction misfire can never degrade the LLM's input.
        val plainText = TableItemsPreParse.plainText(rawText)
        val preParsed = DateTimeRegexParser.parse(plainText)
        // A rescan of the items is asked for deliberately, from the expense itself, so it is the one
        // path the setting does not silence — a button that quietly did nothing would be worse.
        val reading = readScanFor(context, rawText, plainText)
        val totals = reading.totals
        val preParsedTotal = totals.total
        // Every deterministic reading of the items, not just the columnar one — see ScanItemsReader.
        val preParsedItems = reading.items

        // Always the full prompt, whatever the engine says: this action exists only to fetch line
        // items, and asking for them without asking for them is a guaranteed wasted round trip.
        val promptText = ExpenseScanCleanupPromptBuilder.build(
            plainText,
            existingCategories,
            settings.defaultCurrency,
            settings.language,
            preParsedDate = preParsed.date,
            preParsedTime = preParsed.time,
            includeLineItems = true,
        )

        Logger.d(TAG, "Sending ACTION_LLM_PROCESS to $COMMANDER_PACKAGE for line-items rescan (expenseId=$expenseId)")
        val requestId = container.pendingLlmRequestQueue.enqueueAndSend(
            context = context,
            sourcePackage = context.packageName,
            task = "${LlmTasks.EXPENSE_LINEITEMS_RESCAN}:$expenseId:${sourceGroupId.orEmpty()}",
            promptText = promptText,
            targetPackage = COMMANDER_PACKAGE,
            data = listOf(rawText),
            attachmentUri = attachmentUri
        )
        rememberPreParse(container, requestId, preParsed, preParsedTotal, totals, preParsedItems, accountFrom(container, plainText))
    }

    /**
     * Creates a NEW expense from a not-yet-saved multi-shot (or single-shot) "Scan" capture, or
     * from a picked file — see [com.voxapps.expenses.ui.ExpensesScreen]. Unlike [send], this never
     * populates `Expense.receiptImageName`/`receipts/` staging: every page is already staged as a
     * plain file under [com.voxapps.expenses.data.ExpensesAttachments.DIR], by
     * [com.voxapps.expenses.receiver.OcrResultReceiver]'s pending-scan branch or, for a picked
     * file, by [ExpenseScanRequestSender.sendHeadlessFileCreate]. [ExpenseScanFlow] links them as
     * ordinary (grouped, if [groupId] is non-null) AttachmentEntity rows to the record it writes,
     * and [com.voxapps.expenses.receiver.LlmResultReceiver] to the stub that a failed parse leaves.
     * Where the flow discards the scan for want of a total, the files are deleted here.
     */
    suspend fun sendPendingCreate(
        context: Context,
        container: ExpensesContainer,
        rawText: String,
        fileNames: List<String>,
        groupId: String?,
        attachmentUri: String? = null
    ) {
        val existingCategories = container.expensesRepository.categories.first().map { it.name }
        val settings = container.settingsRepository.getSnapshot()
        // Prompts and regex parsers see the PLAIN reading-order text — the appended table
        // reconstruction (see TableItemsPreParse.TABLE_SECTION_MARKER) exists only for the
        // deterministic items gate, so a reconstruction misfire can never degrade the LLM's input.
        val plainText = TableItemsPreParse.plainText(rawText)
        val preParsed = DateTimeRegexParser.parse(plainText)
        val reading = readScanFor(context, rawText, plainText)

        val totals = reading.totals
        val preParsedTotal = totals.total
        // Every deterministic reading of the items, not just the columnar one — see ScanItemsReader.
        val preParsedItems = reading.items
        val taskWithMeta = "${LlmTasks.EXPENSE_SCAN_CLEANUP}:pending:${groupId.orEmpty()}:${fileNames.joinToString(",")}"

        // Same flow as in send above, and so the same promise: this is a path the setting has to be
        // honoured on, and the flow is what honours it.
        // imageName stays null — the staged pages live under the attachments dir and become ordinary
        // attachment rows (the flow links them beside every write), while the receipt field is
        // resolved against receipts/ by every reader and must not carry an attachments/ name.
        val outcome = com.voxapps.recordflow.RecordFlow.dispatch(
            spec = ExpenseScanFlow(
                context, container, imageName = null,
                pendingFileNames = fileNames, pendingGroupId = groupId
            ),
            input = ScannedPage(rawText, plainText),
            level = com.voxapps.expenses.data.preferences.ExpensesSettings.scanLevelOf(settings.scanModelUse)
        ) { _, promptText ->
            Logger.d(TAG, "Sending ACTION_LLM_PROCESS to $COMMANDER_PACKAGE for pending scan create (pages=${fileNames.size})")
            val requestId = container.pendingLlmRequestQueue.enqueueAndSend(
                context = context,
                sourcePackage = context.packageName,
                task = taskWithMeta,
                promptText = promptText,
                targetPackage = COMMANDER_PACKAGE,
                data = listOf(rawText),
                attachmentUri = attachmentUri
            )
            rememberPreParse(container, requestId, preParsed, preParsedTotal, totals, preParsedItems, accountFrom(container, plainText))
        }
        if (outcome is com.voxapps.recordflow.RecordFlow.Outcome.Discarded) {
            // No provable amount at a rung that asks nobody: no record was written and none ever
            // will be — the staged files would be orphans with no row to own them, and the silence
            // reads as a malfunction. Take the files back out and say why nothing appeared.
            fileNames.forEach { com.voxapps.attachments.AttachmentFileStore.delete(context, com.voxapps.expenses.data.ExpensesAttachments.DIR, it) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                android.widget.Toast.makeText(
                    context,
                    container.languageManager.getString("scan_discarded_no_total"),
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /**
     * The card or account the document names, settled here rather than asked of the model.
     *
     * On the way out, where the page's own text is still in hand: the reply comes back without it,
     * and re-reading a document to recover a fact already read is work nobody needs done twice. See
     * [com.voxapps.textmatch.extract.AccountIdentifiers] for why no model is involved at all.
     */
    private suspend fun accountFrom(container: ExpensesContainer, plainText: String): Long? {
        val settings = container.settingsRepository.getSnapshot()
        val accountCurrencies = container.expensesRepository.bankAccounts.first().map { it.currencyCode }
        return container.expensesRepository.resolveBankAccount(
            text = plainText,
            autoCreate = settings.autoCreateAccountsFromScans,
            // The page states its currency where it states its figures; a card created from it
            // starts there when the setting says to follow the capture.
            defaultCurrency = settings.accountCurrencyFor(
                com.voxapps.textmatch.extract.CurrencyCodes.find(
                    plainText, settings.knownCurrencies(accountCurrencies)
                )
            ),
            bankName = null
        )
    }

    /**
     * Holds the date, the time, the totals, the rows and the account that the page gave until the
     * reply comes back. A field the prompt told the model to skip is absent from that reply by
     * design, so its value has to survive the round trip somewhere; one that is not held here falls
     * back as though nothing had been found.
     */
    private suspend fun rememberPreParse(
        container: ExpensesContainer,
        requestId: String,
        preParsed: DateTimeRegexParser.Result,
        preParsedTotal: Double?,
        totals: ReceiptTotalRegexParser.Result,
        preParsedItems: List<TableItemsPreParse.Item>?,
        accountId: Long?
    ) {
        container.scanPreParseRepository.put(
            requestId,
            ScanPreParse(
                date = preParsed.date,
                time = preParsed.time,
                total = preParsedTotal,
                itemsJson = preParsedItems?.let { TableItemsPreParse.toJson(it) },
                previousBalance = totals.previousBalance,
                invoiceOwnTotal = totals.invoiceTotal,
                bankAccountId = accountId
            )
        )
    }

    /**
     * Everything the document yields on its own, assembled the one way.
     *
     * Also the reading step of [ExpenseScanFlow], so a page is read the one way whatever happens to
     * it afterwards. A second copy could drift from this one, and the same page would then read
     * differently from path to path.
     */
    internal suspend fun readScanFor(
        context: Context,
        rawText: String,
        plainText: String
    ): com.voxapps.docread.ScanReading.Result = ScanReading.of(
        rawText,
        plainText,
        itemTemplates = ReceiptTemplates.items(context),
        footerTemplates = ReceiptTemplates.footers(context),
        headerTemplates = ReceiptTemplates.headers(context),
        captionTemplates = ReceiptTemplates.captions(context),
        // The designators that mark a company's own line, from the list this app already keeps for
        // classifying fields — one list, not a second copy that drifts from it. Terms this device
        // added or switched off apply here too, for the same reason: one list.
        legalForms = com.voxapps.expenses.data.FieldVocabularies
            .vocabularies(
                context,
                (context.applicationContext as com.voxapps.expenses.ExpensesApplication)
                    .container.settingsRepository.getSnapshot()
            )
            .firstOrNull { it.name == com.voxapps.expenses.data.FieldVocabularies.VOCAB_LEGAL_FORM }
            ?.terms?.toList().orEmpty()
    )
}

/**
 * Whether this scan's prompt should ask the engine to read the line items at all.
 *
 * A scan never asks a local engine for them. Line items are the one field where a wrong answer is
 * expensive and hard to notice — a vendor or a category that comes back wrong is visible at a
 * glance, while a list of plausible-looking rows with invented amounts reads as data. A better
 * prompt does not help: the text a dense form produces has the captions in one block and the
 * figures in another, and a small model asked to pair them will always pair something.
 *
 * So on a local engine the items of a scan come from the deterministic reader or are not asked for
 * at all, and the model is left the fields it is actually good at. A remote engine may be asked
 * where it declared it can take the longer prompt. A rescan of the items does not come through here
 * and asks any engine, see [ExpenseScanCleanupRequestSender.sendLineItemsRescan].
 *
 * Both flags fail safe towards asking for less: an unreachable Commander reports local and short.
 */
internal suspend fun askEngineForLineItems(context: android.content.Context): Boolean {
    if (com.voxapps.ipc.VoxCapabilityClient.isLocalEngine(context)) return false
    return com.voxapps.ipc.VoxCapabilityClient.supportsLongPrompt(context)


}
