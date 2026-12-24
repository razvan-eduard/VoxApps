package com.voxapps.vision.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import com.voxapps.logging.Logger
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BurstMode
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.voxapps.design.DoubleBackToExitHandler
import com.voxapps.design.SpeedDialAction
import com.voxapps.design.SpeedDialFab
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID
import com.voxapps.ipc.VoxAppsDiscovery
import com.voxapps.ipc.VoxOcrRequest
import com.voxapps.ipc.VoxOcrResult
import com.voxapps.vision.data.preferences.VisionSettingsRepository
import com.voxapps.vision.di.VisionContainer
import com.voxapps.vision.domain.OcrResultSender
import com.voxapps.vision.domain.ScanTargetDiscovery
import com.voxapps.vision.ocr.ContinuityMatcher
import com.voxapps.vision.ocr.DocumentCropper
import com.voxapps.vision.ocr.ReadingCascade
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.util.concurrent.Executors

/** A stitch shot whose text failed the continuity check against the previous accepted shot — held
 *  here while the user decides retake vs. use-anyway (see [VisionScreen]'s `submit`). */
private data class StitchCandidate(val text: String, val imageUri: String, val aiImageUri: String?)

private const val VISION_FILE_PROVIDER_AUTHORITY = "com.voxapps.vision.fileprovider"

/** The cache dir scan images are staged in for FileProvider sharing — vision's own store, no
 *  relation to the directory of the same name in expenses' filesDir. */
private const val SHARE_CACHE_DIR = "receipts"

/** BATCH never runs OCR live (a fast tap-tap-tap capture loop — see
 *  [VoxOcrRequest.CAPTURE_MODE_BATCH]'s doc comment); STITCH always does, regardless of the request's
 *  own [VoxOcrRequest.produceOCR], since the continuity check needs text after every shot. SINGLE
 *  keeps [VoxOcrRequest.produceOCR]'s own meaning unchanged. */
private fun effectiveProduceOCR(captureMode: String, requestedProduceOCR: Boolean): Boolean = when (captureMode) {
    VoxOcrRequest.CAPTURE_MODE_BATCH -> false
    VoxOcrRequest.CAPTURE_MODE_STITCH -> true
    else -> requestedProduceOCR
}

/** Joins a stitch session's per-shot texts into the one combined string that goes out as
 *  [VoxOcrResult.rawText], with [ContinuityMatcher.STITCH_SEAM_MARKER] at every join, so the LLM on
 *  the receiving end sees one text that tells where its seams are, never per-shot fragments. */
private fun combineStitchText(texts: List<String>): String =
    texts.joinToString(ContinuityMatcher.STITCH_SEAM_MARKER)

