package com.voxapps.notes

import android.app.Application
import com.voxapps.ipc.PendingLlmRequestScheduler
import com.voxapps.ipc.VoxDataTransferClient
import com.voxapps.ipc.VoxLlmQueueHost
import com.voxapps.ipc.VoxLlmRequestQueue
import com.voxapps.ipc.VoxSatelliteSchema
import com.voxapps.ipc.VoxTextFile
import com.voxapps.logging.Logger
import com.voxapps.notes.data.preferences.NotesSettings
import com.voxapps.notes.di.NotesContainer
import com.voxapps.notes.domain.llm.CategoryAutoMergeScheduler
import com.voxapps.notes.domain.llm.NoteVoiceFlow
import com.voxapps.notes.domain.widget.WidgetMidnightRefreshScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach

class NotesApplication : Application(), VoxLlmQueueHost {
    lateinit var container: NotesContainer
        private set

    override val voxLlmRequestQueue: VoxLlmRequestQueue
        get() = container.pendingLlmRequestQueue


    override fun onCreate() {
        super.onCreate()
        container = NotesContainer(this)
        // Re-assert the WorkManager schedules on every process start. For the auto-merge, idempotent
        // via ExistingPeriodicWorkPolicy.UPDATE, this is also what makes a restored interval take
        // effect: the restore writes it to the settings, and nothing else reschedules for it.
        CategoryAutoMergeScheduler.reschedule(this, container.settingsRepository.getSnapshot().scheduledMergeInterval)
        PendingLlmRequestScheduler.ensureScheduled(this)
        WidgetMidnightRefreshScheduler.ensureScheduled(this)
        // What an earlier process handed over as a file and could not delete itself.
        VoxTextFile.discardLeftovers(this)

        // Apply the persisted debug-logging flags immediately (no lag waiting for the first
        // settingsFlow emission), then keep them in sync with any later Settings toggle.
        Logger.initialize(this, "VoxNotes")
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

        // Push a corrected schema to Commander's cache the instant one of two things stales it: the
        // chosen voice rung (asksModel and the template both follow it), or the category names that
        // the full rung's template embeds. vox-expenses pushes its own the same way. The language,
        // which that template names too, is not watched. drop(1) skips the initial-load emission on
        // both.
        container.settingsRepository.settingsFlow
            .map { it.voiceLlmLevel }
            .distinctUntilChanged()
            .drop(1)
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        container.notesRepository.categories
            .drop(1)
            .map { it.map { c -> c.name } }
            .distinctUntilChanged()
            .onEach { pushVoiceSchema() }
            .launchIn(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    }

    /**
     * Composed by the flow, exactly as the on-demand fetch in VoxCommandReceiver composes it. The
     * composition is written out in both places, so a change to one alone leaves a pushed schema and
     * a fetched one describing different arrangements. The flow reads the current categories itself;
     * the rung comes from the setting.
     */
    private suspend fun pushVoiceSchema() {
        val settings = container.settingsRepository.getSnapshot()
        val level = NotesSettings.voiceLevelOf(settings.voiceLlmLevel)
        val flow = NoteVoiceFlow(container)
        val schema = VoxSatelliteSchema.of(
            asksModel = !level.staysOnDevice,
            promptTemplate = if (level.staysOnDevice) null else flow.promptTemplate(level.asks),
            taskId = flow.taskId
        )
        VoxDataTransferClient.pushSchemaChanged(this, schema)
    }
}
