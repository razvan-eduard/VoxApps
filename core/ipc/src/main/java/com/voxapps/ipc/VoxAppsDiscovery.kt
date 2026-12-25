package com.voxapps.ipc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import com.voxapps.logging.Logger
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * A satellite app that implements the Vox command contract, plus the capability it advertises via
 * `<meta-data>` on its receiver (the NLU [domain] it owns and the [actions] it accepts).
 */
data class VoxAppInfo(
    val packageName: String,
    val label: String,
    val domain: String?,
    val actions: List<String>,
    /** True if signed with the caller's own key — a "first-party" satellite that wins routing ties. */
    val isFirstParty: Boolean = false,
    /** Optional NLU extraction hint the satellite advertises; injected into the prompt. */
    val nluHint: String? = null
)

/**
 * Discovers installed apps that implement the Vox contract (an exported [VoxIpc.ACTION_COMMAND]
 * receiver) and reads their advertised capability from manifest meta-data — no per-app config on the
 * caller. A user's own app that declares the contract self-registers here. [ping] is the live
 * "does it actually respond" check. Shared between vox-commander's "Vox Apps" discovery and Vox Hub's
 * export/import app list — it lives in this module so both can depend on it.
 */
object VoxAppsDiscovery {

    const val COMMANDER_PACKAGE = "com.voxapps.commander"

    /** Between two attempts of [pingUntilReady]. */
    private const val PING_PAUSE_MS = 1_000L

    /**
     * Every satellite's OCR-scan-cleanup and voice-parse flows (Vision's "send to X", Notes'/
     * Expenses'/Calendar's "Scan" entry points, category auto-merge, dedupe/cleanup) forward
     * through Commander's generic LLM hook whenever they ask a model. The broadcast to a missing
     * package just goes nowhere (no crash, no error), so callers gate on this rather than let the
     * user hit that silent dead end — the entry point stays visible, with an explanatory message on
     * tap (see `:core:design`'s `rememberRequirementGate`).
     */
    fun isCommanderInstalled(context: Context): Boolean = isAppInstalled(context, COMMANDER_PACKAGE)