/**
 * Camera capture -> on-device OCR (PaddleOCR via [VisionContainer.ocrEngineForZone]) -> a reply
 * through [OcrResultSender], either to whichever satellite asked Vision to scan on its behalf (when
 * [pendingRequest] is set), or — standalone use — to the installed satellite the user picks before the
 * first shot, out of those that can receive a scan (see [ScanTargetDiscovery]).
 *
 * Capture can be triggered manually (the FAB, shown once a target is chosen) or automatically: an
 * [ImageAnalysis] pass reuses [DocumentCropper.detectLiveBounds] on live preview frames, and once a
 * document is framed continuously for the user's configured
 * [VisionSettingsRepository.autoCaptureDelaySecondsFlow] (Manual disables this entirely — only the FAB
 * captures), capture fires on its own. Whichever way it was triggered, a
 * [VoxOcrRequest.CAPTURE_MODE_SINGLE] shot that yields a photo or a text goes out at once and ends the
 * session, so a document left in frame after an auto-scan can't cause a runaway loop of auto-submits.
 * [VoxOcrRequest.CAPTURE_MODE_BATCH] shows the live rectangle but leaves every shot to the FAB. Both
 * the live rectangle and auto-capture are skipped entirely for [VoxOcrRequest.CAPTURE_MODE_STITCH] —
 * each stitch shot is a deliberate close-up of one segment of a larger document, not a whole framed
 * page, so there's no full-page quad to detect; stitch is manual-FAB-only, and its shots skip
 * [DocumentCropper.crop] too (see `finishRecognition`).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun VisionScreen(
    container: VisionContainer,
    pendingRequest: PendingScanRequest?,
    hasCameraPermission: () -> Boolean,
    requestCameraPermission: ((Boolean) -> Unit) -> Unit,
    onOpenSettings: () -> Unit,
    finishActivity: () -> Unit
) {
    // A caller with already-existing image(s) (see VoxOcrRequest.imageUri/imageUris) wants OCR text
    // only, no camera UI at all — short-circuits before any of the camera/permission/preview setup
    // below, which this path never needs.
    if (pendingRequest?.imageUri != null || pendingRequest?.imageUris?.isNotEmpty() == true) {
        HeadlessOcrScreen(container = container, pendingRequest = pendingRequest, finishActivity = finishActivity)
        return
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val languageManager = LocalLanguageManager.current
    val fixedRotationDegrees = remember { backCameraSensorOrientation(context) }

    // Only the standalone case (no caller waiting) uses the double-press-to-exit pattern — when a
    // satellite launched Vision for a scan, a single back press should return control to it
    // immediately (the default Activity.finish() behavior), not require a second confirming press.
    DoubleBackToExitHandler(
        message = languageManager.getString("press_back_again_to_exit"),
        enabled = pendingRequest == null
    )

    var rawText by remember { mutableStateOf("") }
    var lastScannedUri by remember { mutableStateOf<String?>(null) }
    // BATCH: accumulates cropped photo URIs across the session — see VoxOcrRequest.CAPTURE_MODE_BATCH's
    // doc comment. OCR never runs per shot in this mode, so there's no text to track alongside these;
    // the whole list goes out in one VoxOcrResult when the user taps Done.
    var batchUris by remember { mutableStateOf<List<String>>(emptyList()) }
    // STITCH: accumulates accepted shots' URIs and their already-OCR'd text in parallel (same index
    // meaning in all three lists) — see VoxOcrRequest.CAPTURE_MODE_STITCH's doc comment. stitchTexts
    // holds each shot's FULL raw text; only the first-shot check in `submit` looks at it.
    // stitchTrimmedTexts holds what actually goes into the final combined result, and its last entry is
    // what the NEXT shot's continuity/overlap check compares against. Where that check finds the seam,
    // the new shot goes in without its physically-overlapping lead-in and the shot before it loses its
    // trailing noise (see ContinuityMatcher.alignForStitch), so the rows the user deliberately
    // re-photographed for overlap aren't duplicated in the output.
    var stitchUris by remember { mutableStateOf<List<String>>(emptyList()) }
    var stitchTexts by remember { mutableStateOf<List<String>>(emptyList()) }
    var stitchTrimmedTexts by remember { mutableStateOf<List<String>>(emptyList()) }
    // A just-captured stitch shot whose text failed the continuity check against the previous
    // accepted shot — non-null blocks further shooting until the user picks retake or use-anyway.
    var stitchRetakeCandidate by remember { mutableStateOf<StitchCandidate?>(null) }
    // Standalone mode's per-target speed dial (see the target-picker Row further down) synthesizes a
    // fake PendingScanRequest here once the user picks a target+mode, instead of duplicating the
    // whole capture/batch/stitch state machine above for the "no real caller" case — the
    // pendingRequest-driven branches below read `effectivePendingRequest` instead of the raw parameter,
    // so a standalone target selection gets the exact same single/batch/stitch behavior a real
    // satellite request would. The finish-vs-stay decisions in LaunchedEffect(showScanSuccess) and in
    // cancelMultiShot check the raw `pendingRequest` parameter — there's no real caller to hand control
    // back to for a synthesized session, so it resets back to the target picker instead of finishing the
    // Activity.
    var standaloneTarget by remember { mutableStateOf<PendingScanRequest?>(null) }
    val effectivePendingRequest = pendingRequest ?: standaloneTarget

    val flashSetting by container.settingsRepository.flashModeFlow.collectAsStateWithLifecycle(
        initialValue = VisionSettingsRepository.DEFAULT_FLASH
    )
    val flashMode = when (flashSetting) {
        "on" -> ImageCapture.FLASH_MODE_ON
        "off" -> ImageCapture.FLASH_MODE_OFF
        else -> ImageCapture.FLASH_MODE_AUTO
    }

    var cameraGranted by remember { mutableStateOf(hasCameraPermission()) }
    var isRecognizing by remember { mutableStateOf(false) }
    // The just-captured frame, shown frozen (instead of a plain gray/black overlay) behind the
    // processing spinner below — set the instant capture succeeds (see captureAndRecognize's
    // onCaptured), well before crop/OCR finish, and cleared once isRecognizing flips back off.
    var capturedFrameBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    // Each shown frame is a full decoded capture; hand the previous one back as soon as the state has
    // moved on — one frame later, so no draw that composed against it can still be in flight.
    var lastShownFrame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(capturedFrameBitmap) {
        val previous = lastShownFrame
        lastShownFrame = capturedFrameBitmap
        if (previous != null && previous !== capturedFrameBitmap) {
            withFrameNanos { }
            previous.recycle()
        }
    }
    var liveBounds by remember { mutableStateOf<DocumentCropper.LiveBounds?>(null) }
    // Pixel size of the camera preview box as actually laid out on screen — needed to correct
    // detectLiveBounds' normalized coordinates (0..1 of the *analysis* frame) for PreviewView's
    // FIT_CENTER letterboxing. The analysis frame's aspect ratio need not match this box's, and the
    // letterbox bars take up the difference, so bounds drawn as raw fractions of the box would miss the
    // document, the more so the further a detection is from center. See remapForPreviewCrop.
    var previewBoxSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    // Whole seconds remaining before auto-capture fires, or null when not counting down (Manual mode,
    // a batch or stitch session, no target picked yet, or no document currently framed) — drives the
    // small countdown label near the live rectangle overlay (see the Canvas block below) so a
    // multi-second auto-capture delay doesn't read as Vision silently doing nothing.
    var autoCaptureCountdownSeconds by remember { mutableStateOf<Int?>(null) }
    var engineReady by remember { mutableStateOf(false) }
    // Shown once the reply of a camera scan is sent, by `submit` or by a batch/stitch Done tap (see both
    // below) — without this, the app just vanishes the instant a caller's scan succeeds, with zero
    // feedback that anything happened, especially jarring when the scan was triggered from a widget or
    // another app.
    var showScanSuccess by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!cameraGranted) requestCameraPermission { cameraGranted = it }
    }

    // Clears what the previous session left (its shots, their texts, the drawn rectangle, the countdown)
    // whenever the request changes: a new one comes in via onNewIntent, or a standalone target is picked
    // or dropped. Without this, the batch or stitch shots taken for one caller would go out in the reply
    // to the next. Runs on first composition too (a no-op, all of these already start empty).
    LaunchedEffect(effectivePendingRequest) {
        rawText = ""
        lastScannedUri = null
        batchUris = emptyList()
        stitchUris = emptyList()
        stitchTexts = emptyList()
        stitchTrimmedTexts = emptyList()
        stitchRetakeCandidate = null
        liveBounds = null
        autoCaptureCountdownSeconds = null
    }

    // Pre-warms the OCR engine and the document corner detector as soon as the camera is available. The
    // auto-capture analyzer and the capture button below both wait for engineReady, so neither reaches
    // an engine that is still loading.
    LaunchedEffect(cameraGranted) {
        if (cameraGranted) {
            try {
                container.ocrEngineForZone(currentZoneOrDefault(container))
                // Best-effort: init() logs a failed load and returns, and DocumentCropper then works with
                // classical detection alone.
                withContext(Dispatchers.IO) { DocumentCropper.init(context) }
                engineReady = true
                Logger.d("VisionScreen", "Engine pre-warm succeeded")
            } catch (t: Throwable) {
                Logger.e("VisionScreen", "Engine pre-warm failed", t)
            }
        }
    }

    val cameraController = remember {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE or CameraController.IMAGE_ANALYSIS)
            imageCaptureFlashMode = flashMode
            // The default analysis resolution is too coarse for the classical detection: against a
            // cluttered background the document edges break up into contours that can each stay under
            // the detection threshold (see DocumentCropper.DetectionSensitivity).
            imageAnalysisResolutionSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                .setResolutionStrategy(
                    androidx.camera.core.resolutionselector.ResolutionStrategy(
                        ANALYSIS_RESOLUTION,
                        androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
        }
    }

    // Discovered once each time this screen opens. Without Commander installed, the OcrResultReceivers
    // of Notes, Expenses and Calendar turn away a scan sent from here, whatever the app's own scan
    // level, so there's nothing a "send to X" tap could actually accomplish — the targets themselves
    // are still discovered and shown, and picking a mode shows an explanatory toast, rather than
    // force-emptying the whole list with no explanation for why every button vanished.
    val scanTargets = remember { ScanTargetDiscovery.discover(context) }
    val commanderInstalled = remember { VoxAppsDiscovery.isCommanderInstalled(context) }

    val stitchStrictnessSetting by container.settingsRepository.stitchContinuityStrictnessFlow.collectAsStateWithLifecycle(
        initialValue = VisionSettingsRepository.DEFAULT_STITCH_STRICTNESS
    )
    // Read by the stitch check at the moment it runs: in `submit` for a fresh shot, and in the
    // use-anyway button further down.
    val stitchStrictnessState = rememberUpdatedState(ContinuityMatcher.strictnessFromSetting(stitchStrictnessSetting))

    // Takes the result of every shot, from the capture button and from auto-capture alike: batch and
    // stitch keep it for the session, a single shot goes out as the reply. Standalone shots come through
    // here too, since the user picks a target before the first one (see the target picker further down).
    val submit: (String, String?, String?) -> Unit = { text, imageUri, aiImageUri ->
        when (effectivePendingRequest?.captureMode) {
            VoxOcrRequest.CAPTURE_MODE_BATCH -> {
                // Accumulate silently and keep the camera live for the next shot — no
                // OcrResultSender.send/showScanSuccess/finish here at all. See completeMultiShot
                // below for the single reply that eventually goes out, once the user taps Done.
                if (imageUri != null) batchUris = batchUris + imageUri
            }
            VoxOcrRequest.CAPTURE_MODE_STITCH -> {
                if (imageUri != null) {
                    if (stitchTexts.isEmpty()) {
                        // First shot has nothing to compare against yet — always accepted, and nothing
                        // to trim (the second shot's overlap gets measured against it).
                        stitchUris = stitchUris + imageUri
                        stitchTexts = stitchTexts + text
                        stitchTrimmedTexts = stitchTrimmedTexts + text
                    } else {
                        // alignForStitch's non-null-ness IS the continuity decision — see
                        // ContinuityMatcher.findAlignment's doc comment. It also may retroactively
                        // shrink the previous shot's own stored trimmed text (dropping trailing OCR
                        // noise from a bisected row that only became visible once this shot's seam was
                        // found), hence replacing stitchTrimmedTexts' last entry, not just appending.
                        val alignment = ContinuityMatcher.alignForStitch(stitchTrimmedTexts.last(), text, stitchStrictnessState.value)
                        if (alignment != null) {
                            Logger.d(
                                "VisionScreen",
                                "Stitch alignment: previous(before)=\"${stitchTrimmedTexts.last().takeLast(80)}\" " +
                                    "-> previous(after)=\"${alignment.previousTrimmed.takeLast(80)}\" " +
                                    "| next(before)=\"${text.take(80)}\" -> next(after)=\"${alignment.nextTrimmed.take(80)}\""
                            )
                            stitchUris = stitchUris + imageUri
                            stitchTexts = stitchTexts + text
                            stitchTrimmedTexts = stitchTrimmedTexts.dropLast(1) +
                                alignment.previousTrimmed + alignment.nextTrimmed
                        } else {
                            // Never silently drop a shot — the heuristic is fallible, so the user gets
                            // an explicit retake-or-use-anyway choice instead (see the bar UI below).
                            stitchRetakeCandidate = StitchCandidate(text, imageUri, aiImageUri)
                        }
                    }
                }
            }
            else -> {
                val trimmed = text.trim()
                // The session ends only after the confirmation has been on screen for a moment (see
                // LaunchedEffect(showScanSuccess) below) — without this guard, another capture still
                // under way when the reply goes out would deliver its result within that window and
                // send a second reply for the same scan.
                if (!showScanSuccess && (trimmed.isNotEmpty() || imageUri != null) && effectivePendingRequest != null) {
                    OcrResultSender.send(
                        context,
                        effectivePendingRequest.sourcePackage,
                        VoxOcrResult(
                            task = effectivePendingRequest.task,
                            status = VoxOcrResult.STATUS_SUCCESS,
                            rawText = trimmed.takeIf { it.isNotEmpty() } ?: "Image scan",
                            imageUris = listOfNotNull(imageUri),
                            aiImageUri = aiImageUri
                        )
                    )
                    showScanSuccess = true
                }
            }
        }
    }
    val submitState = rememberUpdatedState(submit)

    // The batch/stitch session's single reply, fired once the user taps Done — reuses the same
    // showScanSuccess/relaunch/finish sequence below. Batch sends one text for each photo (see
    // VoxOcrResult.rawTexts); stitch joins every accepted shot's overlap-trimmed text
    // (stitchTrimmedTexts, not the raw stitchTexts — see ContinuityMatcher.alignForStitch) into one
    // combined rawText (see combineStitchText) — the caller only ever sees one string, same as a plain
    // single-shot reply, regardless of how many shots it took to build it.
    val completeMultiShot: () -> Unit = {
        if (effectivePendingRequest != null && !showScanSuccess) {
            when (effectivePendingRequest.captureMode) {
                // Batch capture itself never runs OCR live (effectiveProduceOCR forces it off, so the
                // capture loop above stays fast) — instead every accepted photo gets OCR'd right here,
                // once, the moment the user taps Done. That tap happens in Vision's own foreground
                // Activity, so the work doesn't meet the background-execution limits that a caller would
                // meet if it relaunched Vision once per photo (see VoxOcrResult.rawTexts' doc comment).
                VoxOcrRequest.CAPTURE_MODE_BATCH -> if (batchUris.isNotEmpty()) {
                    isRecognizing = true
                    scope.launch {
                        val texts = batchUris.map { uriString ->
                            try {
                                // The staged photo is what crop() made of the shot at capture. skipCrop
                                // is left at its default, false, so the text is read off a second crop()
                                // of it, while the reply carries the staged photo itself.
                                val (text, _, _) = recognizeExistingImage(context, container, android.net.Uri.parse(uriString), produceOCR = true)
                                text
                            } catch (t: Throwable) {
                                Logger.e("VisionScreen", "Batch page OCR failed for $uriString", t)
                                ""
                            }
                        }
                        isRecognizing = false
                        OcrResultSender.send(
                            context,
                            effectivePendingRequest.sourcePackage,
                            VoxOcrResult(
                                task = effectivePendingRequest.task,
                                status = VoxOcrResult.STATUS_SUCCESS,
                                imageUris = batchUris,
                                rawTexts = texts
                            )
                        )
                        showScanSuccess = true
                    }
                }
                VoxOcrRequest.CAPTURE_MODE_STITCH -> if (stitchUris.isNotEmpty()) {
                    // Stitch's text is already recognized and trimmed, shot by shot, and is only joined
                    // here, so sending the reply is near-instant — without a deliberate pause, the live
                    // camera preview would jump straight to the success overlay with no processing cue
                    // at all, unlike batch (which visibly freezes for as long as its OCR loop takes).
                    // This gives both modes the same "camera froze, something happened" moment.
                    isRecognizing = true
                    scope.launch {
                        delay(400)
                        OcrResultSender.send(
                            context,
                            effectivePendingRequest.sourcePackage,
                            VoxOcrResult(
                                task = effectivePendingRequest.task,
                                status = VoxOcrResult.STATUS_SUCCESS,
                                rawText = combineStitchText(stitchTrimmedTexts),
                                imageUris = stitchUris
                            )
                        )
                        isRecognizing = false
                        showScanSuccess = true
                    }
                }
            }
        }
    }
    // Discards the in-progress session without ever sending a reply — the photos reach the caller with
    // the reply alone, so there's nothing for the caller to clean up; the staged cache files are simply
    // left for the OS to reclaim. A real caller's session finishes the Activity; a synthesized
    // standalone target selection just returns to the target picker instead — there's no caller to
    // hand control back to, and the user likely wants to try a different target or mode.
    val cancelMultiShot: () -> Unit = {
        batchUris = emptyList()
        stitchUris = emptyList()
        stitchTexts = emptyList()
        stitchTrimmedTexts = emptyList()
        stitchRetakeCandidate = null
        if (pendingRequest != null) {
            finishActivity()
        } else {
            standaloneTarget = null
        }
    }

    // Holds the confirmation on screen briefly, then (if the caller asked for it) brings that
    // caller's own task back to the front before finishing — see VoxOcrRequest.returnToCallerOnComplete.
    // getLaunchIntentForPackage is package-agnostic on purpose: Vision never needs to know any
    // specific caller's Activity class, keeping the "any first-party satellite" contract intact.
    // Standalone (real pendingRequest == null — covers both a fully idle standalone screen and a
    // just-completed synthesized standaloneTarget session) reuses the same overlay for the same
    // visual confirmation, but never finishes the Activity — the user stays in Vision, returned to
    // the target picker, ready to scan another document to a different target/mode.
    LaunchedEffect(showScanSuccess) {
        if (!showScanSuccess) return@LaunchedEffect
        delay(1200)
        if (pendingRequest == null) {
            showScanSuccess = false
            standaloneTarget = null
            return@LaunchedEffect
        }
        if (pendingRequest.returnToCallerOnComplete) {
            context.packageManager.getLaunchIntentForPackage(pendingRequest.sourcePackage)?.let { launchIntent ->
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                context.startActivity(launchIntent)
            }
        }
        finishActivity()
    }

    val isRecognizingState = rememberUpdatedState(isRecognizing)
    val engineReadyState = rememberUpdatedState(engineReady)
    val showScanSuccessState = rememberUpdatedState(showScanSuccess)
    // Same stale-closure risk as pendingRequestState below: the auto-capture analyzer closure is set
    // up once and never rebuilt, so a bare `flashMode` reference inside it would freeze at whatever
    // the flash setting was when the screen first opened — changing it afterward (in Settings, or via
    // this screen's own flash toggle) would then never take effect for auto-capture, only for the
    // manual capture button (a plain onClick, rebuilt every recomposition, unaffected by this).
    val flashModeState = rememberUpdatedState(flashMode)
    // The analyzer callback below is registered once inside LaunchedEffect(cameraController), which
    // never re-runs (cameraController's identity never changes) — a bare `pendingRequest` reference
    // in that closure would freeze at whatever it was on the *first* composition. A satellite's request
    // that arrives later via onNewIntent would then never auto-capture after a standalone start (null),
    // or would be captured with the mode and options of the request that came before it.
    // rememberUpdatedState keeps this read live.
    val pendingRequestState = rememberUpdatedState(effectivePendingRequest)
    // Keeps the analyzer still while a stitch retake decision is pending, as showScanSuccessState above
    // does once a reply is sent.
    val stitchRetakeCandidateState = rememberUpdatedState(stitchRetakeCandidate)
    val sensitivitySetting by container.settingsRepository.autoTriggerSensitivityFlow.collectAsStateWithLifecycle(
        initialValue = VisionSettingsRepository.DEFAULT_SENSITIVITY
    )
    val sensitivityState = rememberUpdatedState(
        when (sensitivitySetting) {
            "low" -> DocumentCropper.DetectionSensitivity.LOW
            "high" -> DocumentCropper.DetectionSensitivity.HIGH
            else -> DocumentCropper.DetectionSensitivity.MEDIUM
        }
    )
    val autoCaptureDelaySetting by container.settingsRepository.autoCaptureDelaySecondsFlow.collectAsStateWithLifecycle(
        initialValue = VisionSettingsRepository.DEFAULT_AUTO_CAPTURE_DELAY
    )
    val autoCaptureDelayState = rememberUpdatedState(autoCaptureDelaySetting)

    LaunchedEffect(flashMode) {
        cameraController.imageCaptureFlashMode = flashMode
    }

    // Runs the analyzer off the main thread — Canny+findContours on an ANALYSIS_RESOLUTION frame is heavy
    // enough that on the main executor it would hitch the UI on every analysis tick. CameraX's
    // ImageAnalysis defaults to STRATEGY_KEEP_ONLY_LATEST, so a background executor naturally self-paces
    // to whatever this device can actually process — no manual throttle needed to avoid queueing up
    // stale frames.
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(analysisExecutor) {
        onDispose { analysisExecutor.shutdown() }
    }

    LaunchedEffect(cameraController) {
        // Wall-clock timestamp (millis) of the moment a document was first detected in the current
        // continuous framing — 0L means "not currently counting down" (no document framed, no request
        // to capture for yet, or auto-capture just fired). A jump of the framing to a different blob
        // starts it over at the current time. The user's delay counts from here — see
        // VisionSettingsRepository.autoCaptureDelaySecondsFlow.
        val framedSinceMs = longArrayOf(0L)
        val lastAnalysisAt = longArrayOf(0L)
        var lastBounds: DocumentCropper.LiveBounds? = null
        // Raw-detection-vs-raw-detection agreement gate for what's actually drawn — separate from
        // [lastBounds]'s auto-capture-countdown bookkeeping below. DocumentCropper's blob fallback
        // judges each frame on its own, so in a cluttered scene it can pick a *different* candidate blob
        // almost every tick (the document one frame, a bright patch of background the next), which would
        // make the displayed rectangle teleport between unrelated positions rather than track one object.
        // Only moving it once two consecutive raw detections agree filters out exactly that kind of
        // one-tick fluke without needing a better detector.
        var lastRawBounds: DocumentCropper.LiveBounds? = null
        var consecutiveMisses = 0
        val mainExecutor = ContextCompat.getMainExecutor(context)
        cameraController.setImageAnalysisAnalyzer(analysisExecutor) { image ->
            val now = System.currentTimeMillis()
            // ML inference is meaningfully heavier per-frame than the classical checks (color bitmap
            // conversion + a real forward pass through DocQuadNet-256, vs. a cheap grayscale
            // threshold+contour scan) — once it's loaded, this uses a longer floor so the live
            // rectangle stays fluid without hammering the CPU on every single analysis tick. The box
            // itself doesn't need to redraw at the full analysis rate to *look* smooth — see
            // lastRawBounds' two-consecutive-ticks-agree gate below, which already only moves it once
            // a new position is confirmed anyway.
            val effectiveIntervalMs = if (DocumentCropper.isMlDetectorLoaded()) ML_ANALYSIS_INTERVAL_MS else ANALYSIS_INTERVAL_MS
            if (!engineReadyState.value || isRecognizingState.value ||
                showScanSuccessState.value || // Already submitted — stop analyzing during the confirmation delay
                stitchRetakeCandidateState.value != null || // Awaiting a stitch retake decision
                // Stitch shots are deliberately close-up captures of one segment of a larger document,
                // not a whole framed page — there's no document-sized quad to detect, so the live
                // rectangle/auto-capture-by-framing feature is meaningless here (and running it would
                // still burn CPU + take the native lock for no benefit). Stitch is manual-FAB-only.
                pendingRequestState.value?.captureMode == VoxOcrRequest.CAPTURE_MODE_STITCH ||
                now - lastAnalysisAt[0] < effectiveIntervalMs // Floor only, not a target rate — see above
            ) {
                image.close()
                return@setImageAnalysisAnalyzer
            }
            lastAnalysisAt[0] = now

            // Rotated (upright) analysis-frame aspect ratio — needed to correct for PreviewView's
            // FIT_CENTER letterboxing before the detected box is drawn. Captured before image.close() below.
            val analysisAspect = if (fixedRotationDegrees == 90 || fixedRotationDegrees == 270) {
                image.height.toFloat() / image.width.toFloat()
            } else {
                image.width.toFloat() / image.height.toFloat()
            }
            val mlBitmap = if (DocumentCropper.isMlDetectorLoaded()) {
                try {
                    yuvImageProxyToColorBitmap(image, fixedRotationDegrees)
                } catch (t: Throwable) {
                    Logger.e("VisionScreen", "Live color-bitmap conversion for ML detection failed", t)
                    null
                }
            } else {
                null
            }
            val bounds = try {
                // See nativeCvLock's doc comment — serializes this against finishRecognition's own
                // OpenCV/OCR calls so no two threads are ever inside native OpenCV code at once. This
                // callback isn't a suspend function, hence runBlocking (safe here — see the doc comment).
                // The ML corner detector runs inside detectLiveBounds, so its ONNX inference holds this
                // lock as well.
                runBlocking {
                    nativeCvLock.withLock {
                        yPlaneToGrayMat(image, fixedRotationDegrees).let { mat ->
                            try {
                                DocumentCropper.detectLiveBounds(mat, sensitivityState.value, mlBitmap)
                            } finally {
                                mat.release()
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Logger.e("VisionScreen", "Framing analysis failed", t)
                null
            } finally {
                image.close()
                mlBitmap?.recycle()
            }

            // Compose state writes and captureAndRecognize (which drives the camera + calls back into
            // Compose state) hop back to main — only the frame analysis above runs off-thread.
            mainExecutor.execute {
                // The live rectangle itself is shown regardless of pendingRequest — standalone users
                // get the same framing feedback before they pick a target — but auto-capture needs a
                // request, a satellite's or the one a picked target makes: without one there's no
                // destination to send the photo to.
                // Corrected for PreviewView's letterboxing before anything downstream (stability tracking,
                // auto-capture countdown, drawing) touches it — see previewBoxSize's doc comment and
                // remapForPreviewCrop. null here means this frame gave no detection.
                val correctedBounds = bounds?.let { remapForPreviewCrop(it, analysisAspect, previewBoxSize) }
                if (correctedBounds == null) {
                    // A few consecutive misses (not just one) before clearing the drawn box — a
                    // single dropped frame shouldn't blank out an otherwise-good, held-steady framing.
                    consecutiveMisses++
                    lastRawBounds = null
                    if (consecutiveMisses >= LIVE_BOUNDS_MISS_GRACE) {
                        liveBounds = null
                    }
                    framedSinceMs[0] = 0L
                    lastBounds = null
                    autoCaptureCountdownSeconds = null
                    return@execute
                }
                consecutiveMisses = 0
                val rawAgrees = lastRawBounds?.let { boundsClose(correctedBounds, it) } ?: false
                lastRawBounds = correctedBounds
                // Only move the drawn box once two consecutive raw ticks agree — see lastRawBounds'
                // doc comment. First-ever detection (liveBounds still null) is shown immediately
                // rather than waiting a tick, so framing feedback doesn't feel laggy on first framing.
                if (rawAgrees || liveBounds == null) {
                    liveBounds = correctedBounds
                }

                if (pendingRequestState.value == null) return@execute

                // "Stable" means the same document held roughly in place across consecutive frames,
                // not just "something was found again" — panning across a cluttered scene can keep
                // satisfying the area threshold with a *different* blob each tick, so a fresh framing
                // start (not a cancel — bounds is still non-null) resets the countdown rather than
                // letting an unrelated blob's earlier start time count toward this one.
                val previous = lastBounds
                val heldSteady = previous != null && boundsClose(correctedBounds, previous)
                lastBounds = correctedBounds
                if (framedSinceMs[0] == 0L || !heldSteady) {
                    framedSinceMs[0] = now
                }

                val delaySeconds = autoCaptureDelayState.value
                if (delaySeconds == VisionSettingsRepository.AUTO_CAPTURE_MANUAL ||
                    pendingRequestState.value?.captureMode == VoxOcrRequest.CAPTURE_MODE_BATCH
                ) {
                    // Manual or BATCH: never auto-fires, only the FAB captures — no countdown to show either.
                    autoCaptureCountdownSeconds = null
                    return@execute
                }

                val elapsedMs = now - framedSinceMs[0]
                val delayMs = delaySeconds * 1000L
                if (elapsedMs >= delayMs) {
                    framedSinceMs[0] = 0L
                    lastBounds = null
                    liveBounds = null
                    autoCaptureCountdownSeconds = null
                    Logger.d("VisionScreen", "Auto-capture triggered (${delaySeconds}s delay elapsed)")
                    captureAndRecognize(
                        context, scope, cameraController, container, flashModeState.value, fixedRotationDegrees,
                        produceOCR = pendingRequestState.value?.let {
                            effectiveProduceOCR(it.captureMode, it.produceOCR)
                        } ?: true,
                        tableMode = pendingRequestState.value?.tableMode == true,
                        onRecognizing = { recognizing ->
                            if (recognizing) {
                                isRecognizing = true
                            } else {
                                // Not cleared immediately — CameraX's Preview can briefly render an unrotated
                                // (raw sensor orientation) frame right as it resumes after a capture,
                                // regardless of PreviewView's implementation mode. Keeping the opaque freeze
                                // overlay up a little longer than strictly needed hides that resume glitch
                                // instead of exposing it the instant recognition finishes.
                                scope.launch {
                                    delay(350)
                                    capturedFrameBitmap = null
                                    isRecognizing = false
                                }
                            }
                        },
                        onCaptured = { capturedFrameBitmap = it },
                        onResult = { text, imageUri, aiImageUri ->
                            rawText = text
                            lastScannedUri = imageUri
                            submitState.value(text, imageUri, aiImageUri)
                        }
                    )
                } else {
                    autoCaptureCountdownSeconds = ((delayMs - elapsedMs) / 1000L).toInt() + 1
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(languageManager.getString("app_name")) },
                actions = {
                    IconButton(onClick = {
                        val next = when (flashSetting) {
                            "auto" -> "on"
                            "on" -> "off"
                            else -> "auto"
                        }
                        scope.launch { container.settingsRepository.setFlashMode(next) }
                    }) {
                        val icon = when (flashSetting) {
                            "on" -> Icons.Filled.FlashOn
                            "off" -> Icons.Filled.FlashOff
                            else -> Icons.Filled.FlashAuto
                        }
                        Icon(icon, contentDescription = "Flash mode")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = languageManager.getString("settings"))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (effectivePendingRequest != null) {
                Text(
                    effectivePendingRequest.hint
                        ?: String.format(languageManager.getString("scanning_for_caller"), effectivePendingRequest.sourcePackage),
                    style = MaterialTheme.typography.labelLarge
                )
            }

            // Batch/stitch's whole "keep shooting" loop lives entirely inside this screen — the
            // shutter FAB below doubles as "add another", and this bar is how the session actually
            // ends: Done sends the one accumulated VoxOcrResult and Cancel discards everything with
            // no reply sent. Stitch additionally shows a retake-or-use-anyway prompt in place of this
            // bar whenever a shot just failed the continuity check.
            val retakeCandidate = stitchRetakeCandidate
            if (effectivePendingRequest?.captureMode == VoxOcrRequest.CAPTURE_MODE_STITCH && retakeCandidate != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        languageManager.getString("stitch_discontinuity_warning"),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { stitchRetakeCandidate = null },
                            modifier = Modifier.weight(1f)
                        ) { Text(languageManager.getString("stitch_retake")) }
                        Button(
                            onClick = {
                                // The continuity check already failed for this shot, so alignForStitch's
                                // own (identical) search will very likely also find nothing — that's the
                                // correct, safe outcome here: we have no confident overlap boundary, so
                                // keep both texts whole rather than risk cutting off content the check
                                // couldn't actually confirm.
                                val alignment = ContinuityMatcher.alignForStitch(stitchTrimmedTexts.last(), retakeCandidate.text, stitchStrictnessState.value)
                                stitchUris = stitchUris + retakeCandidate.imageUri
                                stitchTexts = stitchTexts + retakeCandidate.text
                                stitchTrimmedTexts = if (alignment != null) {
                                    stitchTrimmedTexts.dropLast(1) + alignment.previousTrimmed + alignment.nextTrimmed
                                } else {
                                    stitchTrimmedTexts + retakeCandidate.text
                                }
                                stitchRetakeCandidate = null
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(languageManager.getString("stitch_use_anyway")) }
                    }
                }
            } else if (effectivePendingRequest?.captureMode == VoxOcrRequest.CAPTURE_MODE_BATCH ||
                effectivePendingRequest?.captureMode == VoxOcrRequest.CAPTURE_MODE_STITCH
            ) {
                val capturedCount = if (effectivePendingRequest.captureMode == VoxOcrRequest.CAPTURE_MODE_BATCH) batchUris.size else stitchUris.size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        String.format(languageManager.getString("multi_shot_captured_count"), capturedCount),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = cancelMultiShot) {
                            Text(languageManager.getString("multi_shot_cancel"))
                        }
                        Button(onClick = completeMultiShot, enabled = capturedCount > 0 && !isRecognizing) {
                            Text(languageManager.getString("multi_shot_done"))
                        }
                    }
                }
            }

            if (cameraGranted) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f) // Fills available vertical space
                        .clip(RoundedCornerShape(16.dp))
                        .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
                        .onSizeChanged { previewBoxSize = it }
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PreviewView(ctx).apply {
                                // With PERFORMANCE (the default, SurfaceView where the device supports it)
                                // some devices briefly show a single unrotated (raw sensor orientation)
                                // frame while the Preview use case rebinds after a capture — visible as the
                                // live feed flashing sideways for an instant. COMPATIBLE always renders via
                                // TextureView; auto-capture also holds its freeze overlay over the resume
                                // (see its onRecognizing above).
                                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                // Default (FILL_CENTER) crops the preview to fill this box, cropping
                                // off whatever doesn't fit its aspect ratio. The box's aspect need not match
                                // the analysis stream's own, and the live detection box (computed against
                                // the *full* analysis frame) wouldn't line up with what FILL_CENTER chose
                                // to show. FIT_CENTER shows the whole frame letterboxed instead of
                                // cropping it, which remapForPreviewCrop's math assumes.
                                scaleType = PreviewView.ScaleType.FIT_CENTER
                                controller = cameraController
                                cameraController.bindToLifecycle(lifecycleOwner)
                            }
                        }
                    )
                    val bounds = liveBounds
                    if (bounds != null) {
                        // The box moves in steps, at most one per analysis tick (see
                        // LaunchedEffect(cameraController) above) — animating each edge smooths those updates
                        // into continuous motion instead of the rectangle visibly snapping each tick.
                        val animSpec = tween<Float>(ANALYSIS_INTERVAL_MS.toInt())
                        val animatedLeft by animateFloatAsState(bounds.left, animSpec, label = "boundsLeft")
                        val animatedTop by animateFloatAsState(bounds.top, animSpec, label = "boundsTop")
                        val animatedRight by animateFloatAsState(bounds.right, animSpec, label = "boundsRight")
                        val animatedBottom by animateFloatAsState(bounds.bottom, animSpec, label = "boundsBottom")
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRect(
                                color = Color(0xFF00E676),
                                topLeft = Offset(animatedLeft * size.width, animatedTop * size.height),
                                size = Size(
                                    (animatedRight - animatedLeft) * size.width,
                                    (animatedBottom - animatedTop) * size.height
                                ),
                                style = Stroke(width = 4.dp.toPx())
                            )
                        }
                    }
                    // See VisionSettingsRepository.autoCaptureDelaySecondsFlow — with no cue at all, a
                    // multi-second auto-capture delay would read as Vision silently doing nothing.
                    val countdown = autoCaptureCountdownSeconds
                    if (countdown != null) {
                        Text(
                            String.format(languageManager.getString("auto_capture_countdown"), countdown),
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 24.dp)
                                .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    // Manual bypass for the hands-free auto-capture flow (effectivePendingRequest !=
                    // null only — standalone mode's target picker is shown below instead when there's
                    // no target+mode chosen yet). Hidden once showScanSuccess is up so it can't queue
                    // a second capture underneath the confirmation overlay (a plain Box there doesn't
                    // consume touches on its own), and hidden while a stitch retake decision is
                    // pending — same reasoning.
                    if (effectivePendingRequest != null && !showScanSuccess && stitchRetakeCandidate == null) {
                        FloatingActionButton(
                            onClick = {
                                // engineReady mirrors the analyzer's own engineReadyState gate (see
                                // LaunchedEffect(cameraController)) — without it, a fast manual tap
                                // right after this screen opens could invoke the OCR engine before
                                // container.ocrEngineForZone(...) has finished its cold-start init.
                                if (!isRecognizing && engineReady) {
                                    captureAndRecognize(
                                        context, scope, cameraController, container, flashMode, fixedRotationDegrees,
                                        produceOCR = effectiveProduceOCR(effectivePendingRequest.captureMode, effectivePendingRequest.produceOCR),
                                        skipCrop = effectivePendingRequest.captureMode == VoxOcrRequest.CAPTURE_MODE_STITCH,
                                        tableMode = effectivePendingRequest.tableMode,
                                        onRecognizing = { recognizing ->
                                            isRecognizing = recognizing
                                            if (!recognizing) capturedFrameBitmap = null
                                        },
                                        onCaptured = { capturedFrameBitmap = it },
                                        onResult = { text, imageUri, aiImageUri ->
                                            rawText = text
                                            lastScannedUri = imageUri
                                            submitState.value(text, imageUri, aiImageUri)
                                        }
                                    )
                                }
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 20.dp)
                        ) {
                            if (isRecognizing) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(
                                    Icons.Filled.PhotoCamera,
                                    contentDescription = languageManager.getString("manual_capture_now")
                                )
                            }
                        }
                    }
                    // isRecognizing flips true synchronously the instant a capture is triggered (see
                    // captureAndRecognize) — well before OCR itself finishes — so this appears
                    // immediately after the live rectangle vanishes on trigger, instead of leaving a
                    // gap where the preview just looks like it's doing nothing. Drawn last so it also
                    // covers the FAB above. A batch/stitch Done tap shows it too — completeMultiShot sets
                    // isRecognizing itself.
                    if (isRecognizing) {
                        val frozenFrame = capturedFrameBitmap
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            if (frozenFrame != null) {
                                Image(
                                    bitmap = frozenFrame.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    // When frozenFrame is non-null, the opaque Image above it already
                                    // fully hides the live camera feed, so this scrim is purely a dark
                                    // tint under the spinner. When it's null (always true for a
                                    // batch/stitch Done tap — capturedFrameBitmap gets cleared back to
                                    // null right after each shot's own OCR finishes, long before Done is
                                    // ever tapped), this scrim is the ONLY thing standing between the
                                    // viewer and the live preview — a translucent alpha here would let the
                                    // still-moving camera feed show right through it, undermining the whole
                                    // point of freezing on Done. Fully opaque in that case instead.
                                    .background(Color.Black.copy(alpha = if (frozenFrame != null) 0.35f else 1f)),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(color = Color.White)
                            }
                        }
                    }
                }
            } else {
                Text(languageManager.getString("camera_permission_required"))
            }

            // [Target picker — no target+mode chosen yet] One speed dial per installed satellite,
            // offering single/stitch/batch (see VoxOcrRequest.captureMode) — picking any action
            // synthesizes `standaloneTarget`, which everything above (camera UI, capture bar, FAB)
            // then drives exactly like a real caller's pendingRequest.
            if (effectivePendingRequest == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    scanTargets.forEach { target ->
                        fun pickMode(mode: String) {
                            if (commanderInstalled) {
                                standaloneTarget = PendingScanRequest(
                                    sourcePackage = target.packageName,
                                    task = target.task,
                                    hint = target.label,
                                    returnToCallerOnComplete = false,
                                    imageUri = null,
                                    produceOCR = true,
                                    captureMode = mode
                                )
                            } else {
                                Toast.makeText(context, languageManager.getString("commander_required_message"), Toast.LENGTH_SHORT).show()
                            }
                        }
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(target.label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            Spacer(modifier = Modifier.height(4.dp))
                            SpeedDialFab(
                                actions = listOf(
                                    SpeedDialAction(Icons.Filled.PhotoCamera, languageManager.getString("capture_mode_single")) {
                                        pickMode(VoxOcrRequest.CAPTURE_MODE_SINGLE)
                                    },
                                    SpeedDialAction(Icons.Filled.Layers, languageManager.getString("capture_mode_stitch")) {
                                        pickMode(VoxOcrRequest.CAPTURE_MODE_STITCH)
                                    },
                                    SpeedDialAction(Icons.Filled.BurstMode, languageManager.getString("capture_mode_batch")) {
                                        pickMode(VoxOcrRequest.CAPTURE_MODE_BATCH)
                                    }
                                ),
                                mainIcon = Icons.Filled.PhotoCamera,
                                mainContentDescription = target.label
                            )
                        }
                    }
                }
            }
        }
    }
    if (showScanSuccess) {
        ScanSuccessOverlay(text = languageManager.getString("scan_successful"))
    }
    }
}

/** The [PendingScanRequest.imageUri]/[PendingScanRequest.imageUris] branch of [VisionScreen] — no
 *  camera, no permission prompt, just decode the given image(s), run each through the same OCR
 *  pipeline a live capture would, and reply. Runs once per distinct [pendingRequest] (keyed on the
 *  whole object, so a second request while this one's still in flight — e.g. a fast onNewIntent —
 *  starts its own fresh run rather than being ignored). The multi-source form loops INSIDE this one
 *  effect and replies once, batch-shaped — N separate requests would cancel each other here (see
 *  [com.voxapps.ipc.VoxOcrRequest.imageUris]), so the loop is the only shape that keeps every page. */
