package com.voxapps.ipc

import org.json.JSONObject

/**
 * The reply to a [VoxCommand] or to a capability query ([VoxIpc.ACTION_CAPABILITY_QUERY]), returned
 * as the ordered-broadcast `resultData`. VoxConnect answers the commands of its client in the same
 * shape. When [ok], [text] is what was asked for or, for a command that only does something, a
 * short report of it. When not, it is the app's locked message, which Commander can speak, or the
 * reason why the request failed.
 * [attachmentUri] optionally carries a content:// URI to a file the caller has been granted read
 * access to (see [VoxIpc.HUB_PACKAGE]'s doc comment) — used by [VoxIpc.OP_EXPORT] to hand back a
 * zip of files alongside the JSON text, without inlining binary bytes into this string-only IPC
 * channel. For Expenses it is the receipts zip, for Notes and Calendar the attachments zip.
 * [secondaryAttachmentUri] is a second, independent zip URI for the same purpose, for Expenses'
 * attachments (see :core:attachments), which bundle separately from the receipts zip in
 * [attachmentUri] rather than folding into it. Optional like [attachmentUri]; only Expenses' export
 * populates it.
 * [textUri] is the address of the file that holds the text, with [text] empty, where an export is
 * too large for the channel (see [VoxTextFile]). Only a command with [VoxCommand.acceptsTextUri] is
 * answered that way, and [VoxDataTransferClient.requestExport] reads the file.
 */
data class VoxResult(
    val ok: Boolean,
    val text: String,
    val attachmentUri: String? = null,
    val secondaryAttachmentUri: String? = null,
    val textUri: String? = null,
    /** Whether the satellite read the file at [VoxCommand.textUri]. An import that is refused
     *  without this went to a satellite that does not know the field, or could not read the file. */
    val textUriRead: Boolean = false
) {
    fun toJson(): String = JSONObject().put("ok", ok).put("text", text).apply {
        attachmentUri?.let { put("attachmentUri", it) }
        secondaryAttachmentUri?.let { put("secondaryAttachmentUri", it) }
        textUri?.let { put("textUri", it) }
        if (textUriRead) put("textUriRead", true)
    }.toString()

    companion object {
        fun fromJson(json: String?): VoxResult? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                VoxResult(
                    ok = o.optBoolean("ok", false),
                    text = o.optString("text"),
                    attachmentUri = o.optStringOrNull("attachmentUri"),
                    secondaryAttachmentUri = o.optStringOrNull("secondaryAttachmentUri"),
                    textUri = o.optStringOrNull("textUri"),
                    textUriRead = o.optBoolean("textUriRead", false)
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
