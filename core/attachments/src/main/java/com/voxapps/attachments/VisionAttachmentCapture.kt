package com.voxapps.attachments

import android.content.Context
import android.content.Intent
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxOcrRequest

/**
 * Launches Vision's live camera for an "add an attachment" (or "scan to create a record") capture —
 * the entry point behind [com.voxapps.attachments.ui.rememberVisionCaptureLauncher], which the
 * screens of the apps use, and behind the scan icons of the Expenses widget. Lives here rather than
 * in `:core:ipc` since this module already owns "how an app adds a photo to a record" and is a
 * dependency of every app that does.
 *
 * Always triggered by a tap (on a screen or on the widget, never by a background worker), so
 * [VoxOcrRequest.returnToCallerOnComplete] is hardcoded true: once Vision has sent its reply, it
 * brings the calling app to the front.
 */
object VisionAttachmentCapture {
    fun launch(
        context: Context,
        task: String,
        hint: String?,
        produceOCR: Boolean,
        captureMode: String = VoxOcrRequest.CAPTURE_MODE_SINGLE,
        tableMode: Boolean = false
    ) {
        val payload = VoxOcrRequest(
            sourcePackage = context.packageName,
            task = task,
            hint = hint,
            returnToCallerOnComplete = true,
            produceOCR = produceOCR,
            captureMode = captureMode,
            tableMode = tableMode
        ).toJson()
        context.startActivity(
            Intent().apply {
                setClassName(VoxIpc.VISION_PACKAGE, VoxIpc.VISION_ACTIVITY_CLASS)
                putExtra(VoxIpc.EXTRA_OCR_PAYLOAD, payload)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}
