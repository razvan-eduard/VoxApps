package com.voxapps.expenses.domain.llm

import android.content.Context
import com.voxapps.ipc.VoxAppsDiscovery.COMMANDER_PACKAGE
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.ipc.VoxRequestKind
import com.voxapps.logging.Logger


/**
 * The single reusable "fire the expense-deduplication request" call (mirrors vox-notes'
 * NoteDeduplicationRequestSender) — used by the manual "Find duplicate expenses" button, the
 * scheduled WorkManager job and the check of a freshly inserted row. Routed through
 * [VoxLlmRequestQueue] for durable, retryable delivery; Commander replies later via
 * [LlmResultReceiver], which stores the suggestion for review. It applies the suggestion at once
 * where [send] was told to, and for the check of an inserted row where the user accepts such merges
 * unseen.
 */
object ExpenseDeduplicationRequestSender {

    private const val TAG = "ExpenseDeduplicationRequestSender"

    /** [scoped] marks this as the narrow, insert-time candidate-cluster check (as opposed to the
     *  manual/scheduled full-list check) by appending an "INSERT_SCOPED" task-string segment.
     *  [autoApply] indicates the result should be applied immediately without review. */
    suspend fun send(
        context: Context,
        queue: VoxLlmRequestQueue,
        expenses: List<ExpenseSummary>,
        scoped: Boolean = false,
        autoApply: Boolean = false
    ) {
        if (expenses.size < 2) {
            Logger.w(TAG, "Not sending — fewer than 2 expenses")
            return
        }

        val promptText = ExpenseDeduplicationPromptBuilder.build(expenses)
        var task = LlmTasks.EXPENSE_DEDUPLICATION
        if (scoped) task += ":INSERT_SCOPED"
        if (autoApply) task += ":BATCH_AUTO_APPLY"

        Logger.d(TAG, "Sending ACTION_LLM_PROCESS to $COMMANDER_PACKAGE for ${expenses.size} expenses (scoped=$scoped, autoApply=$autoApply)")
        queue.enqueueAndSend(
            context = context,
            sourcePackage = context.packageName,
            task = task,
            promptText = promptText,
            targetPackage = COMMANDER_PACKAGE,
            data = expenses.map { it.id.toString() },
            // The check of an inserted row is about that row, and the next one is about another.
            kind = if (scoped) VoxRequestKind.CAPTURE else VoxRequestKind.WHOLE_LIST
        )
    }
}
