package com.voxapps.ipc

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * How the retry machinery reaches an app's queue: the Application implements this. The worker
 * runs inside whichever app scheduled it, so the cast is to the one object every satellite
 * already has — its own Application — rather than to any app-specific class this module would
 * otherwise have to know. The interface and the worker live beside the entity, DAO and queue they
 * serve, so no satellite needs a copy of its own.
 */
interface VoxLlmQueueHost {
    val voxLlmRequestQueue: VoxLlmRequestQueue
}

/**
 * Runs every 15 minutes (see [PendingLlmRequestScheduler]) and re-dispatches any durably-queued
 * LLM request that has gone unanswered — recovers a broadcast Commander silently dropped
 * (stopped/killed at send time, briefly uninstalled) without any user action. The staleness
 * window and retry budget are the queue's own policy; see [VoxLlmRequestQueue]. A run in which
 * nothing could answer spends none of that budget; see [canBeAnswered].
 */
class PendingLlmRequestRetryWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        (applicationContext as? VoxLlmQueueHost)
            ?.voxLlmRequestQueue
            ?.retryStale(applicationContext) {
                canBeAnswered(isOnline(applicationContext)) {
                    VoxCapabilityClient.isLocalEngine(applicationContext)
                }
            }
        return Result.success()
    }

    /** Whether the phone has a connection that claims to reach the internet. */
    private fun isOnline(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        return manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}

/**
 * Whether a stored request has any chance of an answer now.
 *
 * It goes to Commander, which is on this phone, so a model that runs on the device needs no
 * network. A remote one does, and sending to it while the phone is offline would only use up the
 * attempts of the row. [localEngine] is asked only without a network, and a Commander that does not
 * answer it counts as one with a model on the device, see [VoxCapabilityClient.isLocalEngine].
 */
internal suspend fun canBeAnswered(online: Boolean, localEngine: suspend () -> Boolean): Boolean =
    online || localEngine()

/**
 * Schedules the recurring [PendingLlmRequestRetryWorker] run. No user-facing on/off setting: the
 * worker is a cheap no-op when the queue is empty, so it is simplest to always keep it
 * scheduled. 15 minutes is WorkManager's minimum periodic interval — the shortest cadence
 * available for recovering a request whose broadcast to Commander never got a reply. It waits for
 * no network: the worker decides about that itself, see [canBeAnswered]. The policy is UPDATE, so
 * an install that has the work scheduled under other conditions takes these over.
 */
object PendingLlmRequestScheduler {
    private const val UNIQUE_WORK_NAME = "pending_llm_request_retry"

    fun ensureScheduled(context: Context) {
        val request = PeriodicWorkRequestBuilder<PendingLlmRequestRetryWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(UNIQUE_WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}
