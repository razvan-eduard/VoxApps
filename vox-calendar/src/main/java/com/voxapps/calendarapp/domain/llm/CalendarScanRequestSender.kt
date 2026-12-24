package com.voxapps.calendarapp.domain.llm

import android.content.Context
import android.content.Intent
import com.voxapps.logging.Logger
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxOcrRequest

private const val TAG = "CalendarScanRequestSender"

/**
 * Launches Vision's activity directly to fulfil a scan request (see [com.voxapps.ipc.VoxOcrRequest])
 * — the "Scan an event" entry point of the home-screen widget, whose scan icons are Glance
 * `ActionCallback`s and run with a non-Activity context — hence [Intent.FLAG_ACTIVITY_NEW_TASK]:
 * starting an Activity from such a context throws without it. Calendar's own screen launches its
 * scans through `rememberVisionCaptureLauncher`. Vision replies asynchronously via
 * [com.voxapps.calendarapp.receiver.OcrResultReceiver] with the raw recognized text (for
 * [VoxOcrRequest.CAPTURE_MODE_BATCH], one text per photo — see [com.voxapps.ipc.
 * VoxOcrResult.rawTexts]'s doc comment for why Vision does that OCR itself rather than this app
 * relaunching it headlessly per photo); Calendar takes it from there (see [CalendarScanFlow]).
 * Mirrors vox-notes' `ScanRequestSender`.
 */
object CalendarScanRequestSender {
    fun send(context: Context, captureMode: String = VoxOcrRequest.CAPTURE_MODE_SINGLE) {
        val payload = VoxOcrRequest(
            sourcePackage = context.packageName,
            task = LlmTasks.CALENDAR_SCAN_CLEANUP,
            hint = "Scanning for Calendar",
            captureMode = captureMode
        ).toJson()

        Logger.d(TAG, "Launching Vision directly for a scan (captureMode=$captureMode)")
        context.startActivity(
            Intent().apply {
                setClassName(VoxIpc.VISION_PACKAGE, VoxIpc.VISION_ACTIVITY_CLASS)
                putExtra(VoxIpc.EXTRA_OCR_PAYLOAD, payload)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }
}
