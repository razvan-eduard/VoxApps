package com.voxapps.notes.domain.llm

import android.content.Context
import com.voxapps.ipc.VoxAppsDiscovery.COMMANDER_PACKAGE
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.ipc.VoxRequestKind
import com.voxapps.logging.Logger


/**
 * The single reusable "fire the category-merge request" call — used by the manual "Auto-Merge
 * Categories" button and the scheduled WorkManager job, so both trigger sources share one code path.
 * They differ in the kind of the request: the button sends the categories that a person ticked, and
 * the job all of them. Routed through [VoxLlmRequestQueue] for durable, retryable delivery;
 * Commander replies later via [LlmResultReceiver].
 */
object CategoryMergeRequestSender {

    private const val TAG = "CategoryMergeRequestSender"

    suspend fun send(
        context: Context,
        queue: VoxLlmRequestQueue,
        categoryNames: List<String>,
        languageCode: String,
        kind: VoxRequestKind
    ) {
        if (categoryNames.size < 2) {
            Logger.w(TAG, "Not sending — fewer than 2 category names: $categoryNames")
            return // nothing to merge
        }

        val promptText = CategoryMergePromptBuilder.build(categoryNames, languageCode)
        Logger.d(TAG, "Sending ACTION_LLM_PROCESS to $COMMANDER_PACKAGE for ${categoryNames.size} categories: $categoryNames")
        queue.enqueueAndSend(
            context = context,
            sourcePackage = context.packageName,
            task = LlmTasks.CATEGORY_DEDUPLICATION,
            promptText = promptText,
            targetPackage = COMMANDER_PACKAGE,
            data = categoryNames,
            kind = kind
        )
    }
}
