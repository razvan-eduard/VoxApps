package com.voxapps.ipc

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.delay

/**
 * Wakes satellite apps out of Android's "stopped" state so they can answer an IPC broadcast, then
 * hands focus back to the caller.
 *
 * An app the user force-stopped (or never launched since install) is flagged stopped, and a stopped
 * app receives only the broadcasts sent with [Intent.FLAG_INCLUDE_STOPPED_PACKAGES]. An
 * export/import/schema request has that flag, so this is the fallback for a target that stays
 * silent all the same. Launching its activity clears the stopped flag. The timings below are the
 * load-bearing part:
 *
 * - Each target needs **its own** `startActivity` call. Batching them into one `startActivities`
 *   avoids BAL blocking but never lets the non-final entries actually resume — a process spawns for
 *   them, and their stopped flag stays true. Only reaching RESUMED (visible), not merely started,
 *   clears it.
 * - [LAUNCH_SETTLE_MS] has to be long enough for a real activity transition, and short enough to
 *   keep the caller's next `startActivity` inside its post-tap background-activity-launch grace
 *   window. Past that window Android blocks the launch and logs "Background activity launch
 *   blocked!". The delays add up along the chain: with several targets a later launch, or the
 *   return to the caller, can still fall outside it, so the caller has to check which targets
 *   answer afterwards.
 * - [REFOCUS_SETTLE_MS] then lets the caller's own activity come back to the foreground before the
 *   IPC requests go out.
 *
 * Lives in `:core:ipc` because the requests it is the fallback for are this module's, and so that
 * its callers (Hub's export and import retries, Commander's schema refresh) share one sequence with
 * one tuning.
 */
object BalGraceFlash {
    const val LAUNCH_SETTLE_MS = 350L
    const val REFOCUS_SETTLE_MS = 300L

    /**
     * Launches each of [packages] in turn, then returns focus to [context]'s own app.
     *
     * Packages with no launcher intent are skipped — there is nothing to flash.
     */
    suspend fun flashThenRefocus(context: Context, packages: Collection<String>) {
        // startActivity goes through the caller's own [context], deliberately not
        // context.applicationContext. An Activity context supplies a sourceRecord to the framework's
        // activity starter and takes an earlier allow-path in the background-activity-launch check;
        // from an application context the decision falls back to process-state heuristics. The
        // timings above hold for the path that each caller takes, so the identity of the caller is
        // not a free variable to change: Hub passes its Activity, Commander's registry an
        // application context.
        for (pkg in packages) {
            context.packageManager.getLaunchIntentForPackage(pkg)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                delay(LAUNCH_SETTLE_MS)
            }
        }
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        delay(REFOCUS_SETTLE_MS)
    }
}
