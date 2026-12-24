package com.voxapps.commander

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxapps.commander.data.local.dao.FastMapDao
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.commander.data.remote.ModelDownloader
import com.voxapps.commander.domain.intent.interpreter.LocalLlmInterpreter
import com.whispercpp.whisper.WhisperContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented tests for three patterns of native crash.
 *
 * **WARNING:** Some tests in this class provoke a native crash (SIGSEGV/SIGILL) where the device or
 * the code allows one. It takes the process of the whole test run down, and the test fails by
 * process death. They are annotated with @Test, and their names end in `_crashReproduction` or
 * `_sigillCrashReproduction`.
 *
 * Run these tests individually:
 *   ./gradlew connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.voxapps.commander.NativeCrashReproductionTest#testName
 *
 * The patterns:
 *
 * 1. **On-device LLM SIGSEGV:**
 *    - Concurrent access to one model/context handle of llama.cpp (libllama.so via LlamaBridge,
 *      documented not thread-safe) from multiple coroutines
 *    - The Mutex in LocalLlmInterpreter keeps the calls apart, and the test exists to catch a
 *      regression in it
 *
 * 2. **Whisper.cpp SIGILL:**
 *    - An instruction in libwhisper.so that the CPU of the device does not support, run while ggml
 *      registers its CPU backend (ggml_backend_cpu_reg → ggml_cpu_init)
 *
 * 3. **GPU probe crash:**
 *    - A GPU driver that crashes during inference
 *    - GpuProbeService runs in the process com.voxapps.commander:gpuprobe, so the main process
 *      survives it
 */
