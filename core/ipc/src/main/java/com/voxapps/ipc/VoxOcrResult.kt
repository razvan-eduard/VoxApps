package com.voxapps.ipc

import org.json.JSONObject

/**
 * Vision's async reply to a [VoxOcrRequest]. [imageUris] allows passing references to the saved
 * receipt image(s) without bloating the IPC payload — a single-shot reply lists one at most.
 * For [VoxOcrRequest.CAPTURE_MODE_BATCH], [rawText] is null and the texts are in [rawTexts]. For
 * [VoxOcrRequest.CAPTURE_MODE_STITCH], Vision itself has already joined every accepted shot's OCR
 * text into one `rawText` (with the seam marker of its ContinuityMatcher between two shots) *before*
 * replying — callers never see per-shot text, only one string, and the LLM only ever produces one
 * JSON result. A stitch reply is thus "one text in, one record out", exactly like a plain
 * single-shot reply.
 *
 * [rawTexts], when non-empty, carries one already-recognized text per [imageUris] entry (same
 * index, an empty string for a photo whose OCR failed) for [VoxOcrRequest.CAPTURE_MODE_BATCH]
 * specifically — Vision runs OCR on every batch photo itself before replying, while it is still in
 * the foreground. The caller cannot relaunch Vision headlessly for each photo afterward: a caller's
 * OcrResultReceiver (a BroadcastReceiver, no visible Activity) gets silently BAL-blocked calling
 * `startActivity()`, and starting a foreground service instead hits the same wall
 * (`ForegroundServiceStartNotAllowedException`) once the caller's process has no recent foreground
 * presence. A batch reply's [rawText] itself stays null (unlike stitch, batch entries are never
 * combined into one string) — callers zip [imageUris] with [rawTexts] directly, no round trip needed.
 *
 * A headless multi-source request ([VoxOcrRequest.imageUris]) replies in that same batch shape, with
 * one difference in what aligns with what: [rawTexts] is index-aligned with the REQUEST's sources
 * (a failed source contributes an empty string), while this reply's [imageUris] carries only
 * Vision's own staged copies of the sources that survived — possibly shorter. A caller that already
 * owns the source files keys off its request order and ignores the reply copies entirely.
 *
 * [aiImageUri] is a *separate*, smaller copy Vision prepares specifically for LLM attachment
 * (downscaled to the user's configured "photo detail for AI" setting) — kept distinct from
 * [imageUris] (which stays full-resolution, for the caller's own receipt/record display) since a
 * multimodal LLM call doesn't need or want the same resolution a human viewing the record does.
 * It covers one photo at most: the shot of a single capture, or the first source of a headless
 * request that has a copy. It is null in a batch or stitch reply, when Vision's own "send photo to
 * AI" setting is off, or when downscaling failed. Callers must not fall back to an [imageUris] entry
 * for LLM attachment in that case, since that silently defeats the setting.
 */
data class VoxOcrResult(
    val task: String,
    val status: String,
    val rawText: String? = null,
    val imageUris: List<String> = emptyList(),
    val rawTexts: List<String> = emptyList(),
    val aiImageUri: String? = null,
    val error: String? = null
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("task", task)
        o.put("status", status)
        rawText?.let { o.put("rawText", it) }
        if (imageUris.isNotEmpty()) {
            val arr = org.json.JSONArray()
            imageUris.forEach { arr.put(it) }
            o.put("imageUris", arr)
        }
        if (rawTexts.isNotEmpty()) {
            val arr = org.json.JSONArray()
            rawTexts.forEach { arr.put(it) }
            o.put("rawTexts", arr)
        }
        aiImageUri?.let { o.put("aiImageUri", it) }
        error?.let { o.put("error", it) }
        return o.toString()
    }

    companion object {
        const val STATUS_SUCCESS = "SUCCESS"
        const val STATUS_ERROR = "ERROR"

        fun fromJson(json: String?): VoxOcrResult? {
            if (json.isNullOrBlank()) return null
            return try {
                val o = JSONObject(json)
                val task = o.optStringOrNull("task")?.takeIf { it.isNotBlank() } ?: return null
                val status = o.optStringOrNull("status")?.takeIf { it.isNotBlank() } ?: return null
                val arr = o.optJSONArray("imageUris")
                val imageUris = if (arr != null) (0 until arr.length()).map { arr.getString(it) } else emptyList()
                val textsArr = o.optJSONArray("rawTexts")
                val rawTexts = if (textsArr != null) (0 until textsArr.length()).map { textsArr.getString(it) } else emptyList()
                VoxOcrResult(
                    task = task,
                    status = status,
                    rawText = o.optStringOrNull("rawText"),
                    imageUris = imageUris,
                    rawTexts = rawTexts,
                    aiImageUri = o.optStringOrNull("aiImageUri"),
                    error = o.optStringOrNull("error")
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}