@Composable
private fun HeadlessOcrScreen(
    container: VisionContainer,
    pendingRequest: PendingScanRequest,
    finishActivity: () -> Unit
) {
    val context = LocalContext.current
    val languageManager = LocalLanguageManager.current

    LaunchedEffect(pendingRequest) {
        // One retry per source, because the very first detection inference after a cold engine start
        // can fail where the identical input then succeeds, and with no camera on this path the user
        // can't take the shot again. A cancellation is not a failure and must propagate, or a superseding
        // request's cancel would trigger a ghost retry.
        suspend fun recognizeOnceRetried(source: String): Triple<String, String?, String?> = try {
            recognizeExistingImage(
                context, container, android.net.Uri.parse(source),
                pendingRequest.produceOCR, skipCrop = pendingRequest.skipCrop, tableMode = pendingRequest.tableMode
            )
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Logger.w("VisionScreen", "Headless OCR failed once for $source, retrying", t)
            recognizeExistingImage(
                context, container, android.net.Uri.parse(source),
                pendingRequest.produceOCR, skipCrop = pendingRequest.skipCrop, tableMode = pendingRequest.tableMode
            )
        }

        val reply = if (pendingRequest.imageUris.isNotEmpty()) {
            val texts = mutableListOf<String>()
            val copies = mutableListOf<String>()
            var firstAiImageUri: String? = null
            pendingRequest.imageUris.forEach { source ->
                val (text, imageUri, aiImageUri) = try {
                    recognizeOnceRetried(source)
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Logger.e("VisionScreen", "Headless OCR failed for one source", t)
                    Triple("", null, null)
                }
                // A failed source still contributes an entry — rawTexts stays index-aligned with the
                // request, which is the whole contract of the multi-source reply.
                texts.add(text.trim())
                imageUri?.let { copies.add(it) }
                if (firstAiImageUri == null) firstAiImageUri = aiImageUri
            }
            val anyText = texts.any { it.isNotEmpty() }
            VoxOcrResult(
                task = pendingRequest.task,
                status = if (anyText) VoxOcrResult.STATUS_SUCCESS else VoxOcrResult.STATUS_ERROR,
                rawText = null,
                imageUris = copies,
                rawTexts = texts,
                aiImageUri = firstAiImageUri,
                error = if (anyText) null else "OCR failed"
            )
        } else {
            val (text, imageUri, aiImageUri) = try {
                recognizeOnceRetried(pendingRequest.imageUri!!)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Logger.e("VisionScreen", "Headless OCR failed", t)
                Triple("", null, null)
            }
            val trimmed = text.trim()
            VoxOcrResult(
                task = pendingRequest.task,
                status = if (trimmed.isNotEmpty() || imageUri != null) VoxOcrResult.STATUS_SUCCESS else VoxOcrResult.STATUS_ERROR,
                rawText = trimmed.takeIf { it.isNotEmpty() },
                imageUris = listOfNotNull(imageUri),
                aiImageUri = aiImageUri,
                error = if (trimmed.isEmpty() && imageUri == null) "OCR failed" else null
            )
        }
        OcrResultSender.send(context, pendingRequest.sourcePackage, reply)
        if (pendingRequest.returnToCallerOnComplete) {
            context.packageManager.getLaunchIntentForPackage(pendingRequest.sourcePackage)?.let { launchIntent ->
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                context.startActivity(launchIntent)
            }
        }
        finishActivity()
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(
                text = languageManager.getString("reading_photo"),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(top = 16.dp)
            )
        }
    }
}

