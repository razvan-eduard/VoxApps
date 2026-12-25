package com.voxapps.calendarapp

import android.app.Application
import com.voxapps.ipc.PendingLlmRequestScheduler
import com.voxapps.ipc.VoxLlmQueueHost
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.calendarapp.data.preferences.CalendarSettings
import com.voxapps.calendarapp.di.CalendarContainer
import com.voxapps.calendarapp.domain.llm.CalendarEventParsePromptBuilder
import com.voxapps.calendarapp.domain.llm.GeneratedParsedSchema
import com.voxapps.calendarapp.domain.llm.LlmTasks
import com.voxapps.calendarapp.domain.subscription.CalendarSubscriptionSyncScheduler
import com.voxapps.calendarapp.domain.widget.WidgetMidnightRefreshScheduler
import com.voxapps.ipc.VoxDataTransferClient
import com.voxapps.ipc.VoxSatelliteSchema
import com.voxapps.ipc.VoxTextFile
import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

class CalendarApplication : Application(), VoxLlmQueueHost {
    lateinit var container: CalendarContainer
        private set

    override val voxLlmRequestQueue: VoxLlmRequestQueue
        get() = container.pendingLlmRequestQueue


    override fun onCreate() {
        super.onCreate()
        container = CalendarContainer(this)
        PendingLlmRequestScheduler.ensureScheduled(this)
        WidgetMidnightRefreshScheduler.ensureScheduled(this)
        CalendarSubscriptionSyncScheduler.ensureScheduled(this)
        // What an earlier process handed over as a file and could not delete itself.
        VoxTextFile.discardLeftovers(this)

        // Apply the persisted debug-logging flags immediately (no lag waiting for the first
        // settingsFlow emission), then keep them in sync with any later Settings toggle.
        Logger.initialize(this, "VoxCalendar")
        val initialSnapshot = container.settingsRepository.getSnapshot()
        Logger.setEnabled(initialSnapshot.debugLoggingEnabled)
        Logger.setToastsEnabled(initialSnapshot.debugToastsEnabled, this)
        container.settingsRepository.settingsFlow
            .map { it.debugLoggingEnabled to it.debugToastsEnabled }
            .distinctUntilChanged()
            .onEach { (loggingEnabled, toastsEnabled) ->
                Logger.setEnabled(loggingEnabled)
                Logger.setToastsEnabled(toastsEnabled)
            }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.Default))

        // Push a corrected schema to Commander's cache the instant our own calendar list changes —
        // see vox-expenses' ExpensesApplication for the full reasoning (mirrors it exactly).
        container.calendarRepository.layers
            .drop(1)
            .map { it.map { l -> l.name } }
            .distinctUntilChanged()
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))

        // The same push when the chosen voice rung changes: asksModel and the template both follow
        // it, and Commander acts on whichever schema it last cached.
        container.settingsRepository.settingsFlow
            .map { it.voiceLlmLevel }
            .distinctUntilChanged()
            .drop(1)
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    /**
     * Composed by the flow, exactly as the on-demand fetch composes it — a pushed schema and a
     * fetched one describing different arrangements is the failure this one declaration exists to
     * prevent. The flow reads the current layer and list names itself; the rung comes from the
     * setting.
     */
    private suspend fun pushVoiceSchema() {
        val settings = container.settingsRepository.getSnapshot()
        val level = CalendarSettings.voiceLevelOf(settings.voiceLlmLevel)
        val flow = com.voxapps.calendarapp.domain.llm.CalendarVoiceFlow(this, container)
        val schema = VoxSatelliteSchema.of(
            asksModel = !level.staysOnDevice,
            promptTemplate = flow.promptTemplate(level.asks),
            taskId = flow.taskId,
            fieldSchemaVersion = GeneratedParsedSchema.VERSION
        )
        VoxDataTransferClient.pushSchemaChanged(this, schema)
    }
}
