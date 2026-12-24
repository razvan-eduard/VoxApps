package com.voxapps.backup

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The filename convention of a backup zip: `<app>-backup-yyyy-MM-dd_HH-mm-ss.zip`, in local time.
 * Zero-padded and datetime-ordered, so a plain lexicographic sort of one app's zips is a
 * chronological sort as long as the clock doesn't go back — which is exactly what retention pruning
 * leans on.
 */
object VoxBackupNames {
    private const val TIMESTAMP_PATTERN = "yyyy-MM-dd_HH-mm-ss"

    fun timestampedZip(appName: String, at: Date = Date()): String =
        "$appName-backup-${SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).format(at)}.zip"
}
