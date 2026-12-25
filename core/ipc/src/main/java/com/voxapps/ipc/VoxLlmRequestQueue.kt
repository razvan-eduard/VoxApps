package com.voxapps.ipc

import android.content.Context
import java.util.UUID

/** What a request is about, which decides what becomes of an earlier one under the same task that
 *  still waits for its answer. */
enum class VoxRequestKind {
    /** One thing that was captured or picked: a spoken note, a scanned page, one inserted record, the
     *  categories that a person ticked. Two of them are two requests. */
    CAPTURE,

    /** A job over a whole list as it stands now: a search for duplicates, a merge of categories. A
     *  later one sees all that an earlier one would, so it takes the place of that. */
    WHOLE_LIST
}

/**
 * Wraps a raw `ACTION_LLM_PROCESS` broadcast with durable, retryable delivery: [enqueueAndSend]
 * persists the request before attempting to send it, so a broadcast Android silently drops is
 * recovered by a later [retryStale] pass instead of vanishing outright.
 *
 * [voxBroadcast] does handle the stopped-app case, see there. What it cannot cover is the rest of
 * why a fire-and-forget broadcast goes unanswered: there is no delivery confirmation at all, the
 * target may be mid-reinstall, or its process may die after receiving the request but before
 * replying. Those are what the queue exists for. A fresh request id rides along as a trailing
 * segment of [VoxLlmRequest.task] — [VoxLlmResult.task] round-trips its input verbatim (Commander
 * never interprets it), so Commander need not know of it. Callers extract that trailing segment
 * from a reply via [splitRequestId] before feeding the un-tagged task string into their own
 * parsing, then call [markFulfilled] once the reply settles the request.
 *
 * [sender] defaults to a real broadcast but is an injectable seam — the queue's actual bookkeeping
 * (what gets persisted, which rows count as stale, when a row is removed) is unit-testable against a
 * mocked [PendingLlmRequestDao] and a no-op [sender] without needing Robolectric just to construct an
 * intent, matching this codebase's existing convention of not unit-testing thin Android-glue code.
 */
