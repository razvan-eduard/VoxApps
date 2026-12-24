package com.voxapps.expenses.receiver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.voxapps.expenses.ExpensesApplication
import com.voxapps.expenses.data.TransactionDirection
import com.voxapps.expenses.ui.formatAmount
import com.voxapps.ipc.VoxAppsDiscovery
import com.voxapps.ipc.VoxIpc
import com.voxapps.widget.WidgetMidnightRefresh
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * The presence behind the notification capture, a foreground service with two reasons to run (see
 * [RescanGuard.startIfNeeded]). Under the opt-in permanent notification it keeps this app — and
 * with it its notification listener — alive against an OEM eager to hibernate backgrounded
 * processes. That is the difference between a payment caught live and one only recoverable,
 * redacted, from the shade. Under "recover payments hidden by the system" alone it comes up while a
 * hidden payment waits for a rescan, and takes itself down once none does.
 *
 * A foreground service must show a notification, so that notification is made to earn its place:
 * under the permanent one the lines picked for it, today's spend among them, kept current off the
 * ledger, and — when the platform has hidden a payment — a line counting what waits, with a Rescan
 * action and, where Vision is installed, a Re-scan OCR action to read it back off the screen. The
 * total is not why the service exists; it is what goes on the surface the service needs anyway.
 */
class RescanGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observing = false
    private var lastContent = Content(0.0, 0.0, 0.0, 0.0, 0, "", 0, 0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Foreground within the grant window. A re-delivered start (every resume nudges this
        // service) re-posts whatever was last drawn rather than a zeroed panel, and the ledger
        // fills the real content in from the one standing collector below.
        startForegroundCompat(build(lastContent))
        observe()
        return START_STICKY
    }

    private fun observe() {
        // Every nudge lands here — launch, resume, a stub arriving, the midnight worker — and one
        // collector is the contract: stacking a new one per nudge would redraw the same panel N
        // times per change and never let the extras go.
        if (observing) return
        observing = true
        val container = (applicationContext as ExpensesApplication).container
        scope.launch {
            // Settings ride in the combine too, so flipping a content switch redraws the panel at
            // once rather than waiting for the ledger to move next. The midnight tick rides along
            // for the opposite reason: the ledger being quiet overnight is exactly when "today"
            // moves out from under a figure computed yesterday. The sums convert in the collector
            // (a suspend context), so the transform stays a plain function.
            combine(
                container.expensesRepository.expenses,
                container.pendingNotificationExpenseRepository.pendingFlow,
                container.settingsRepository.settingsFlow,
                container.expensesStateManager.dismissals,
                // Three "just a trigger" signals folded into one Unit-producing flow, since
                // kotlinx.coroutines' typed combine tops out at five: the midnight tick, the shade
                // actually changing (posts/removals for a watched package — see
                // PaymentNotificationListenerService.shadeChanges, what makes redactedStubs' live
                // poll below recompute right when it might have changed rather than only when
                // something else here does), and the exchange-rate cache being refreshed (what the
                // today/week/month sums convert through, below).
                combine(
                    midnightTicks(),
                    PaymentNotificationListenerService.shadeChanges,
                    container.exchangeRateRepository.cacheUpdatedAt
                ) { _, _, _ -> Unit }
            ) { expenses, pending, settings, seen, _ -> ComputeInput(expenses, pending, settings, seen) }
                .collect { (expenses, pending, settings, seen) ->
                    val content = compute(container, expenses, pending, settings, seen)
                    lastContent = content
                    // One notification, present only while it has a reason to be: the standing
                    // dashboard the person asked for, or a redacted payment waiting to be rescanned.
                    // When neither holds, the service takes itself (and its notification) down.
                    if (!settings.permanentNotificationEnabled && content.redactedStubs == 0) {
                        stopForegroundAndSelf()
                        return@collect
                    }
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(content))
                }
        }
    }

    /**
     * A tick at each local midnight, so the day/week/month windows recompute the moment they move.
     * Emits once immediately (combine waits for every source's first value), then re-measures the
     * distance to midnight each day — a DST or timezone shift is wrong for at most one tick. The
     * small cushion puts the recompute safely past the boundary.
     */
    private fun midnightTicks(): Flow<Unit> = flow {
        emit(Unit)
        while (true) {
            delay(WidgetMidnightRefresh.millisUntilNextMidnight() + 250)
            emit(Unit)
        }
    }

    /**
     * The dashboard figures, each mixed-currency expense converted into the home currency the same
     * way the reports and the widget do — not filtered to one currency, which would drop whatever
     * was paid in another. Same-currency is a no-op, so the common single-currency ledger costs no
     * conversion at all.
     */
    private suspend fun compute(
        container: com.voxapps.expenses.di.ExpensesContainer,
        expenses: List<com.voxapps.expenses.data.Expense>,
        pending: List<com.voxapps.expenses.domain.llm.PendingNotificationExpense>,
        settings: com.voxapps.expenses.data.preferences.ExpensesSettings,
        seen: com.voxapps.expenses.data.preferences.Dismissals
    ): Content {
        val home = settings.homeCurrency
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val startOfToday = today.atStartOfDay(zone).toInstant().toEpochMilli()
        val startOfWeek = today.with(DayOfWeek.MONDAY).atStartOfDay(zone).toInstant().toEpochMilli()
        val startOfMonth = today.withDayOfMonth(1).atStartOfDay(zone).toInstant().toEpochMilli()
        suspend fun sumSince(from: Long, dir: TransactionDirection): Double {
            var total = 0.0
            for (e in expenses) {
                if (e.direction != dir || e.dateTime < from) continue
                total += container.exchangeRateRepository.convertToHome(e.totalAmount, e.currencyCode, home) ?: 0.0
            }
            return total
        }
        return Content(
            today = sumSince(startOfToday, TransactionDirection.OUTGOING),
            week = sumSince(startOfWeek, TransactionDirection.OUTGOING),
            month = sumSince(startOfMonth, TransactionDirection.OUTGOING),
            todayIncome = sumSince(startOfToday, TransactionDirection.INCOMING),
            todayCount = expenses.count { it.direction == TransactionDirection.OUTGOING && it.dateTime >= startOfToday },
            currency = home,
            // The same "still new to you" line the main screen's own top banner counts by — see
            // AttentionKind.STAGED — rather than every row ever queued: a person who has already
            // glanced at the backlog once does not need this number climbing back at them for
            // captures they have already acknowledged, only for what arrived since.
            reviewCount = pending.count { it.id > seen.stagedBefore },
            // Live presence, not the stored flag: a stub's redactedStub bit only says what the last
            // read of it found, and can outlive the notification it pointed at (swiped away, replaced,
            // or recovered some other way without this row having been told). Cross-checking against
            // what PaymentNotificationListenerService can currently see in the shade is what makes
            // "can be rescanned" — and the action button it gates — mean what it says: something is
            // really still there to read. Read once, not once per row: it is a system call.
            redactedStubs = run {
                val liveKeys = PaymentNotificationListenerService.activeKeysFrom(settings.paymentSourcePackages)
                pending.count { it.redactedStub && it.sourceKey in liveKeys }
            }
        )
    }

    /** What one recompute needs, carried through [combine] as a single value — a local stand-in for
     *  a five-element tuple, which the standard library does not have one of. */
    private data class ComputeInput(
        val expenses: List<com.voxapps.expenses.data.Expense>,
        val pending: List<com.voxapps.expenses.domain.llm.PendingNotificationExpense>,
        val settings: com.voxapps.expenses.data.preferences.ExpensesSettings,
        val seen: com.voxapps.expenses.data.preferences.Dismissals
    )

    private data class Content(
        val today: Double, val week: Double, val month: Double,
        val todayIncome: Double, val todayCount: Int, val currency: String,
        val reviewCount: Int, val redactedStubs: Int
    )

    private fun build(c: Content): android.app.Notification {
        val app = applicationContext as ExpensesApplication
        val lang = app.container.languageManager
        val settings = app.container.settingsRepository.getSnapshot()
        ensureChannel()

        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        fun money(v: Double) = if (c.currency.isBlank()) "" else formatAmount(v, c.currency)
        // Each line is independent — the person chose which of them earn a place. The rescan line is
        // not one of those: it is an action waiting, and it shows itself whenever something waits.
        val lines = buildList {
            // The dashboard lines belong to the standing notification the person turned on. When it
            // is off and the notification is here only to carry a pending rescan, none of them show
            // — just the one line that is the reason it appeared.
            if (settings.permanentNotificationEnabled) {
                if (settings.notifShowToday) add(lang.getString("guard_fg_today").format(money(c.today)))
                if (settings.notifShowTodayCount) add(lang.counted("guard_fg_count", c.todayCount))
                if (settings.notifShowTodayIncome) add(lang.getString("guard_fg_income").format(money(c.todayIncome)))
                if (settings.notifShowWeek) add(lang.getString("guard_fg_week").format(money(c.week)))
                if (settings.notifShowMonth) add(lang.getString("guard_fg_month").format(money(c.month)))
                if (settings.notifShowReviewCount && c.reviewCount > 0) add(lang.counted("guard_fg_review", c.reviewCount))
            }
            if (c.redactedStubs > 0) add(lang.counted("rescan_persistent_body", c.redactedStubs))
        }
        val body = lines.joinToString("\n").ifBlank { lang.getString("guard_fg_idle") }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(lang.getString("guard_fg_title"))
            .setContentText(lines.firstOrNull() ?: body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (c.redactedStubs > 0) {
            // Left: the same global re-check the settings screen's own button already offers,
            // exposed here too since this is where a stuck stub is actually noticed.
            val forceRecheck = PendingIntent.getBroadcast(
                this, 2,
                Intent(this, ExpenseActionReceiver::class.java).setAction(RescanGuard.ACTION_FORCE_RECHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, lang.getString("rescan_action"), forceRecheck)

            // Right, only when Vision is there to do the OCR fallback this relies on.
            if (VoxAppsDiscovery.isAppInstalled(this, VoxIpc.VISION_PACKAGE)) {
                val rescanOcr = PendingIntent.getBroadcast(
                    this, 1,
                    Intent(this, ExpenseActionReceiver::class.java).setAction(RescanGuard.ACTION_RESCAN),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val visionIcon = VoxAppsDiscovery.loadAppIconBitmap(this, VoxIpc.VISION_PACKAGE)
                    ?.let { IconCompat.createWithBitmap(it) }
                builder.addAction(
                    NotificationCompat.Action.Builder(visionIcon, lang.getString("rescan_ocr_action"), rescanOcr).build()
                )
            }
        }
        return builder.build()
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val lang = (applicationContext as ExpensesApplication).container.languageManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, lang.getString("guard_fg_channel"), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "guard_presence"
        private const val NOTIFICATION_ID = 0x2E5CB
    }
}
