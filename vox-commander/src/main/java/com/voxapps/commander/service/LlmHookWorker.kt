package com.voxapps.commander.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.voxapps.commander.R
import com.voxapps.commander.VoxApplication
import com.voxapps.commander.domain.intent.RawPromptOutcome
import com.voxapps.commander.domain.intent.interpreter.NluIntentParser
import com.voxapps.logging.Logger
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxLlmRequest
import com.voxapps.ipc.VoxLlmResult
import java.io.File

private const val LLM_CHANNEL_ID = "llm_hook_channel"

/**
 * Runs the actual (potentially slow) LLM call for a request handed off by [LlmHookReceiver], then
 * fires a separate, asynchronous explicit-intent reply back to the requesting satellite. Commander
 * stays domain-agnostic here — it applies only generic cleanup
 * ([NluIntentParser.cleanGenericOutput]) to the LLM's raw output, never validating or understanding
 * the `task`-specific shape the caller expects.
 *
 * Runs as a WorkManager job with expedited priority, so that background management such as Honor's
 * is less likely to block it. Only where Android has no expedited jobs of its own does WorkManager
 * run it as a foreground service, with the notification from [getForegroundInfo]. Beyond the quota
 * for expedited work it runs as ordinary work.
 */
class LlmHookWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private val TAG = "LlmHookWorker"

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val container = (applicationContext as VoxApplication).container
        val title = container.languageManager.getString("notif_llm_processing")
        // A channel must exist before a notification can post on O+; this worker runs without the
        // wake-word service, so it registers its own instead of borrowing that service's channel.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(android.app.NotificationManager::class.java)
            manager?.createNotificationChannel(
                android.app.NotificationChannel(
                    LLM_CHANNEL_ID, "LLM Processing", android.app.NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, LLM_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return ForegroundInfo(105, notification)
    }

    override suspend fun doWork(): Result {
        // See EXTRA_LLM_PAYLOAD_FILE's doc comment (LlmHookReceiver.kt) — the actual payload is
        // staged to a cache file to stay under WorkManager Data's hard size cap. The file is
        // deleted only on a TERMINAL outcome below, never on read: a long decode can get the
        // worker stopped and rescheduled by the OS, and the rescheduled run re-reads this same
        // file — deleting on read would turn every such stop into a permanent "no valid request"
        // failure for a request that is perfectly retryable.
        val payloadPath = inputData.getString(EXTRA_LLM_PAYLOAD_FILE)
        val payloadFile = payloadPath?.let { File(it) }
        val payloadJson = try {
            payloadFile?.readText()
        } catch (e: Exception) {
            Logger.log("LlmHookWorker: failed reading payload file: ${e.message}", TAG)
            null
        }
        val request = VoxLlmRequest.fromJson(payloadJson)
        if (request == null) {
            Logger.log("LlmHookWorker: no valid request in input data", TAG)
            payloadFile?.delete()
            return Result.failure()
        }

        Logger.log("LlmHookWorker: processing [${request.task}] from ${request.sourcePackage}", TAG)
        val container = (applicationContext as VoxApplication).container

        return try {
            val outcome = container.llmHookEngineSelector.run(request.promptText, request.attachmentUri)
            val result = when (outcome) {
                is RawPromptOutcome.Success -> VoxLlmResult(
                    task = request.task,
                    status = VoxLlmResult.STATUS_SUCCESS,
                    rawJson = NluIntentParser.cleanGenericOutput(outcome.rawText)
                )
                is RawPromptOutcome.Error -> VoxLlmResult(
                    task = request.task,
                    status = VoxLlmResult.STATUS_ERROR,
                    error = outcome.reason
                )
            }
            replyToSource(request.sourcePackage, result)
            Logger.log("LlmHookWorker: replied with status=${result.status} [Error: ${result.error}]", TAG)
            payloadFile?.delete()
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The OS stopped the worker (not a model failure): no reply — an error reply here
            // makes the caller give up on a request WorkManager is about to re-run — and the
            // payload file stays for that re-run to read.
            Logger.log("LlmHookWorker: stopped mid-decode, leaving request for the rescheduled run", TAG)
            throw e
        } catch (e: Exception) {
            Logger.log("LlmHookWorker: processing failed: ${e.message}", TAG)
            replyToSource(
                request.sourcePackage,
                VoxLlmResult(task = request.task, status = VoxLlmResult.STATUS_ERROR, error = "Internal error: ${e.message}")
            )
            payloadFile?.delete()
            Result.failure()
        }
    }

    private fun replyToSource(sourcePackage: String, result: VoxLlmResult) {
        val pm = applicationContext.packageManager
        val same = try {
            @Suppress("DEPRECATION")
            pm.checkSignatures(applicationContext.packageName, sourcePackage) == PackageManager.SIGNATURE_MATCH
        } catch (e: Exception) {
            false
        }
        if (!same) {
            Logger.log("Refusing LLM reply — signature mismatch for $sourcePackage", TAG)
            return
        }
        applicationContext.sendBroadcast(
            Intent(VoxIpc.ACTION_LLM_RESULT)
                .setPackage(sourcePackage)
                .putExtra(VoxIpc.EXTRA_LLM_PAYLOAD, result.toJson())
        )
    }
}
