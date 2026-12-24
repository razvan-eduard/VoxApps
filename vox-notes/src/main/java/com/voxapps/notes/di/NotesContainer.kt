package com.voxapps.notes.di

import android.content.Context
import androidx.glance.appwidget.updateAll
import com.voxapps.notes.data.NotesAttachments
import com.voxapps.notes.data.NotesDatabase
import com.voxapps.notes.data.NotesRepository
import com.voxapps.notes.data.preferences.NotesSettingsRepository
import com.voxapps.notes.data.preferences.NotesSettingsRepositoryImpl
import com.voxapps.notes.domain.llm.NoteDeduplicationRepository
import com.voxapps.notes.domain.localization.LanguageManager
import com.voxapps.notes.state.NotesStateManager
import com.voxapps.notes.state.SessionManager
import com.voxapps.notes.ui.widget.NotesWidget
import com.voxapps.ipc.VoxLlmRequestQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

/**
 * Manual DI container for VoxNotes (mirrors vox-commander's AppContainer). Owns all singletons and
 * is constructed once from [com.voxapps.notes.NotesApplication.onCreate].
 */
class NotesContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsRepository: NotesSettingsRepository = NotesSettingsRepositoryImpl(appContext)

    private val database = NotesDatabase.get(appContext)
    val attachmentDao = database.attachmentDao()
    val notesRepository = NotesRepository(database.noteDao(), database.categoryDao(), attachmentDao, appContext)

    val noteDeduplicationRepository = NoteDeduplicationRepository(appContext)
    val pendingLlmRequestQueue = VoxLlmRequestQueue(database.pendingLlmRequestDao())

    val sessionManager = SessionManager()

    val notesStateManager = NotesStateManager(
        settingsRepository,
        notesRepository,
        sessionManager,
        noteDeduplicationRepository,
        pendingLlmRequestQueue,
        attachmentDao
    )

    val languageManager = LanguageManager(appContext).also {
        it.loadLanguage(settingsRepository.getSnapshot().language)
    }

    /**
     * What a caller over the IPC bus is told when this app is locked. Read through
     * [languageManager] because it is spoken and displayed by whoever asked — Commander's TTS, Hub's
     * backup screen — so it has to be in the language the user set, not the language it was written
     * in.
     */
    val lockedMessage: String get() = languageManager.getString("locked_message")

    init {
        // Keeps NotesWidget's home-screen snapshot fresh — reacts to lock-state transitions
        // (uiState), data changes (notesWithCategory, read independently of any in-app filter, see
        // NotesWidget's doc comment), AND settings (settingsFlow — the widget formats its dates in
        // the language set there, and a change of it touches neither notes nor uiState, so without
        // watching settingsFlow too, a widget with no live session would not show it until the next
        // unrelated refresh).
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            combine(
                notesStateManager.uiState,
                notesRepository.notesWithCategory,
                settingsRepository.settingsFlow,
                // Notes themselves don't change when an attachment is added/removed on one of them,
                // so the paperclip indicator of a widget with no live session would otherwise only
                // catch up on the next unrelated refresh instead of promptly.
                attachmentDao.observeRecordIdsWithAttachments(NotesAttachments.RECORD_TYPE)
            // conflate(): each emission drives a Glance updateAll() — an IPC round-trip to the
            // launcher — and a bulk import or a P2P sync merge emits once per record, so the
            // widget would be redrawn N times to show one final state. Conflating drops the
            // intermediate values while an update is still in flight, keeping the newest, so the
            // refresh rate is bounded by how fast updateAll() completes rather than by how fast
            // rows are written. No debounce: nothing here is latency-sensitive enough to justify
            // delaying the common single-change case.
            ) { _, _, _, _ -> }.conflate().collect { NotesWidget().updateAll(appContext) }
        }
    }
}