/** "It worked" confirmation for every camera scan, shown for a beat after its reply goes out and before
 *  [VisionScreen] finishes the activity or returns to the target picker, since the user would otherwise
 *  get zero feedback before the app disappears (especially jarring when triggered from a widget). */
@Composable
private fun ScanSuccessOverlay(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.PhotoCamera,
                contentDescription = null,
                tint = Color(0xFF00E676),
                modifier = Modifier.size(64.dp)
            )
            Text(text, style = MaterialTheme.typography.titleLarge)
        }
    }
}

internal suspend fun currentZoneOrDefault(container: VisionContainer): String =
    container.settingsRepository.ocrZoneFlow.first()

/** Crop, stage, and recognize text on [bitmap] — shared by the live camera-capture path
 *  ([captureAndRecognize]) and the headless existing-file path ([recognizeExistingImage]), so both
 *  produce the exact same (text, imageUri, aiImageUri) shape regardless of where the bitmap came
 *  from. Throws on failure — callers already wrap this in their own try/catch.
 *
 *  [skipCrop] bypasses [DocumentCropper.crop] entirely, using [bitmap] as-is. A
 *  [VoxOcrRequest.CAPTURE_MODE_STITCH] shot sets it: stitch never needs document-boundary detection
 *  (each shot is a deliberate close-up of a segment, not a whole page), and [crop]'s fallback, a cut to
 *  the bounding box of one blob in the frame, could trim text off the segment. For a headless request
 *  the caller decides, through [VoxOcrRequest.skipCrop]. Single/batch shots go through [crop]. */
