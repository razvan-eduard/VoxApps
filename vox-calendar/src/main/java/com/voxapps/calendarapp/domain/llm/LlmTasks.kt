package com.voxapps.calendarapp.domain.llm

object LlmTasks {
    const val CALENDAR_EVENT_PARSE = "CALENDAR_EVENT_PARSE"
    const val CALENDAR_SCAN_CLEANUP = "CALENDAR_SCAN_CLEANUP"

    /** Scan-a-to-do-item flow for one specific [com.voxapps.calendarapp.data.ToDoList] — the task
     *  string names the target list, so unlike [CALENDAR_SCAN_CLEANUP] this never needs list-name
     *  fuzzy-matching. Task string shape: "$TODO_SCAN_CLEANUP:$listId" (same colon-suffixed convention
     *  [CALENDAR_ATTACHMENT_CAPTURE] uses). One to-do item per cleanup reply. Both receivers handle
     *  the task, but nothing in the app launches a scan with it. */
    const val TODO_SCAN_CLEANUP = "TODO_SCAN_CLEANUP"

    /** Live Vision capture for an "add an attachment" action, in any capture mode — see
     *  [com.voxapps.attachments.ui.rememberVisionCaptureLauncher]. Calendar always requests
     *  produceOCR=false for this (camera quality only, no OCR capability here). Vision heeds that for
     *  a single shot alone; a stitch or batch reply carries text all the same.
     *  [com.voxapps.calendarapp.receiver.OcrResultReceiver] reads none of it: it just stages the
     *  photo(s) and commits AttachmentEntity row(s). Task string shape:
     *  "$CALENDAR_ATTACHMENT_CAPTURE:$entryId". */
    const val CALENDAR_ATTACHMENT_CAPTURE = "CALENDAR_ATTACHMENT_CAPTURE"
}
