package com.voxapps.vision.ui

/** What a scan is for and how it runs: another satellite's [com.voxapps.ipc.VoxOcrRequest], read from
 *  the intent that opens [com.voxapps.vision.VisionActivity], or the request [VisionScreen] makes for a
 *  target the user picks in standalone use.
 *  [imageUri] non-null means "run OCR against this existing image, no camera UI" — see
 *  [com.voxapps.ipc.VoxOcrRequest.imageUri]. [produceOCR] false means capture/crop/stage a photo but
 *  skip the OCR engine entirely — see [com.voxapps.ipc.VoxOcrRequest.produceOCR]. [captureMode]
 *  selects which of Vision's three live-camera capture loops runs — see
 *  [com.voxapps.ipc.VoxOcrRequest.captureMode]. */
data class PendingScanRequest(
    val sourcePackage: String,
    val task: String,
    val hint: String?,
    val returnToCallerOnComplete: Boolean = false,
    val imageUri: String? = null,
    /** Multi-source headless form — see [com.voxapps.ipc.VoxOcrRequest.imageUris]. */
    val imageUris: List<String> = emptyList(),
    /** Headless-only crop skip for flat full-bleed sources — see [com.voxapps.ipc.VoxOcrRequest.skipCrop]. */
    val skipCrop: Boolean = false,
    val produceOCR: Boolean = true,
    val captureMode: String = com.voxapps.ipc.VoxOcrRequest.CAPTURE_MODE_SINGLE,
    /** The caller declared a tabular document — see [com.voxapps.ipc.VoxOcrRequest.tableMode].
     *  Advisory: the reading-order rows are the answer either way, and the table reconstruction, where
     *  one comes out, follows them. */
    val tableMode: Boolean = false
)