private suspend fun finishRecognition(
    context: Context,
    container: VisionContainer,
    bitmap: android.graphics.Bitmap,
    produceOCR: Boolean = true,
    skipCrop: Boolean = false,
    tableMode: Boolean = false
): Triple<String, String?, String?> {
    val zone = currentZoneOrDefault(container)
    val engine = container.ocrEngineForZone(zone)
    // See nativeCvLock's doc comment — serializes this against the live-preview analyzer's own
    // OpenCV calls so no two threads are ever inside native OpenCV code at once.
    val cropped = if (skipCrop) {
        bitmap
    } else {
        withContext(Dispatchers.IO) { nativeCvLock.withLock { DocumentCropper.crop(bitmap) } }
    }

    // Save image synchronously to internal cache for sharing via FileProvider
    val imageUri = withContext(Dispatchers.IO) {
        try {
            val cacheDir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
            val file = File(cacheDir, "rec_${java.util.UUID.randomUUID()}.jpg")
            java.io.FileOutputStream(file).use { out ->
                cropped.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
            }
            FileProvider.getUriForFile(context, VISION_FILE_PROVIDER_AUTHORITY, file).toString()
        } catch (e: Exception) {
            Logger.e("VisionScreen", "Failed to save image", e)
            null
        }
    }

    // Separate, deliberately smaller copy for LLM attachment — off by default
    // (see VisionSettingsRepository.sendPhotoToAiFlow's doc comment) since it
    // costs real tokens on top of the free text above. Downscaled to the user's
    // configured "photo detail" resolution — that's the only thing that actually
    // reduces LLM image-token cost (JPEG quality/color depth don't factor into
    // OpenAI/Gemini's tile-based image tokenization, only pixel dimensions do).
    val aiImageUri = withContext(Dispatchers.IO) {
        if (!container.settingsRepository.sendPhotoToAiFlow.first()) return@withContext null
        try {
            val detail = container.settingsRepository.photoDetailForAiFlow.first()
            val targetLongEdge = VisionSettingsRepository.targetLongEdgePx(detail)
            val scaled = downscaleToLongEdge(cropped, targetLongEdge)
            val cacheDir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
            val file = File(cacheDir, "ai_${java.util.UUID.randomUUID()}.jpg")
            java.io.FileOutputStream(file).use { out ->
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
            }
            if (scaled !== cropped) scaled.recycle()
            FileProvider.getUriForFile(context, VISION_FILE_PROVIDER_AUTHORITY, file).toString()
        } catch (e: Exception) {
            Logger.e("VisionScreen", "Failed to prepare AI-attachment image", e)
            null
        }
    }

    Logger.d("VisionScreen", "Recognizing with zone=$zone")
    // Same lock as the crop step above — the OCR engine's own native OpenCV/inference work must not
    // overlap the live-preview analyzer either. Wrapped in our own withContext(Dispatchers.IO) (rather
    // than relying on whatever dispatcher finishRecognition happens to be called from) so the
    // bitmap and row work around the PaddleOCR run stays off the caller's thread too:
    // engine.recognize() switches to Dispatchers.IO for that run alone.
    val text = if (produceOCR) {
        withContext(Dispatchers.IO) {
            nativeCvLock.withLock {
                // The lock covers the whole cascade rather than each pass: the renderings are
                // native CV work too, and a retry holds up no moving preview: it is frozen on the
                // captured frame, and a headless request has none.
                if (tableMode) {
                    ReadingCascade.read(cropped) { engine.recognize(it, tableMode = true) }
                } else {
                    // No totals to close against, so a second pass could only prove nothing.
                    engine.recognize(cropped, tableMode)
                }
            }
        }
    } else {
        ""
    }
    Logger.d("VisionScreen", "Recognized text: $text")
    // The caller still owns (and may still be displaying) its own bitmap; only the crop copy
    // this function made is done working.
    if (cropped !== bitmap) cropped.recycle()
    return Triple(text, imageUri, aiImageUri)
}

