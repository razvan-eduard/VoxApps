package com.voxapps.hub.domain.backup

import android.content.Context
import com.voxapps.ipc.VoxAppInfo
import com.voxapps.ipc.VoxDataTransferClient
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxResult

/** Whether this config wants anything exported for its app at all — both Settings and Data off means
 *  "skip entirely." */
fun AppBackupConfig.wantsExport(): Boolean = includeSettings || includeData

/** Maps a domain's [VoxResult] attachment URIs to the zip-entry names [BackupZipWriter] should write
 *  — kept in one place since both the manual Export flow and [BackupWorker] build this map.
 *  Expenses' receipts zip (populated via [VoxResult.attachmentUri]) is named
 *  `"expenses-receipts.zip"`; every other zip — any domain's :core:attachments bundle, populated via
 *  [VoxResult.attachmentUri], or [VoxResult.secondaryAttachmentUri] for Expenses, which uses the
 *  primary field for receipts — is named `"$domain-attachments.zip"`. The names are part of the
 *  backup format: an import finds each zip by its name, and a backup file keeps the names it was
 *  written with, so a rename would leave its zips unread. */
fun zipEntriesFor(domain: String, result: VoxResult): Map<String, String> = buildMap {
    result.attachmentUri?.let { uri ->
        put(if (domain == "expenses") "expenses-receipts.zip" else "$domain-attachments.zip", uri)
    }
    result.secondaryAttachmentUri?.let { uri ->
        put("$domain-attachments.zip", uri)
    }
}

/** Shared by the manual Export button ([com.voxapps.hub.ui.HubScreen]) and [BackupWorker] — one
 *  request/response call for a single app given its persisted [AppBackupConfig], so both paths map
 *  the four toggles to the underlying scope/secrets/photos IPC contract identically. */
suspend fun requestExportFor(context: Context, app: VoxAppInfo, config: AppBackupConfig): VoxResult? =
    VoxDataTransferClient.requestExport(
        context, app.packageName,
        scope = when {
            config.includeSettings && config.includeData -> VoxIpc.EXPORT_SCOPE_BOTH
            config.includeSettings -> VoxIpc.EXPORT_SCOPE_SETTINGS
            else -> VoxIpc.EXPORT_SCOPE_DATA
        },
        includeSecrets = config.includeApiKeys,
        includePhotos = config.includeAttachments,
        timeoutMs = if (config.includeAttachments) 30_000L else 10_000L
    )
