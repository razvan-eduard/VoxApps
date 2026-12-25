package com.voxapps.expenses

import android.app.Application
import com.voxapps.ipc.PendingLlmRequestScheduler
import com.voxapps.ipc.VoxLlmQueueHost
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.docread.ReceiptTemplates
import com.voxapps.expenses.di.ExpensesContainer
import com.voxapps.expenses.domain.archive.ArchivePurgeScheduler
import com.voxapps.expenses.domain.limits.SpendingLimitScheduler
import com.voxapps.expenses.domain.recurring.RecurringPaymentScheduler
import com.voxapps.expenses.domain.llm.CategoryAutoMergeScheduler
import com.voxapps.expenses.domain.llm.ExpenseDeduplicationScheduler
import com.voxapps.expenses.domain.llm.ExpenseParsePromptBuilder
import com.voxapps.expenses.domain.llm.GeneratedParsedSchema
import com.voxapps.expenses.domain.llm.LlmTasks
import com.voxapps.expenses.data.preferences.ExpensesSettings
import com.voxapps.expenses.domain.widget.WidgetMidnightRefreshScheduler
import com.voxapps.ipc.VoxDataTransferClient
import com.voxapps.ipc.VoxSatelliteSchema
import com.voxapps.ipc.VoxTextFile
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import com.voxapps.services.SchemaCatalog
import com.voxapps.services.SchemaRepo
import com.voxapps.expenses.data.ExternalServiceConfig

class ExpensesApplication : Application(), VoxLlmQueueHost {
    lateinit var container: ExpensesContainer
        private set

    override val voxLlmRequestQueue: VoxLlmRequestQueue
        get() = container.pendingLlmRequestQueue


    override fun onCreate() {
        super.onCreate()
        container = ExpensesContainer(this)

        // Re-assert the WorkManager schedules on every process start. For the category merge and
        // the expense dedup, idempotent via ExistingPeriodicWorkPolicy.UPDATE, this is also what
        // makes a restored interval take effect: the restore writes it to the settings, and nothing
        // else reschedules for it.
        val settingsSnapshot = container.settingsRepository.getSnapshot()
        CategoryAutoMergeScheduler.reschedule(this, settingsSnapshot.scheduledMergeInterval)
        ExpenseDeduplicationScheduler.reschedule(this, settingsSnapshot.scheduledExpenseDedupInterval)
        SpendingLimitScheduler.ensureScheduled(this)
        ArchivePurgeScheduler.ensureScheduled(this)
        RecurringPaymentScheduler.ensureScheduled(this)
        // The presence service that keeps this app (and its notification listener) alive against OEM
        // hibernation — brought up on every process start when the person has opted in, since a
        // background capture can't reliably start a foreground service itself on Android 12+.
        com.voxapps.expenses.receiver.RescanGuard.startIfNeeded(this)
        PendingLlmRequestScheduler.ensureScheduled(this)
        WidgetMidnightRefreshScheduler.ensureScheduled(this)
        // What an earlier process handed over as a file and could not delete itself.
        VoxTextFile.discardLeftovers(this)

        // The services this app talks to but does not own — the rate provider's endpoint and the URL
        // where its key is obtained. Bundled copy first so nothing waits on the network, then the
        // repository's, which is how a moved endpoint gets corrected without an app release.
        SchemaRepo.appFolder = "expenses"
        ExternalServiceConfig.init(this)
        com.voxapps.expenses.data.FieldVocabularies.init(this)
        ReceiptTemplates.init(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // The repository this app follows, and whether it is asked at all — its own settings,
            // so an install can follow a fork here and not in Commander.
            if (settingsSnapshot.useRemoteSchemas) {
                SchemaCatalog.refreshAll(settingsSnapshot.schemaRepoBaseUrl)
            }
        }

        // Apply the persisted debug-logging flag immediately, then keep it in sync with any later
        // Settings toggle (mirrors vox-notes' NotesApplication).
        Logger.initialize(this, "VoxExpenses")
        Logger.setEnabled(settingsSnapshot.debugLoggingEnabled)
        Logger.setToastsEnabled(settingsSnapshot.debugToastsEnabled, this)
        container.settingsRepository.settingsFlow
            .map { it.debugLoggingEnabled to it.debugToastsEnabled }
            .distinctUntilChanged()
            .onEach { (logging, toasts) -> 
                Logger.setEnabled(logging)
                Logger.setToastsEnabled(toasts, this)
            }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.Default))

        // Push a corrected schema to Commander's cache the instant our own category list changes —
        // dropping the first (initial-load) emission so this only fires on real mutations, whichever
        // call site caused them (manual edit, voice auto-create, import). The voice prompt in that
        // schema names the categories, and only Expenses itself can know *for certain*, at the
        // exact moment of a write, that Commander's cache is now wrong: hence a precise,
        // verified-event push, not a poll or timer. The default currency and the language, which
        // the prompt names too, are not watched.
        container.expensesRepository.categories
            .drop(1)
            .map { it.map { c -> c.name } }
            .distinctUntilChanged()
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))

        // The same push when the chosen voice rung changes: asksModel and the template both follow
        // it, and Commander acts on whichever schema it last cached.
        container.settingsRepository.settingsFlow
            .map { it.voiceModelUse }
            .distinctUntilChanged()
            .drop(1)
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    /**
     * Composed by the flow, exactly as the on-demand fetch composes it — a pushed schema and a
     * fetched one describing different arrangements is the failure this one declaration exists to
     * prevent. The flow reads the current categories itself; the rung comes from the setting.
     */
    private suspend fun pushVoiceSchema() {
        val settings = container.settingsRepository.getSnapshot()
        val level = ExpensesSettings.voiceLevelOf(settings.voiceModelUse)
        val flow = com.voxapps.expenses.domain.llm.ExpenseVoiceFlow(this, container)
        val schema = VoxSatelliteSchema.of(
            asksModel = !level.staysOnDevice,
            promptTemplate = flow.promptTemplate(level.asks),
            taskId = flow.taskId,
            fieldSchemaVersion = GeneratedParsedSchema.VERSION
        )
        VoxDataTransferClient.pushSchemaChanged(this, schema)
    }
}
