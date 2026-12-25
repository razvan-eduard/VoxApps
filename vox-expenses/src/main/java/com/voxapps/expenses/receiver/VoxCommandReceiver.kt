package com.voxapps.expenses.receiver

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.voxapps.backup.VoxBackupDispatch
import com.voxapps.backup.VoxImportMode
import com.voxapps.expenses.ExpensesApplication
import com.voxapps.expenses.domain.llm.ExpenseParsePromptBuilder
import com.voxapps.expenses.data.preferences.ExpensesSettings
import com.voxapps.expenses.domain.llm.ExpenseParseRequestSender
import com.voxapps.expenses.domain.llm.ExpenseVoiceFlow
import com.voxapps.recordflow.RecordFlow
import com.voxapps.expenses.domain.llm.GeneratedParsedSchema
import com.voxapps.expenses.domain.llm.LlmTasks
import com.voxapps.ipc.VoxCommand
import com.voxapps.ipc.VoxFormSchema
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxResult
import com.voxapps.ipc.VoxSatelliteSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The satellite's entry point for Commander's command bus — NO NLU here either, just a `when(op)`
 * (mirrors vox-notes' VoxCommandReceiver). Unlike Notes, `create` never writes a finished record
 * synchronously: a raw spoken utterance needs real structured extraction (amount/vendor/items). At
 * the full voice rung it fires the generic-LLM-hook parse request (see [ExpenseParseRequestSender])
 * and the insert happens later in [LlmResultReceiver] once the async reply arrives; at the offline
 * rung the flow files the sentence as a stub awaiting review instead.
 *
 * Guarded by the shared `com.voxapps.vox.permission.COMMAND` custom permission (declared once in
 * `:core:ipc`'s manifest).
 */
class VoxCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != VoxIpc.ACTION_COMMAND) return
        val command = VoxCommand.fromJson(intent.getStringExtra(VoxIpc.EXTRA_PAYLOAD)) ?: return

        val container = (context.applicationContext as ExpensesApplication).container

        when (command.op) {
            VoxIpc.OP_PING -> {
                // Handshake for Commander's "Vox Apps" discovery — no DB, no auth.
                setResult(Activity.RESULT_OK, VoxResult(ok = true, text = "pong").toJson(), null)
            }

            VoxIpc.OP_CREATE -> {
                val text = command.text.orEmpty()
                if (text.isBlank()) return
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // Inside the coroutine — the flow reads DataStore, which blocks until its
                        // cache warms, and a broadcast can be what cold-starts this process.
                        //
                        // Through the flow rather than composing here: this is the same entry every
                        // other capture in this app goes through, and what it decides — whether
                        // there is anything to ask at all — is the rung's business, not this
                        // receiver's. All that is left here is how the question travels.
                        val settings = container.settingsRepository.getSnapshot()
                        RecordFlow.dispatch(
                            spec = ExpenseVoiceFlow(context.applicationContext, container),
                            input = text,
                            level = ExpensesSettings.voiceLevelOf(settings.voiceModelUse),
                            send = { task, prompt ->
                                ExpenseParseRequestSender.send(
                                    context = context.applicationContext,
                                    queue = container.pendingLlmRequestQueue,
                                    task = task,
                                    promptText = prompt,
                                    rawText = text
                                )
                            }
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }

            VoxIpc.OP_GET_SCHEMA -> {
                // Commander fetches and caches this (Integrations' Refresh button and the pushed
                // updates in ExpensesApplication), not per voice command. asksModel mirrors the
                // chosen voice rung: at the full one a raw utterance needs real
                // distributive/cumulative-price reasoning that Commander's own classification call
                // isn't positioned to resolve; at the offline one Commander sends the words as they
                // are and the flow files them for review.
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val settings = container.settingsRepository.getSnapshot()
                        // Derived from the flow rather than restated: what this app tells Commander
                        // and what it does locally are then one declaration.
                        val flow = com.voxapps.expenses.domain.llm.ExpenseVoiceFlow(context, container)
                        val level = ExpensesSettings.voiceLevelOf(settings.voiceModelUse)
                        val schema = VoxSatelliteSchema.of(
                            asksModel = !level.staysOnDevice,
                            promptTemplate = flow.promptTemplate(level.asks),
                            taskId = flow.taskId,
                            fieldSchemaVersion = GeneratedParsedSchema.VERSION
                        )
                        pending.setResultData(VoxResult(ok = true, text = schema.toJson()).toJson())
                    } finally {
                        pending.finish()
                    }
                }
            }

            VoxIpc.OP_READ -> {
                // Async within the ordered-broadcast window; the lock decision (and whether the DB
                // is touched at all) lives in ExpensesReadResponder so it's unit-testable.
                val responder = ExpensesReadResponder(
                    container.settingsRepository,
                    container.sessionManager,
                    container.expensesRepository,
                    container.lockedMessage
                )
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // Must use the PendingResult's own setResultData, not the inherited
                        // BroadcastReceiver.setResult() — the latter throws "Call while result is
                        // not pending" once called from outside onReceive()'s synchronous window,
                        // which goAsync()'s whole point is to let us do.
                        pending.setResultData(responder.respond(command.dateFrom, command.dateTo).toJson())
                    } finally {
                        pending.finish()
                    }
                }
            }

            VoxIpc.OP_EXPORT -> {
                val handler = ExpensesExportImportHandler(
                    context.applicationContext,
                    container.settingsRepository,
                    container.sessionManager,
                    container.expensesRepository,
                    container.attachmentDao,
                    container.duplicateRuleDao,
                    container.recurringPaymentRepository,
                    container.lockedMessage
                )
                val scope = command.exportScope ?: VoxIpc.EXPORT_SCOPE_BOTH
                VoxBackupDispatch.dispatch(this, context.applicationContext, command) {
                    handler.export(scope, command.includeSecrets, command.includePhotos)
                }
            }

            VoxIpc.OP_IMPORT -> {
                val handler = ExpensesExportImportHandler(
                    context.applicationContext,
                    container.settingsRepository,
                    container.sessionManager,
                    container.expensesRepository,
                    container.attachmentDao,
                    container.duplicateRuleDao,
                    container.recurringPaymentRepository,
                    container.lockedMessage
                )
                VoxBackupDispatch.dispatch(this, context.applicationContext, command) { text ->
                    handler.import(text, VoxImportMode.fromWireValue(command.importMode))
                }
            }

            VoxIpc.OP_SYNC_EXPORT -> {
                val handler = ExpensesSyncHandler(
                    container.settingsRepository,
                    container.sessionManager,
                    container.expensesRepository,
                    container.lockedMessage
                )
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        pending.setResultData(handler.export(command).toJson())
                    } finally {
                        pending.finish()
                    }
                }
            }

            VoxIpc.OP_SYNC_MERGE -> {
                val handler = ExpensesSyncHandler(
                    container.settingsRepository,
                    container.sessionManager,
                    container.expensesRepository,
                    container.lockedMessage
                )
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        pending.setResultData(handler.merge(command).toJson())
                    } finally {
                        pending.finish()
                    }
                }
            }

            VoxIpc.OP_GET_FIELD_SCHEMA -> {
                // Field keys/types mirror ExpensesSyncHandler.toSyncJson() exactly — this describes
                // the same wire shape sync_export/sync_merge already use, not a new one.
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val categoryNames = container.expensesRepository.categories.first().map { it.name }
                        val schema = VoxFormSchema.domainSchema(
                            domain = "expenses",
                            titleField = "title",
                            titleFallbackField = "vendor",
                            subtitleFields = listOf("categoryName"),
                            sortField = "dateTime",
                            fields = listOf(
                                VoxFormSchema.field("title", "Title", "text"),
                                VoxFormSchema.field("totalAmount", "Total amount", "number", required = true),
                                VoxFormSchema.field("currencyCode", "Currency", "text"),
                                VoxFormSchema.field("vendor", "Vendor", "text"),
                                VoxFormSchema.field("bank", "Bank", "text"),
                                VoxFormSchema.field("location", "Location", "text"),
                                VoxFormSchema.field("comments", "Comments", "text"),
                                VoxFormSchema.field("dateTime", "Date", "datetime", required = true),
                                VoxFormSchema.field("categoryName", "Category", "category", options = categoryNames),
                                VoxFormSchema.field(
                                    "direction", "Direction", "enum",
                                    required = true, options = listOf("OUTGOING", "INCOMING")
                                ),
                                VoxFormSchema.field(
                                    "lineItems", "Line items", "list",
                                    itemFields = listOf(
                                        VoxFormSchema.field("name", "Name", "text"),
                                        VoxFormSchema.field("quantity", "Qty", "number"),
                                        VoxFormSchema.field("unitPrice", "Unit price", "number"),
                                        VoxFormSchema.field("netAmount", "Net", "number"),
                                        VoxFormSchema.field("vatAmount", "VAT", "number"),
                                        VoxFormSchema.field("grossAmount", "Gross", "number"),
                                    )
                                ),
                                VoxFormSchema.field("receiptImageName", "Receipt", "readonly"),
                            )
                        )
                        pending.setResultData(VoxResult(ok = true, text = schema.toString()).toJson())
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