@RunWith(AndroidJUnit4::class)
class NativeCrashReproductionTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    // ================================================================
    // Pattern 1: On-device LLM SIGSEGV — concurrent access
    // ================================================================

    /**
     * Pattern 1, against llama.cpp's context via LlamaBridge.
     *
     * Multiple concurrent coroutines call processCommand(), which runs on Dispatchers.IO and needs
     * the shared model/context handle inside LocalLlmInterpreter. The bridge is documented not
     * thread-safe — the Mutex in LocalLlmInterpreter is the only thing standing between this
     * and a crash, which is exactly what this test exists to catch a regression in.
     *
     * **Expected result:** The test PASSES: the Mutex runs the calls one after the other. Without
     * it they use the handle at the same time, which can crash the process (SIGSEGV) — the test
     * then fails with process death.
     *
     * Prerequisites: A model of the llama.cpp engine must be downloaded and selected. With no model
     * selected or none on disk the test returns early and passes.
     */
    @Test
    fun `llm_concurrentPredictSync_crashReproduction`() = runBlocking {
        val settingsRepo = getSettingsRepo()
        val modelDownloader = getModelDownloader()
        val interpreter = LocalLlmInterpreter(context, settingsRepo, modelDownloader, getFastMapDao())

        // Check if model is available
        val snapshot = settingsRepo.getSettingsSnapshot()
        val modelId = snapshot.activeIntentModelId
        if (modelId == null) {
            android.util.Log.w("NativeCrashTest", "No activeIntentModelId — skipping LLM crash test")
            return@runBlocking
        }

        val modelFile = modelDownloader.resolveLocalFile(modelId, snapshot.aiProcessor)
        if (modelFile == null || !modelFile.exists()) {
            android.util.Log.w("NativeCrashTest", "LLM model $modelId not downloaded — skipping crash test")
            return@runBlocking
        }

        android.util.Log.i("NativeCrashTest", "Starting concurrent LLM calls with model: $modelId")

        // Launch 3 concurrent processCommand calls — without the Mutex they would load the model
        // and decode on one handle at the same time, which can crash the process
        val results = (1..3).map { i ->
            async { interpreter.processCommand("play song number $i") }
        }.awaitAll()

        // Reached only when none of the calls crashed the process
        android.util.Log.i("NativeCrashTest", "Concurrent LLM calls completed without crash: $results")
    }

    // ================================================================
    // Pattern 2: Whisper.cpp SIGILL — illegal instruction in ggml
    // ================================================================

    /**
     * Pattern 2: SIGILL in libwhisper.so → ggml_cpu_init.
     *
     * Whisper.cpp's ggml backend registry sets up its CPU backend the first time the process asks
     * it for anything, here to create the context. That may execute an instruction not supported by
     * the device's SoC, if ggml is compiled for CPU features that the SoC lacks.
     *
     * **Expected result:** The test PASSES: the context is created. An unsupported instruction
     * crashes the process (SIGILL), and the test fails with process death.
     *
     * Prerequisites: Whisper native libraries must be loaded (system or downloaded), and the model
     * base.bin must be downloaded. Without that file the test returns early and passes.
     */
    @Test
    fun `whisper_ggmlCpuInit_sigillCrashReproduction`() {
        android.util.Log.i("NativeCrashTest", "Starting Whisper ggml_cpu_init — may SIGILL on this device")

        val modelDir = context.getExternalFilesDir(null)
        val modelFile = File(modelDir, "base.bin")

        if (!modelFile.exists()) {
            android.util.Log.w("NativeCrashTest", "Whisper model base.bin not found — skipping SIGILL test")
            return
        }

        // This calls whisper_init_from_file_with_params, which goes through:
        // ggml_backend_dev_count → ggml_backend_registry → ggml_backend_cpu_reg → ggml_cpu_init
        // If ggml_cpu_init uses an unsupported instruction, SIGILL occurs here
        val whisperContext = WhisperContext.createContextFromFile(modelFile.absolutePath, useGpu = false)

        // Reached only when ggml_cpu_init ran without a SIGILL
        android.util.Log.i("NativeCrashTest", "Whisper initContext completed without SIGILL")
        assertNotNull("Whisper context should be created", whisperContext)
        whisperContext.release()
    }

    /**
     * Tests that whisper init with a corrupted/empty model file is handled gracefully.
     */
    @Test
    fun `whisper_corruptedModel_doesNotCrash`() {
        // Create a fake/corrupted model file
        val modelDir = context.getExternalFilesDir(null)
        val fakeModel = File(modelDir, "fake_test_model.bin")
        fakeModel.writeText("this is not a valid ggml model file")

        android.util.Log.i("NativeCrashTest", "Testing whisper init with corrupted model")

        // This should throw (createContextFromFile throws RuntimeException on a null native
        // pointer), NOT crash with SIGSEGV
        var whisperContext: WhisperContext? = null
        try {
            whisperContext = WhisperContext.createContextFromFile(fakeModel.absolutePath, useGpu = false)
            android.util.Log.w("NativeCrashTest", "Whisper init returned non-null for corrupted model: $whisperContext")
        } catch (e: RuntimeException) {
            android.util.Log.i("NativeCrashTest", "Whisper init correctly threw exception for corrupted model: ${e.message}")
        } finally {
            whisperContext?.release()
            fakeModel.delete()
        }
    }

    // ================================================================
    // Pattern 3: GPU probe crash — isolated in a process of its own
    // ================================================================

    /**
     * Verifies that GpuProbeService runs in a separate process (:gpuprobe)
     * so that a SIGSEGV during GPU inference doesn't kill the main app process.
     *
     * This is a non-crash test — it verifies the isolation mechanism works.
     */
    @Test
    fun `vulkan_probeService_isIsolatedProcess`() {
        val pm = context.packageManager
        val serviceInfo = pm.getServiceInfo(
            android.content.ComponentName(context, com.voxapps.commander.domain.diagnostic.GpuProbeService::class.java),
            android.content.pm.PackageManager.GET_META_DATA
        )

        assertNotNull("GpuProbeService should be registered", serviceInfo)

        // Check if the service declares android:process=":gpuprobe"
        // The process name should contain "gpuprobe"
        val processName = serviceInfo.processName
        android.util.Log.i("NativeCrashTest", "GpuProbeService process: $processName")

        // If processName is set to :gpuprobe, the service runs in a separate process
        // and a crash there won't kill the main app
        assertTrue(
            "GpuProbeService should run in isolated process (:gpuprobe), got: $processName",
            processName != null && processName.contains("gpuprobe")
        )
    }

    // ================================================================
    // Helpers
    // ================================================================

    private fun getSettingsRepo(): SettingsRepository {
        val appContext = context.applicationContext
        // Use the real AppContainer to get the real SettingsRepository
        val container = (appContext as? com.voxapps.commander.VoxApplication)?.container
            ?: throw IllegalStateException("Could not get AppContainer")
        return container.settingsRepository
    }

    private fun getModelDownloader(): ModelDownloader {
        val appContext = context.applicationContext
        val container = (appContext as? com.voxapps.commander.VoxApplication)?.container
            ?: throw IllegalStateException("Could not get AppContainer")
        return container.modelDownloader
    }

    private fun getFastMapDao(): FastMapDao {
        val appContext = context.applicationContext
        val container = (appContext as? com.voxapps.commander.VoxApplication)?.container
            ?: throw IllegalStateException("Could not get AppContainer")
        return container.fastMapDao
    }
}