class VoxLlmRequestQueue(
    private val dao: PendingLlmRequestDao,
    private val sender: (Context, VoxLlmRequest, String) -> Unit = ::defaultSend
) {

    /**
     * Stores the request and sends it, or sends the stored one again where the same request still
     * waits. [data] holds the text that [promptText] was built from, or the ids of a list, and tells
     * two requests under one [task] apart. [kind] says whether the request takes the place of its
     * own earlier ones.
     *
     * @return the id under which the answer comes back, see [splitRequestId].
     */
    suspend fun enqueueAndSend(
        context: Context,
        sourcePackage: String,
        task: String,
        promptText: String,
        targetPackage: String,
        data: List<String> = emptyList(),
        attachmentUri: String? = null,
        kind: VoxRequestKind = VoxRequestKind.CAPTURE
    ): String {
        // One pending row per (source, target, task, data). Every capture path that can rediscover
        // the same work — a listener reconnect, a manual force-check, a periodic sweep — funnels
        // through here. With a fresh requestId each time, the same notification would hold several
        // live rows at once, each independently processed, each independently answered. Re-sending
        // the stored row instead keeps delivery durable (that is the send below) without
        // multiplying the request. The task string alone is not the identity: some callers encode
        // what the request is about in it (notification key, expense id, ...), and for others it
        // names no more than the kind of request, which is the same for every spoken note. What
        // tells two of those apart is the text they were built from, which is their data. Rows past
        // the retry cap dedupe too — an explicit re-enqueue is exactly the manual retry that should
        // reach a dormant row.
        val underThisTask = dao.getAll().mapNotNull { row ->
            VoxLlmRequest.fromJson(row.payloadJson)
                ?.takeIf {
                    row.targetPackage == targetPackage && it.sourcePackage == sourcePackage &&
                        splitRequestId(it.task).first == task
                }
                ?.let { row to it }
        }
        val duplicate = underThisTask.firstOrNull { (_, request) -> request.data == data }
        // A list that changes with every record would otherwise add a row with each run for as long
        // as nobody answers.
        val replaced = if (kind == VoxRequestKind.WHOLE_LIST) underThisTask - setOfNotNull(duplicate) else emptyList()
        if (duplicate != null) {
            val (row, stored) = duplicate
            replaced.forEach { dao.deleteByRequestId(it.first.requestId) }
            dao.incrementAttempt(row.requestId, System.currentTimeMillis())
            sender(context, stored, row.targetPackage)
            return row.requestId
        }

        val requestId = UUID.randomUUID().toString()
        val request = VoxLlmRequest(
            sourcePackage = sourcePackage,
            task = "$task:$requestId",
            promptText = promptText,
            data = data,
            attachmentUri = attachmentUri
        )
        val now = System.currentTimeMillis()
        dao.insert(
            PendingLlmRequestEntity(
                requestId = requestId,
                payloadJson = request.toJson(),
                targetPackage = targetPackage,
                createdAt = now,
                attemptCount = 1,
                lastAttemptAt = now
            )
        )
        replaced.forEach { dao.deleteByRequestId(it.first.requestId) }
        sender(context, request, targetPackage)
        return requestId
    }

    /**
     * Whether [requestId] is still waiting for an answer.
     *
     * One request can be answered more than once: a re-captured notification re-sends the stored row
     * rather than creating a second one, so the same id goes out twice and comes back twice. The
     * first reply is the one that means something; a satellite can ask this before acting on a
     * later one instead of discovering the repetition when its own database refuses the write.
     *
     * A null id — a task that never went through this queue — is treated as pending, since there is
     * nothing here that could say otherwise.
     */
    suspend fun isPending(requestId: String?): Boolean =
        requestId == null || dao.getByRequestId(requestId) != null

    /** Deletes the pending row of [requestId], which ends its re-sending — called once a reply
     *  settles the request. Whether an error reply does is the caller's to say: most take it for a
     *  *definitive* answer, not a delivery failure, while Expenses' notification capture takes it
     *  for an outage and leaves the row to the retry worker. Idempotent: a requestId with no
     *  matching row (already removed by a retry race, or never tracked) is a silent no-op. */
    suspend fun markFulfilled(requestId: String) {
        dao.deleteByRequestId(requestId)
    }

    /**
     * The input this app sent under [requestId] — the first entry of the request's `data`. That is
     * the text the prompt was built from for a spoken or a scanned capture, the two that ask here. A
     * notification puts its title first, and a job over a list the ids or the names in it.
     *
     * For recovering what the device could have established on its own, once an answer comes back:
     * the reply carries only the answer, so without this the question is gone by the time there is
     * something to check it against. Must be read *before* [markFulfilled], which deletes the row.
     *
     * Null when nothing was queued here — which is the case when Commander composed the request
     * itself from a cached schema. On that path the input comes back on the reply instead, as
     * [VoxLlmResult.input].
     */
    suspend fun originalInput(requestId: String?): String? {
        val id = requestId ?: return null
        val row = dao.getByRequestId(id) ?: return null
        return VoxLlmRequest.fromJson(row.payloadJson)?.data?.firstOrNull()?.takeIf { it.isNotBlank() }
    }

    /** Re-dispatches every row whose last attempt is older than [staleAfterMillis] and hasn't yet hit
     *  [maxAttempts] — called from each app's periodic retry worker. [canBeAnswered] is asked once,
     *  where there is such a row at all; a no leaves the rows as they are, with no attempt spent.
     *  Rows that exhaust [maxAttempts] are left in place rather than deleted, so they stay
     *  inspectable instead of silently vanishing a second time. */
    suspend fun retryStale(
        context: Context,
        staleAfterMillis: Long = DEFAULT_STALE_AFTER_MILLIS,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        canBeAnswered: suspend () -> Boolean = { true }
    ) {
        val threshold = System.currentTimeMillis() - staleAfterMillis
        val stale = dao.getStale(threshold, maxAttempts)
        if (stale.isEmpty() || !canBeAnswered()) return
        for (entry in stale) {
            val request = VoxLlmRequest.fromJson(entry.payloadJson) ?: continue
            dao.incrementAttempt(entry.requestId, System.currentTimeMillis())
            sender(context, request, entry.targetPackage)
        }
    }

    /**
     * Re-sends everything now, including what the app had given up on.
     *
     * A person pressing this is telling the app that whatever was wrong — no engine installed, no
     * signal, a Commander that was not running — is no longer wrong, which is a reason to try that
     * the retry budget knows nothing about. So the budget is returned first, and then the same
     * dispatch the worker uses runs with no staleness window at all.
     */
    suspend fun retryEverythingNow(context: Context, maxAttempts: Int = DEFAULT_MAX_ATTEMPTS) {
        dao.resetAllAttempts()
        retryStale(context, staleAfterMillis = 0L, maxAttempts = maxAttempts)
    }

    /** Forgets the rows the budget has run out on — see [PendingLlmRequestDao.deleteExhausted]. */
    suspend fun forgetGivenUp(maxAttempts: Int = DEFAULT_MAX_ATTEMPTS) = dao.deleteExhausted(maxAttempts)

    /** Forgets one, whatever state it is in. */
    suspend fun forget(requestId: String) = dao.deleteByRequestId(requestId)

    companion object {
        /** How long a row may sit unanswered before the periodic worker re-dispatches it. */
        val DEFAULT_STALE_AFTER_MILLIS: Long = java.util.concurrent.TimeUnit.MINUTES.toMillis(5)

        /** At the retry worker's cadence this is hours of retrying before a row is left dormant —
         *  not deleted, so it stays inspectable — rather than retried forever.
         *
         *  Defaults live here rather than in each app because they are policy of *this* queue: with
         *  a copy in each satellite, a change to the retry budget has to reach every copy, or they
         *  silently diverge. */
        const val DEFAULT_MAX_ATTEMPTS = 50

        private fun defaultSend(context: Context, request: VoxLlmRequest, targetPackage: String) {
            context.sendBroadcast(
                voxBroadcast(VoxIpc.ACTION_LLM_PROCESS, targetPackage)
                    .putExtra(VoxIpc.EXTRA_LLM_PAYLOAD, request.toJson())
            )
        }

        private val UUID_REGEX = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

        /** Splits the trailing requestId segment [enqueueAndSend] appended off of a replied
         *  [VoxLlmResult.task], returning the original (un-tagged) task string alongside it — pass
         *  the first component wherever existing code expects the task string it originally sent. A
         *  task that doesn't end in a UUID segment (predates this convention, or was never routed
         *  through the queue) is returned unchanged with a null requestId rather than mis-split. */
        fun splitRequestId(taggedTask: String): Pair<String, String?> {
            val idx = taggedTask.lastIndexOf(':')
            if (idx < 0) return taggedTask to null
            val candidate = taggedTask.substring(idx + 1)
            if (!UUID_REGEX.matches(candidate)) return taggedTask to null
            return taggedTask.substring(0, idx) to candidate
        }
    }
}
