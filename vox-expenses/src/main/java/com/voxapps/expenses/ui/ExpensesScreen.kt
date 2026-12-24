package com.voxapps.expenses.ui

import com.voxapps.expenses.domain.accounts.BankAccountTree
import java.util.Date
import java.text.DateFormat
import com.voxapps.expenses.state.sortKeyOf
import com.voxapps.expenses.state.ExpenseFilterSummary
import com.voxapps.design.filter.VoxFilterSummary
import com.voxapps.design.filter.VoxFilterButton
import android.widget.Toast
import androidx.compose.material.icons.filled.SendToMobile
import com.voxapps.ipc.VoxDataTransferClient
import com.voxapps.design.picklist.VoxSyncDevice
import com.voxapps.design.picklist.VoxDevicePickerSheet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Assessment
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voxapps.attachments.ui.rememberVisionCaptureLauncher
import com.voxapps.calendar.CalendarView
import com.voxapps.design.DoubleBackToExitHandler
import com.voxapps.design.VoxConfirmDialog
import com.voxapps.design.SpeedDialAction
import com.voxapps.design.SpeedDialFab
import com.voxapps.design.effects.TodayEffect
import com.voxapps.design.effects.TodayEffectStyle
import com.voxapps.expenses.ExpensesApplication
import com.voxapps.expenses.data.ExpenseWithDetails
import com.voxapps.design.selection.VoxSelectionBackHandler
import com.voxapps.design.selection.VoxSelectionBar
import com.voxapps.design.selection.rememberVoxSelection
import com.voxapps.design.settings.VoxPendingStrip
import com.voxapps.expenses.domain.health.ExpenseGap
import com.voxapps.expenses.domain.health.ExpenseGaps
import com.voxapps.expenses.ui.settings.SettingsPage
import com.voxapps.expenses.data.preferences.AttentionKind
import com.voxapps.expenses.data.preferences.ExpensesSettings
import com.voxapps.expenses.data.preferences.Dismissals
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.expenses.data.RecurringPayment
import com.voxapps.expenses.domain.llm.ExpenseScanRequestSender
import com.voxapps.expenses.domain.llm.LlmTasks
import com.voxapps.expenses.domain.recurring.PaymentPredictor
import com.voxapps.expenses.state.ExpensesStateManager
import com.voxapps.expenses.state.ExpensesUiState
import com.voxapps.expenses.state.FilterValue
import com.voxapps.expenses.state.SortMode
import com.voxapps.ipc.VoxAppsDiscovery
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxOcrRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpensesScreen(
    state: ExpensesUiState.Unlocked,
    /** The whole narrowed list, for everything that needs all of it at once — select-all, the day
     *  dots, the calendar layout, predictions, bulk edit. Null until the first snapshot arrives,
     *  which is not the same thing as an empty ledger. */
    expenses: List<ExpenseWithDetails>?,
    /** The same rows as a paging window — what the scrolling list actually renders. */
    paged: LazyPagingItems<ExpenseWithDetails>,
    stateManager: ExpensesStateManager,
    calendarViewEnabled: Boolean,
    language: String,
    onAddExpense: () -> Unit,
    onEditExpense: (ExpenseWithDetails) -> Unit,
    onOpenSettings: () -> Unit,
    /** Straight to one settings page — a count of waiting rules wants the rules, not a menu. */
    onOpenSettingsAt: (SettingsPage) -> Unit = { onOpenSettings() },
    onOpenReports: () -> Unit,
    onOpenArchive: () -> Unit = {},
    todayEffect: TodayEffect = TodayEffect.NONE,
    todayEffectStyle: TodayEffectStyle = TodayEffectStyle.RING,
    todayEffectPrimaryColor: Color = Color(0xFFFF6D00),
    todayEffectSecondaryColor: Color? = null,
    todayEffectSpeed: Float = 1f
) {
    val languageManager = LocalLanguageManager.current
    val context = LocalContext.current
    val container = (context.applicationContext as ExpensesApplication).container
    var showFilterSheet by remember { mutableStateOf(false) }
    // Picking records out of the list to do one thing to all of them. Nothing is persisted: a
    // selection is about what you are doing right now, and one that survived leaving the screen
    // would be a set of records quietly staged for an edit nobody remembers starting.
    val selection = rememberVoxSelection<Long>()
    var showBulkEdit by remember { mutableStateOf(false) }
    var confirmingArchive by remember { mutableStateOf(false) }
    var confirmingDelete by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    var showDevicePicker by remember { mutableStateOf(false) }
    // Null while the ask to Hub is in flight — the sheet reads that as "loading", an empty list as
    // "nothing paired".
    var syncDevices by remember { mutableStateOf<List<VoxSyncDevice>?>(null) }
    // Scan needs Vision installed to even launch, and gatedScan below asks for Commander too, which
    // the cleanup of the read text goes to. The buttons stay visible without them, with an
    // explanatory toast on tap naming whichever one is actually missing, rather than silently
    // failing (or crashing, for the Vision case) if either isn't installed.
    val visionInstalled = remember { VoxAppsDiscovery.isAppInstalled(context, VoxIpc.VISION_PACKAGE) }
    val commanderInstalled = remember { VoxAppsDiscovery.isCommanderInstalled(context) }

    val recurring by stateManager.recurringPayments.collectAsStateWithLifecycle(initialValue = emptyList())
    val confirmedVendorKeys = remember(recurring) {
        recurring.filter { it.confirmed }.map { it.vendorKey }.toSet()
    }
    // A filtered list is a question about what happened; a prediction is not an answer to it. Rather
    // than guess whether a payment that hasn't happened would satisfy it, a list narrowed by date,
    // bank, vendor, location or category shows no predictions. The other filters are not looked at.
    val filtered = state.dateFrom != null || state.dateTo != null ||
        state.selectedBank != null || state.selectedVendor != null ||
        state.selectedLocation != null || state.selectedCategoryId != null
    val snapshot = expenses.orEmpty()
    val predictedPayments = remember(recurring, snapshot, filtered) {
        if (filtered) emptyList() else PaymentPredictor.predict(
            confirmed = recurring,
            nowMillis = System.currentTimeMillis()
        ) { payment ->
            // The arrangement records its own last arrival, so this fires when the ledger knows
            // about a payment the arrangement missed — a restored backup, or a bookkeeping failure
            // that was logged rather than thrown. Predicting a bill already paid is the one mistake
            // worth a second check.
            snapshot.any {
                it.expense.dateTime > payment.lastSeenAt &&
                    RecurringPayment.vendorKeyOf(it.expense.vendor) == payment.vendorKey
            }
        }
    }

    // Scan: single/stitch/batch (see VoxOcrRequest.captureMode) — one launch, one reply at most,
    // handled entirely by OcrResultReceiver.handlePendingScanCreate. No Compose-side state needed
    // here at all: Vision holds the shots of a session itself and sends them together.
    val scanSingle = rememberVisionCaptureLauncher(
        baseTask = "${LlmTasks.EXPENSE_SCAN_CLEANUP}:pending-create", hint = null, produceOCR = true,
        captureMode = VoxOcrRequest.CAPTURE_MODE_SINGLE, tableMode = true
    )
    val scanStitch = rememberVisionCaptureLauncher(
        baseTask = "${LlmTasks.EXPENSE_SCAN_CLEANUP}:pending-create", hint = null, produceOCR = true,
        captureMode = VoxOcrRequest.CAPTURE_MODE_STITCH, tableMode = true
    )
    val scanBatch = rememberVisionCaptureLauncher(
        baseTask = "${LlmTasks.EXPENSE_SCAN_CLEANUP}:pending-create", hint = null, produceOCR = true,
        captureMode = VoxOcrRequest.CAPTURE_MODE_BATCH, tableMode = true
    )
    // A picked file's read grant lives only as long as this composition's activity result — staging
    // (plus a PDF's page rendering) happens right here in the callback, off the main thread, and the
    // rest of the flow is one headless Vision request for all the pages, whose reply goes to
    // OcrResultReceiver as those of the camera paths above do.
    val scanScope = rememberCoroutineScope()
    val scanFromFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scanScope.launch(Dispatchers.IO) {
            if (!ExpenseScanRequestSender.sendHeadlessFileCreate(context, uri)) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, languageManager.getString("scan_file_failed"), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    fun gatedScan(action: () -> Unit) {
        if (visionInstalled && commanderInstalled) {
            action()
        } else {
            Toast.makeText(
                context,
                languageManager.getString(if (!visionInstalled) "vision_required_message" else "commander_required_message"),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val scanActions = listOf(
        SpeedDialAction(Icons.Filled.PhotoCamera, languageManager.getString("capture_mode_single")) { gatedScan(scanSingle) },
        SpeedDialAction(Icons.Filled.Layers, languageManager.getString("capture_mode_stitch")) { gatedScan(scanStitch) },
        SpeedDialAction(Icons.Filled.BurstMode, languageManager.getString("capture_mode_batch")) { gatedScan(scanBatch) },
        SpeedDialAction(Icons.Filled.FileOpen, languageManager.getString("scan_from_file")) {
            gatedScan { scanFromFile.launch(arrayOf("image/*", "application/pdf")) }
        }
    )

    // Amount-sorted order isn't chronological, so it doesn't fit a per-day calendar layout — a
    // derived rule, no extra persisted state: clearing the sort (the chip's X) automatically
    // restores the calendar view if the underlying setting is on.
    val effectiveViewIsCalendar = calendarViewEnabled && !state.isAmountSort

    val onCardClick: (ExpenseWithDetails) -> Unit = { ewd ->
        selection.tap(ewd.expense.id) { onEditExpense(ewd) }
    }
    val onCardLongClick: (ExpenseWithDetails) -> Unit = { ewd -> selection.start(ewd.expense.id) }

    // Leaving the app is what back means only when there is nothing smaller to leave first.
    DoubleBackToExitHandler(
        message = languageManager.getString("press_back_again_to_exit"),
        enabled = !selection.active
    )
    VoxSelectionBackHandler(selection)

    Scaffold(
        topBar = {
            if (selection.active) {
                VoxSelectionBar(
                    count = selection.size,
                    title = { languageManager.counted("selection_mode_count", it) },
                    onClose = { selection.clear() },
                    closeContentDescription = languageManager.getString("cancel")
                ) {
                    // One control for both halves of the same thought. Taking none leaves the mode
                    // with it, because a selection of nothing is not a mode, it is the list again.
                    val listed = snapshot.map { it.expense.id }
                    val allPicked = listed.isNotEmpty() && selection.ids.containsAll(listed)
                    IconButton(onClick = {
                        if (allPicked) selection.clear() else selection.selectAll(listed)
                    }) {
                        Icon(
                            Icons.Filled.Checklist,
                            contentDescription = languageManager.getString(
                                if (allPicked) "selection_select_none" else "selection_select_all"
                            )
                        )
                    }
                    IconButton(onClick = { showBulkEdit = true }) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = languageManager.getString("selection_edit")
                        )
                    }
                    IconButton(onClick = { showDevicePicker = true }) {
                        Icon(
                            Icons.Filled.SendToMobile,
                            contentDescription = languageManager.getString("selection_sync_with_device")
                        )
                    }
                    IconButton(onClick = { confirmingArchive = true }) {
                        Icon(
                            Icons.Filled.Archive,
                            contentDescription = languageManager.getString("selection_archive")
                        )
                    }
                    // Red, and last: the one action here that cannot be taken back.
                    IconButton(onClick = { confirmingDelete = true }) {
                        Icon(
                            Icons.Filled.DeleteForever,
                            contentDescription = languageManager.getString("selection_delete_forever"),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            } else {
                TopAppBar(
                    title = { Text(languageManager.getString("expenses_title")) },
                    actions = {
                        IconButton(onClick = onOpenReports) {
                            Icon(Icons.Filled.Assessment, contentDescription = languageManager.getString("reports_title"))
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Filled.Settings, contentDescription = languageManager.getString("settings"))
                        }
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = languageManager.getString("more"))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            // Choosing every record without picking one first. The list a filter has
                            // narrowed is usually the whole point — "the twelve that have no card" is
                            // a set somebody wants to act on as a set, and reaching it by holding one
                            // record and then finding a second control is two gestures too many.
                            //
                            // It takes what the filter defines rather than what the calendar layout
                            // happens to be showing, exactly as the bar's own select-all does; the
                            // count in the bar says immediately how many that turned out to be.
                            DropdownMenuItem(
                                text = { Text(languageManager.getString("selection_select_all")) },
                                leadingIcon = { Icon(Icons.Filled.Checklist, contentDescription = null) },
                                enabled = snapshot.isNotEmpty(),
                                onClick = {
                                    menuOpen = false
                                    selection.selectAll(snapshot.map { it.expense.id })
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(languageManager.getString("archive_title")) },
                                leadingIcon = { Icon(Icons.Filled.Archive, contentDescription = null) },
                                onClick = { menuOpen = false; onOpenArchive() }
                            )
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            // Nothing to add while choosing what to change: the buttons would sit over the list
            // being chosen from, offering the one action the mode is not about.
            if (!selection.active) Column(horizontalAlignment = Alignment.End) {
                SpeedDialFab(
                    actions = scanActions,
                    mainIcon = Icons.Filled.DocumentScanner,
                    mainContentDescription = languageManager.getString("scan_receipt"),
                    modifier = Modifier.padding(bottom = 12.dp)
                )
                FloatingActionButton(onClick = onAddExpense) {
                    Icon(Icons.Filled.Add, contentDescription = languageManager.getString("add_expense"))
                }
            }
        }
    ) { padding ->
        val dayDots = remember(snapshot) {
            snapshot.groupBy {
                com.voxapps.calendar.CalendarDateUtils.millisToLocalDate(it.expense.dateTime)
            }.mapValues { (_, expenses) ->
                expenses.mapNotNull { it.category?.colorArgb }.distinct()
            }
        }
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // One line above the list, the sum of four counts: the records of that list with something
            // missing or not adding up, the captures to review, the drafted rules, and the requests to
            // Commander that still wait for an answer. Each leaves out what the person has marked as
            // seen.
            val pendingRows by stateManager.pendingCaptureList
                .collectAsStateWithLifecycle(initialValue = emptyList())
            val stagedCaptures by stateManager.pendingNotificationExpenses
                .collectAsStateWithLifecycle(initialValue = emptyList())
            val proposedRules by stateManager.proposedRuleCount.collectAsStateWithLifecycle(initialValue = 0)
            val seen by stateManager.dismissals.collectAsStateWithLifecycle(initialValue = Dismissals())
            val incomplete = remember(snapshot, state.categories, state.bankAccounts, seen) {
                ExpenseGaps.needingAttention(
                    snapshot,
                    state.categories.firstOrNull { it.isDefault }?.id,
                    accountsInUse = state.bankAccounts.isNotEmpty()
                ).count { it.expense.createdAt > seen.incompleteBefore }
            }
            // Staged captures carry the moment they were staged as their id.
            val stagedNew = remember(stagedCaptures, seen) { stagedCaptures.count { it.id > seen.stagedBefore } }
            // Still to be tried, and not already seen — a row past its budget waits for nothing.
            val pending = remember(pendingRows, seen) {
                pendingRows.count {
                    it.attemptCount < VoxLlmRequestQueue.DEFAULT_MAX_ATTEMPTS && it.createdAt > seen.queuedBefore
                }
            }
            var showAttention by rememberSaveable { mutableStateOf(false) }
            var showPending by rememberSaveable { mutableStateOf(false) }

            VoxPendingStrip(
                count = incomplete + stagedNew + proposedRules + pending,
                text = { n -> languageManager.getString("attention_strip").format(n) },
                onClick = { showAttention = true },
                onClearAll = { stateManager.dismissAllAttention() },
                clearContentDescription = languageManager.getString("attention_dismiss")
            )
            if (showAttention) {
                AttentionSheet(
                    items = listOf(
                        AttentionItem(
                            labelKey = "attention_incomplete",
                            count = incomplete,
                            onOpen = { stateManager.setNeedsAttentionFilter(true) },
                            onDismiss = { stateManager.dismissAttention(AttentionKind.INCOMPLETE) }
                        ),
                        AttentionItem(
                            labelKey = "attention_staged",
                            count = stagedNew,
                            onOpen = { onOpenSettingsAt(SettingsPage.NOTIFICATION_CAPTURE) },
                            onDismiss = { stateManager.dismissAttention(AttentionKind.STAGED) }
                        ),
                        AttentionItem(
                            labelKey = "attention_rules",
                            count = proposedRules,
                            onOpen = { onOpenSettingsAt(SettingsPage.CLEANUP_REMAP) },
                            onDismiss = { stateManager.dismissAttention(AttentionKind.RULES) }
                        ),
                        AttentionItem(
                            labelKey = "attention_queued",
                            count = pending,
                            onOpen = { showPending = true },
                            onDismiss = { stateManager.dismissAttention(AttentionKind.QUEUED) }
                        )
                    ),
                    onDismiss = { showAttention = false }
                )
            }
            if (showPending) {
                PendingCapturesSheet(
                    entries = pendingRows,
                    onRetryNow = { stateManager.retryPendingCapturesNow(context) },
                    onForgetGivenUp = { stateManager.forgetGivenUpCaptures() },
                    onForget = { requestId -> stateManager.forgetPendingCapture(requestId) },
                    onDismiss = { showPending = false }
                )
            }
            ExpenseFilterBar(state = state, stateManager = stateManager)

            // The empty words only once the first snapshot has actually arrived — a query still on
            // its way is not an empty ledger.
            if (expenses != null && snapshot.isEmpty()) {
                Column(modifier = Modifier.fillMaxSize().padding(32.dp)) {
                    Text(
                        languageManager.getString("no_expenses_yet"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (effectiveViewIsCalendar) {
                CalendarView(
                    items = snapshot.map(::ExpenseCalendarItem),
                    modifier = Modifier.fillMaxSize(),
                    locale = java.util.Locale.forLanguageTag(language),
                    todayContentDescription = languageManager.getString("today"),
                    selectedDateMillis = state.selectedDateMillis,
                    isGridView = state.isGridView,
                    onToggleGridView = { stateManager.setIsGridView(!state.isGridView) },
                    onDateSelected = { stateManager.setSelectedDate(it) },
                    dayDots = dayDots,
                    todayEffect = todayEffect,
                    todayEffectStyle = todayEffectStyle,
                    todayEffectPrimaryColor = todayEffectPrimaryColor,
                    todayEffectSecondaryColor = todayEffectSecondaryColor,
                    todayEffectSpeed = todayEffectSpeed,
                    // The multi-select grammar itself lives in CalendarView (see CalendarSelection);
                    // this app only supplies the key and draws its own card.
                    selection = com.voxapps.calendar.CalendarSelection(selection) { it.ewd.expense.id },
                    itemContent = { calItem, sel ->
                        ExpenseCard(
                            expenseWithDetails = calItem.ewd,
                            onClick = { sel?.onClick { onEditExpense(calItem.ewd) } ?: onCardClick(calItem.ewd) },
                            selected = sel?.selected == true,
                            onLongClick = sel?.let { handles -> { handles.onLongClick() } },
                            bankName = BankAccountTree.bankNameFor(
                                calItem.ewd.expense.bankAccountId, state.bankAccounts
                            ),
                            originLabel = calItem.ewd.expense.originDeviceName
                                .takeIf { state.showSyncProvenance },
                            // The day heading above these rows already said which day; the hour
                            // is what tells two of them apart.
                            showDay = false
                        )
                    }
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Ahead of the payments that happened, because that is where they are in time.
                    items(predictedPayments, key = { "predicted-${it.payment.id}" }) { predicted ->
                        PredictedPaymentCard(
                            predicted = predicted,
                            categoryColorArgb = state.categories
                                .firstOrNull { it.id == predicted.payment.categoryId }?.colorArgb
                        )
                    }
                    // The window, not the list: rows compose as the pager loads them, and the key
                    // keeps scroll position across a page refresh.
                    items(count = paged.itemCount, key = paged.itemKey { it.expense.id }) { index ->
                        val ewd = paged[index] ?: return@items
                        ExpenseCard(
                            expenseWithDetails = ewd,
                            onClick = { onCardClick(ewd) },
                            selected = ewd.expense.id in selection,
                            onLongClick = { onCardLongClick(ewd) },
                            bankName = BankAccountTree.bankNameFor(ewd.expense.bankAccountId, state.bankAccounts),
                            originLabel = ewd.expense.originDeviceName.takeIf { state.showSyncProvenance },
                            recurring = RecurringPayment.vendorKeyOf(ewd.expense.vendor) in confirmedVendorKeys,
                            // Only while the list is narrowed to them: on the ordinary list this
                            // would be a red line on half the rows, which is not information.
                            missing = if (!state.onlyNeedsAttention) null else {
                                ExpenseGaps.of(
                                    ewd,
                                    state.categories.firstOrNull { it.isDefault }?.id,
                                    accountsInUse = state.bankAccounts.isNotEmpty()
                                ).takeIf { it.isNotEmpty() }
                                    ?.joinToString(" · ") { languageManager.getString(gapLabelKey(it)) }
                            }
                        )
                    }
                }
            }
        }
    }

    if (showDevicePicker) {
        // Fetched on open, not held live: the paired devices live in Vox Hub and change rarely.
        LaunchedEffect(Unit) {
            syncDevices = VoxDataTransferClient.requestSyncPeers(context)
                ?.takeIf { it.ok }
                ?.let { com.voxapps.design.picklist.parseVoxSyncDevices(it.text) }
                ?: emptyList()
        }
        VoxDevicePickerSheet(
            title = languageManager.getString("sync_with_device_title"),
            devices = syncDevices.orEmpty(),
            emptyText = languageManager.getString(
                if (syncDevices == null) "sync_devices_loading" else "sync_no_paired_devices"
            ),
            onPick = { device ->
                val ids = selection.ids.toList()
                showDevicePicker = false
                syncDevices = null
                scanScope.launch {
                    val uids = stateManager.expenseUidsFor(ids)
                    val queued = uids.isNotEmpty() && VoxDataTransferClient.enqueueSyncPush(
                        context, device.peerId, context.packageName, uids
                    )?.ok == true
                    Toast.makeText(
                        context,
                        String.format(
                            languageManager.getString(if (queued) "sync_push_queued" else "sync_push_failed"),
                            device.label
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                    if (queued) selection.clear()
                }
            },
            onDismiss = {
                showDevicePicker = false
                syncDevices = null
            }
        )
    }

    if (confirmingArchive) {
        VoxConfirmDialog(
            title = languageManager.counted("archive_confirm_title", selection.size),
            message = languageManager.getString("archive_confirm_message"),
            confirmLabel = languageManager.getString("selection_archive"),
            cancelLabel = languageManager.getString("cancel"),
            onConfirm = {
                stateManager.archiveExpenses(selection.ids) { n ->
                    Toast.makeText(
                        context,
                        languageManager.counted("archive_done", n),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                confirmingArchive = false
                selection.clear()
            },
            onDismiss = { confirmingArchive = false }
        )
    }
    if (confirmingDelete) {
        VoxConfirmDialog(
            title = languageManager.counted("delete_forever_confirm_title", selection.size),
            message = languageManager.getString("delete_forever_confirm_message"),
            confirmLabel = languageManager.getString("selection_delete_forever"),
            cancelLabel = languageManager.getString("cancel"),
            destructive = true,
            countdownSeconds = DELETE_COUNTDOWN_SECONDS,
            onConfirm = {
                stateManager.deleteExpenses(selection.ids)
                confirmingDelete = false
                selection.clear()
            },
            onDismiss = { confirmingDelete = false }
        )
    }
    if (showBulkEdit) {
        val settings by container.settingsRepository.settingsFlow
            .collectAsStateWithLifecycle(initialValue = ExpensesSettings())
        BulkEditSheet(
            records = snapshot.filter { it.expense.id in selection },
            categories = state.categories,
            accounts = state.bankAccounts,
            locations = state.availableLocations,
            stateManager = stateManager,
            settings = settings,
            onApply = { edit ->
                stateManager.applyBulkEdit(selection.ids, edit) { changed ->
                    Toast.makeText(
                        context,
                        languageManager.counted("bulk_edit_done", changed),
                        Toast.LENGTH_SHORT
                    ).show()
                }
                showBulkEdit = false
                selection.clear()
            },
            onDismiss = { showBulkEdit = false }
        )
    }
}

/** What each missing thing is called on screen. */
private fun gapLabelKey(gap: ExpenseGap): String = when (gap) {
    ExpenseGap.UNREAD -> "gap_unread"
    ExpenseGap.TOTALS_DISAGREE -> "gap_totals"
    ExpenseGap.NO_AMOUNT -> "gap_amount"
    ExpenseGap.NO_NAME -> "gap_name"
    ExpenseGap.NO_CATEGORY -> "gap_category"
    ExpenseGap.NO_ACCOUNT -> "gap_account"
}
