package com.voxapps.notes.domain.llm

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.voxapps.ipc.VoxRequestKind
import com.voxapps.notes.NotesApplication
import kotlinx.coroutines.flow.first

/**
 * Scheduled counterpart of the manual "Auto-Merge Categories" button — gathers the current category
 * list + language and fires the same [CategoryMergeRequestSender] call, for all of them. The async LLM reply
 * (and the actual merge) is handled independently by [com.voxapps.notes.receiver.LlmResultReceiver]
 * whenever it lands, so this worker's job is done as soon as the request is durably enqueued — no
 * need to pre-check whether Commander is installed, [CategoryMergeRequestSender] routes through
 * [com.voxapps.ipc.VoxLlmRequestQueue] regardless, which self-heals if Commander is installed later.
 */
class CategoryAutoMergeWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as NotesApplication).container
        val categoryNames = container.notesRepository.categories.first().map { it.name }
        val language = container.settingsRepository.getSnapshot().language
        CategoryMergeRequestSender.send(
            applicationContext, container.pendingLlmRequestQueue, categoryNames, language, VoxRequestKind.WHOLE_LIST
        )
        return Result.success()
    }
}