/** Headless counterpart to [captureAndRecognize] — decodes an already-existing image (no camera
 *  frame) and runs it through the same [finishRecognition] pipeline. */
private suspend fun recognizeExistingImage(
    context: Context,
    container: VisionContainer,
    sourceUri: android.net.Uri,
    produceOCR: Boolean = true,
    skipCrop: Boolean = false,
    tableMode: Boolean = false
): Triple<String, String?, String?> {
    val bitmap = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(sourceUri)?.use { BitmapFactory.decodeStream(it) }
    } ?: throw IllegalStateException("Could not decode image at $sourceUri")
    try {
        return finishRecognition(context, container, bitmap, produceOCR, skipCrop, tableMode)
    } finally {
        // Unlike captureAndRecognize's bitmap (which stays alive on screen as the frozen-frame
        // overlay), nothing outside this function ever holds a reference to this one — safe to
        // recycle immediately rather than waiting on GC. Matters specifically for a batch Done tap and a
        // multi-source headless request, which call this several times in a row: each full-resolution
        // bitmap left for the GC to eventually reclaim accumulates real native-heap pressure across
        // iterations, and enough of them end the process.
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

/** Shared by the manual "Scan" button and the auto-capture analyzer so both go through one path.
 *  See [finishRecognition]'s [skipCrop] doc comment. */
private fun captureAndRecognize(
    context: Context,
    scope: CoroutineScope,
    cameraController: LifecycleCameraController,
    container: VisionContainer,
    flashMode: Int,
    fixedRotationDegrees: Int,
    produceOCR: Boolean = true,
    skipCrop: Boolean = false,
    tableMode: Boolean = false,
    onRecognizing: (Boolean) -> Unit,
    onCaptured: (android.graphics.Bitmap) -> Unit = {},
    onResult: (String, String?, String?) -> Unit
) {
    // Reapplied here, not just left to LaunchedEffect(flashMode) — CameraX's LifecycleCameraController
    // can silently reset imageCaptureFlashMode internally when it rebinds use cases (e.g. after a
    // lifecycle/permission change), and that rebind isn't something our flashMode-keyed effect would
    // ever notice, since the VALUE it's keyed on hasn't changed even though the controller's own
    // property has been reset underneath it. Setting it fresh immediately before every capture closes
    // that gap regardless of whether the mismatch already happened.
    cameraController.imageCaptureFlashMode = flashMode
    Logger.d("VisionScreen", "Scan tapped, flashMode=$flashMode (controller now reports ${cameraController.imageCaptureFlashMode})")
    onRecognizing(true)
    cameraController.takePicture(
        ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                // fixedRotationDegrees (not image.imageInfo.rotationDegrees) drives the actual
                // correction — logging CameraX's own live value alongside it purely to keep a mismatch between
                // the two visible. See backCameraSensorOrientation's doc comment.
                Logger.d("VisionScreen", "Capture succeeded, size=${image.width}x${image.height} format=${image.format} cameraXRotation=${image.imageInfo.rotationDegrees} fixedRotation=$fixedRotationDegrees")
                val bitmap = imageProxyToBitmap(image, fixedRotationDegrees)
                image.close()
                onCaptured(bitmap)
                scope.launch {
                    try {
                        val (text, imageUri, aiImageUri) = finishRecognition(context, container, bitmap, produceOCR, skipCrop, tableMode)
                        onResult(text, imageUri, aiImageUri)
                    } catch (t: Throwable) {
                        Logger.e("VisionScreen", "Recognition failed", t)
                        onResult("", null, null)
                    } finally {
                        onRecognizing(false)
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                Logger.e("VisionScreen", "Capture failed", exception)
                onRecognizing(false)
                onResult("", null, null)
            }
        }
    )
}

/** Scales [bitmap] down so its longer edge is [targetLongEdge]px, preserving aspect ratio. A no-op
 *  (returns [bitmap] unchanged) if it's already at or below that size — never upscales. */
private fun downscaleToLongEdge(bitmap: android.graphics.Bitmap, targetLongEdge: Int): android.graphics.Bitmap {
    val longEdge = maxOf(bitmap.width, bitmap.height)
    if (longEdge <= targetLongEdge) return bitmap
    val scale = targetLongEdge.toFloat() / longEdge
    val targetWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
    val targetHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
    return android.graphics.Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
}

private fun imageProxyToBitmap(image: ImageProxy, rotationDegrees: Int): android.graphics.Bitmap {
    val buffer = image.planes[0].buffer
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    if (rotationDegrees == 0) return decoded
    val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees.toFloat()) }
    val rotated = android.graphics.Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    // The unrotated frame is several MB and dead the moment its rotated copy exists.
    if (rotated !== decoded) decoded.recycle()
    return rotated
}
