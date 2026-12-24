package com.voxapps.expenses.domain.llm

/**
 * Task identifiers for Commander's generic LLM hook (see `:core:ipc`'s VoxLlmRequest/VoxLlmResult).
 * These strings are owned entirely by Expenses — Commander never reads or validates them — so adding
 * a new LLM-backed feature later only requires a new constant here plus a new branch in
 * [com.voxapps.expenses.receiver.LlmResultReceiver]'s dispatch, no Commander/`:core:ipc` changes.
 */
object LlmTasks {
    /** A raw spoken utterance ("I bought 3 loaves of bread at the shop for 10 lei") -> structured fields. */
    const val EXPENSE_PARSE = "EXPENSE_PARSE"

    /** Raw OCR text from a scanned receipt (via Vox Vision) -> structured fields. */
    const val EXPENSE_SCAN_CLEANUP = "EXPENSE_SCAN_CLEANUP"

    /** Category-name list -> a duplicate/canonical mapping. Confirmation-gated for Expenses (unlike
     *  vox-notes, where the equivalent auto-applies) — see [PendingCategoryMergeRepository]. */
    const val CATEGORY_DEDUPLICATION = "CATEGORY_DEDUPLICATION"

    /** Expense list -> proposed duplicate groups, mirrors vox-notes' dedup. The groups wait for
     *  review unless a setting has them merged at once — see
     *  [ExpenseDeduplicationRequestSender]. */
    const val EXPENSE_DEDUPLICATION = "EXPENSE_DEDUPLICATION"

    /** A payment-app notification's title+text -> structured fields, or "not a payment". Strictest
     *  confirmation gate of all three input channels — there's no explicit user action at all
     *  triggering this one. See [PendingNotificationExpenseRepository]. */
    const val NOTIFICATION_EXPENSE_PARSE = "NOTIFICATION_EXPENSE_PARSE"

    /** A photo attached to an ALREADY-SAVED expense (after the fact, e.g. the expense was created
     *  from a voice utterance or an auto-accepted bank notification with no receipt). Vision runs
     *  OCR against it headlessly (see [com.voxapps.ipc.VoxOcrRequest.imageUri]); a request that
     *  comes straight from a live capture has the text of its reply instead (see
     *  [EXPENSE_ATTACHMENT_CAPTURE]). Then the LLM cleanup asks for the JSON shape of
     *  [EXPENSE_SCAN_CLEANUP], with the line items whatever the level and the engine are (see
     *  [ExpenseScanCleanupRequestSender.sendLineItemsRescan]).
     *  [com.voxapps.expenses.receiver.LlmResultReceiver] writes none of the reply to the record: it
     *  stages the line items and each other field that differs, all but the direction, as a
     *  suggestion (see `:core:suggestions`) for review-and-apply — this expense may already have
     *  been reviewed/edited by the user, unlike a never-reviewed stub. */
    const val EXPENSE_LINEITEMS_RESCAN = "EXPENSE_LINEITEMS_RESCAN"

    /** Live Vision capture for an "add an attachment" action — one launch, one reply, possibly
     *  carrying several photos at once (see [com.voxapps.ipc.VoxOcrRequest.captureMode] and
     *  [com.voxapps.attachments.ui.rememberVisionCaptureLauncher]). Never reaches Commander/
     *  LlmResultReceiver directly — [com.voxapps.expenses.receiver.OcrResultReceiver] stages every
     *  returned photo and commits AttachmentEntity rows, several shots of one document under one
     *  shared groupId. The reply carries the text of each photo or of the whole, so no photo needs
     *  an OCR pass of its own, and a request made from that text goes out as
     *  [EXPENSE_LINEITEMS_RESCAN]. Task string shape: "$EXPENSE_ATTACHMENT_CAPTURE:$expenseId" —
     *  always an already-saved expense. */
    const val EXPENSE_ATTACHMENT_CAPTURE = "EXPENSE_ATTACHMENT_CAPTURE"

    /** A screenshot of the notification shade, OCR'd to recover the figures a redacted delivery
     *  withheld — the fallback for when the accessibility tree comes up empty (see
     *  [com.voxapps.expenses.receiver.RedactedStubRecovery]). Creates nothing: the recognised text
     *  is matched back onto the waiting stubs, which stay in review. */
    const val SHADE_OCR = "SHADE_OCR"
}