    /** General "is this package installed *and enabled*" check — [isCommanderInstalled] is the
     *  common case, but a scan flow also needs to know whether [VoxIpc.VISION_PACKAGE] itself is
     *  present before even attempting to launch it (a missing target for an explicit-component
     *  `startActivity` throws `ActivityNotFoundException`, a crash rather than the silent-drop
     *  failure mode a missing Commander produces). Checks [ApplicationInfo.enabled] on top of the
     *  installed check, not just presence — a user can disable an app from Android's own App Info
     *  screen (or `adb shell pm disable-user`) without uninstalling it, and `getApplicationInfo`
     *  happily returns that disabled app's info without throwing; a disabled app is exactly as
     *  unreachable for a broadcast/launch as an absent one, so treating it as "not installed" here
     *  is what every caller of this function actually needs. */
    fun isAppInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getApplicationInfo(packageName, 0).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** [packageName]'s own launcher icon, rendered into a square bitmap — null if the package isn't
     *  installed or can't be drawn. Shared so any app wanting to show a sibling app's icon (a
     *  notification action, a chip) doesn't reimplement the drawable-to-bitmap conversion. */
    fun loadAppIconBitmap(context: Context, packageName: String, sizePx: Int = 96): Bitmap? = try {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).also { drawable.setBounds(0, 0, sizePx, sizePx); drawable.draw(it) }
        bitmap
    } catch (e: Exception) {
        null
    }

    fun discover(context: Context): List<VoxAppInfo> {
        val pm = context.packageManager
        val intent = Intent(VoxIpc.ACTION_COMMAND)
        return pm.queryBroadcastReceivers(intent, PackageManager.GET_META_DATA)
            .mapNotNull { ri ->
                val info = ri.activityInfo ?: return@mapNotNull null
                if (info.packageName == context.packageName) return@mapNotNull null
                val md = info.metaData
                val label = md?.getString(VoxIpc.META_LABEL)
                    ?: info.applicationInfo?.loadLabel(pm)?.toString()
                    ?: info.packageName
                val domain = md?.getString(VoxIpc.META_DOMAIN)
                val actions = md?.getString(VoxIpc.META_ACTIONS)
                    ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                val nluHint = md?.getString(VoxIpc.META_NLU_HINT)?.trim()?.takeIf { it.isNotEmpty() }
                VoxAppInfo(
                    packageName = info.packageName,
                    label = label,
                    domain = domain,
                    actions = actions,
                    isFirstParty = isFirstParty(pm, context.packageName, info.packageName),
                    nluHint = nluHint
                )
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    /** OS-level signature check: is [target] signed with the same developer key as [self]? */
    private fun isFirstParty(pm: PackageManager, self: String, target: String): Boolean = try {
        pm.checkSignatures(self, target) == PackageManager.SIGNATURE_MATCH
    } catch (e: Exception) {
        false
    }

    /**
     * Live handshake: sends an ordered [VoxIpc.OP_PING] broadcast and waits for the satellite's
     * `ok` reply. Requires the caller to hold that satellite's COMMAND permission.
     */
    suspend fun ping(context: Context, packageName: String, timeoutMs: Long = 2_000L): Boolean {
        // The flag that voxBroadcast sets is what lets a force-stopped or never-opened app answer
        // this ping directly — no flash sequence, no "open apps first" prompt. Without it the only
        // recovery is to launch its activity (see BalGraceFlash) and ask again. That matters most
        // to com.voxapps.hub.domain.backup.BackupWorker, which cannot launch anything at all and
        // would skip a force-stopped app on every scheduled run.
        //
        // The flash is the fallback: OEMs layer their own app-freeze behaviour on top, and a
        // stopped app is only one of the ways a broadcast goes unanswered.
        val intent = voxBroadcast(VoxIpc.ACTION_COMMAND, packageName).apply {
            putExtra(VoxIpc.EXTRA_PAYLOAD, VoxCommand(op = VoxIpc.OP_PING).toJson())
        }
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                context.sendOrderedBroadcast(
                    intent,
                    null,
                    object : BroadcastReceiver() {
                        override fun onReceive(c: Context, i: Intent) {
                            val result = VoxResult.fromJson(resultData)
                            if (cont.isActive) cont.resume(result?.ok == true)
                        }
                    },
                    null,
                    0,
                    null,
                    null as Bundle?
                )
            }
        } ?: run {
            Logger.d("VoxAppsDiscovery", "Ping to $packageName timed out")
            false
        }
    }

    /**
     * Like [ping], but for callers (namely [com.voxapps.hub.domain.backup.BackupWorker]'s scheduled
     * run) that need to wait out a killed satellite's cold start rather than give up after one short
     * attempt. A single [ping] already cold-starts the target (explicit broadcast to a manifest
     * receiver survives background-broadcast limits), but a short timeout can fire before the
     * *satellite's* own startup (its Application, Room, WorkManager) finishes — especially when several
     * satellites are cold-starting back-to-back in the same background run. Retries with a fresh ping
     * each time (each is a brand-new explicit broadcast, cheap to resend) until one succeeds or
     * [totalTimeoutMs] is exhausted, so a slow-but-eventually-successful wake-up is treated as
     * reachable instead of being silently skipped.
     *
     * A ping can also fail at once: an app whose process dies while it starts lets the broadcast go
     * on without it. So there is a pause between two attempts, or such an app would be started over
     * and over for the whole of [totalTimeoutMs].
     */
    suspend fun pingUntilReady(
        context: Context,
        packageName: String,
        totalTimeoutMs: Long = 30_000L,
        attemptTimeoutMs: Long = 5_000L
    ): Boolean {
        return pingUntilReady(totalTimeoutMs, attemptTimeoutMs, System::currentTimeMillis) { timeoutMs ->
            ping(context, packageName, timeoutMs)
        }
    }

    /** The loop by itself, with its clock and its ping handed in. */
    internal suspend fun pingUntilReady(
        totalTimeoutMs: Long,
        attemptTimeoutMs: Long,
        now: () -> Long,
        ping: suspend (timeoutMs: Long) -> Boolean
    ): Boolean {
        val deadline = now() + totalTimeoutMs
        while (true) {
            val remaining = deadline - now()
            if (remaining <= 0) return false
            if (ping(minOf(attemptTimeoutMs, remaining))) return true
            delay(minOf(PING_PAUSE_MS, (deadline - now()).coerceAtLeast(0)))
        }
    }
}
