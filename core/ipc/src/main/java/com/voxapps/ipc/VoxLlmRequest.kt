package com.voxapps.ipc

import org.json.JSONArray
import org.json.JSONObject

/**
 * A generic, domain-agnostic request for Commander's currently-selected LLM to process [promptText]
 * and reply asynchronously. Commander never interprets [task] or [data] — they are entirely owned by
 * the calling satellite, which is what lets new features (e.g. a future "summarize note" task) ship
 * without any change to Commander or this contract. [data] is for the sender itself: the text that
 * the prompt was built from, or the ids of a list. [VoxLlmRequestQueue] tells two requests under one
 * task apart by it, and gives the text back when the answer comes. It is not an instruction to
 * Commander, whose instructions must already be folded into [promptText] by the caller.
 * [sourcePackage] is required because a plain broadcast doesn't reliably expose the caller's identity —
 * Commander uses it as the explicit-intent target for the async [VoxLlmResult] reply.
 *
 * [attachmentUri] optionally carries a content:// URI (the caller must have granted Commander read
 * access, e.g. via [android.content.Context.grantUriPermission]) to an image to attach alongside
 * [promptText] — only meaningful when the caller already confirmed Commander's configured engine is
 * multimodal (see `VoxCapabilityClient.isMultimodal`); ignored otherwise. The scan flows of Expenses,
 * Notes and Calendar send one.
 */
data class VoxLlmRequest(
    val sourcePackage: String,
    val task: String,
    val promptText: String,
    val data: List<String> = emptyList(),
    val attachmentUri: String? = null
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("sourcePackage", sourcePackage)
        o.put("task", task)
        o.put("promptText", promptText)
        o.put("data", JSONArray(data))
        attachmentUri?.let { o.put("attachmentUri", it) }
        return o.toString()
    }

    companion object {
        /** Lenient parse; returns null if the payload is blank or missing a required field. */
        fun fromJson(json: String?): VoxLlmRequest? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                val sourcePackage = o.optStringOrNull("sourcePackage") ?: return null
                val task = o.optStringOrNull("task") ?: return null
                val promptText = o.optStringOrNull("promptText") ?: return null
                val dataArray = o.optJSONArray("data")
                val data = if (dataArray != null) {
                    (0 until dataArray.length()).map { dataArray.optString(it) }
                } else {
                    emptyList()
                }
                VoxLlmRequest(
                    sourcePackage = sourcePackage, task = task, promptText = promptText, data = data,
                    attachmentUri = o.optStringOrNull("attachmentUri")
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
