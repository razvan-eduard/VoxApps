package com.voxapps.commander.data.remote

import android.content.Context
import com.voxapps.commander.BuildConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Structural clone of [WhisperEngineManagerTest] for the llama runtime's manager: these pin the
 *  download discipline (adopt-by-digest, .tmp→verify→rename, marker-last) of a build that leaves the
 *  library out of its APK, and that a build which packs it downloads nothing. */
class LlamaEngineManagerTest {

    private lateinit var context: Context
    private lateinit var manager: LlamaEngineManager
    private lateinit var tempDir: File
    private lateinit var libDir: File
    private lateinit var appInfo: android.content.pm.ApplicationInfo

    @Before
    fun setup() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0

        mockkObject(com.voxapps.logging.Logger)
        every { com.voxapps.logging.Logger.log(any(), any()) } returns Unit

        tempDir = File(System.getProperty("java.io.tmpdir"), "vox_llama_test_${System.currentTimeMillis()}")
        tempDir.mkdirs()

        context = mockk(relaxed = true)

        // filesDir for the folder of the downloads — derived through the helper the loader's callers use.
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        every { context.filesDir } returns filesDir
        libDir = LlamaEngineManager.loadDir(context, bundled = false)!!

        appInfo = android.content.pm.ApplicationInfo()
        appInfo.nativeLibraryDir = File(tempDir, "nativeLibs").apply { mkdirs() }.absolutePath
        every { context.applicationInfo } returns appInfo

        manager = downloading()
    }

    private val commit = "a".repeat(40)

    /** Wires real asset streams; without this the relaxed mock reads as "no assets recorded". */
    private fun mockAssets(digestLines: String? = null, commitText: String? = commit) {
        val assets = mockk<android.content.res.AssetManager>()
        if (commitText != null) {
            every { assets.open("llama-libs.commit") } answers { commitText.byteInputStream() }
        } else {
            every { assets.open("llama-libs.commit") } throws java.io.FileNotFoundException()
        }
        if (digestLines != null) {
            every { assets.open("llama-libs.sha256") } answers { digestLines.byteInputStream() }
        } else {
            every { assets.open("llama-libs.sha256") } throws java.io.FileNotFoundException()
        }
        every { context.assets } returns assets
    }

    private fun sha256(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** An offline client: every request gets this status and body, freshly built per call. */
    private fun clientReturning(code: Int, body: String = ""): OkHttpClient {
        val client = mockk<OkHttpClient>()
        every { client.newCall(any()) } answers {
            val request = firstArg<Request>()
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody(null))
                .build()
            mockk<Call> { every { execute() } returns response }
        }
        return client
    }

    /** The manager of a build whose APK holds the library, and that of a build whose APK does not. */
    private fun packed(client: OkHttpClient = clientReturning(500)) =
        LlamaEngineManager(context, client, bundled = true)
    private fun downloading(client: OkHttpClient = clientReturning(500)) =
        LlamaEngineManager(context, client, bundled = false)

    @Test
    fun `a debug build treats the library it packs as bundled`() = runTest {
        // A release build in `minimal` leaves the library out, so it rightly downloads it.
        assumeTrue(BuildConfig.DEBUG)
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256("lib")}  $it" },
            commitText = commit
        )
        val client = clientReturning(200, "lib")

        assertFalse(LlamaEngineManager(context, client).repairLibs())
        verify(exactly = 0) { client.newCall(any()) }
        assertNull(LlamaEngineManager.loadDir(context))
    }

    @Test
    fun `a build that packs the library neither loads nor keeps what another build downloaded`() {
        libDir.mkdirs()
        LlamaEngineManager.LLAMA_LIBS.forEach { File(libDir, it).writeText("another build's lib") }

        assertEquals(libDir, downloading().loadDir)
        downloading().removeLeftovers()
        assertTrue(LlamaEngineManager.LLAMA_LIBS.all { File(libDir, it).exists() })

        assertNull(packed().loadDir)
        packed().removeLeftovers()
        assertFalse(libDir.exists())
    }

    @Test
    fun `a build that packs the library makes no call, whatever state the packed one is in`() = runTest {
        // The assets are those that a download needs, so that only the build's own word stops it.
        val bytes = "genuine library bytes"
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256(bytes)}  $it" },
            commitText = commit
        )
        val apkLibs = File(appInfo.nativeLibraryDir)
        val calls = mutableListOf<String>()
        for (state in listOf("missing", "empty", "there")) {
            LlamaEngineManager.LLAMA_LIBS.forEach {
                File(apkLibs, it).delete()
                if (state != "missing") File(apkLibs, it).writeText(if (state == "empty") "" else "packed lib")
            }
            val client = clientReturning(200, bytes)
            val m = packed(client)
            if (m.needsRefresh()) calls += "$state: needsRefresh asks for a download"
            for ((name, call) in listOf<Pair<String, suspend () -> Boolean>>(
                "downloadLibs" to { m.downloadLibs() }, "repairLibs" to { m.repairLibs() }
            )) {
                libDir.deleteRecursively()
                if (call()) calls += "$state: $name reports a library"
                if (runCatching { verify(exactly = 0) { client.newCall(any()) } }.isFailure) {
                    calls += "$state: $name uses the network"
                }
            }
        }

        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `a build that downloads fetches a missing library, and fetches it again to repair it`() = runTest {
        val bytes = "genuine library bytes"
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256(bytes)}  $it" },
            commitText = commit
        )
        val client = clientReturning(200, bytes)
        val m = downloading(client)

        assertTrue(m.needsRefresh())
        assertTrue(m.downloadLibs())
        verify(exactly = LlamaEngineManager.LLAMA_LIBS.size) { client.newCall(any()) }
        assertFalse(m.needsRefresh())

        assertTrue(m.repairLibs())
        verify(exactly = 2 * LlamaEngineManager.LLAMA_LIBS.size) { client.newCall(any()) }
    }

    @Test
    fun `needsRefresh follows the build that the marker names`() {
        mockAssets(commitText = commit)
        libDir.mkdirs()
        LlamaEngineManager.LLAMA_LIBS.forEach { File(libDir, it).writeText("lib") }

        File(libDir, ".llama-commit").writeText("b".repeat(40))
        assertTrue(downloading().needsRefresh())
        File(libDir, ".llama-commit").writeText(commit)
        assertFalse(downloading().needsRefresh())
    }

    @Test
    fun `needsRefresh notices an empty library file`() {
        libDir.mkdirs()
        File(libDir, LlamaEngineManager.LLAMA_LIBS[0]).writeText("")

        assertTrue(manager.needsRefresh())
    }

    @Test
    fun `downloadLibs refuses to guess when the build recorded no commit`() = runTest {
        // Unlike whisper there is no legacy shared tag to fall back to: with no recorded build pin
        // there is no release this build can correctly ask for.
        mockAssets(commitText = null)

        assertFalse(downloading(clientReturning(200, "anything")).downloadLibs())
    }

    @Test
    fun `downloadLibs adopts files matching the recorded digests and stamps the marker`() = runTest {
        libDir.mkdirs()
        val contents = LlamaEngineManager.LLAMA_LIBS.associateWith { "$it genuine bytes" }
        contents.forEach { (name, bytes) -> File(libDir, name).writeText(bytes) }
        mockAssets(
            digestLines = contents.entries.joinToString("\n") { "${sha256(it.value)}  ${it.key}" },
            commitText = commit
        )

        // Any network call is a failure here: everything on disk verifies, so nothing may fetch.
        val m = downloading(clientReturning(500))
        assertTrue(m.downloadLibs())
        assertEquals(commit, File(libDir, ".llama-commit").readText())
    }

    @Test
    fun `a second downloadLibs after adoption fetches nothing`() = runTest {
        libDir.mkdirs()
        val bytes = "genuine library bytes"
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256(bytes)}  $it" },
            commitText = commit
        )
        val first = downloading(clientReturning(200, bytes))
        assertTrue(first.downloadLibs())

        // The refetch-every-launch failure mode: a marker that never lands, or staleness that
        // misreads it, would send this second call back to the network — which now always fails.
        val second = downloading(clientReturning(500))
        assertTrue(second.downloadLibs())
        assertFalse(second.needsRefresh())
    }

    @Test
    fun `downloadLibs replaces files that do not match the recorded digest`() = runTest {
        libDir.mkdirs()
        val goodBytes = "genuine library bytes"
        LlamaEngineManager.LLAMA_LIBS.forEach { File(libDir, it).writeText("tampered") }
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256(goodBytes)}  $it" },
            commitText = commit
        )

        val m = downloading(clientReturning(200, goodBytes))
        assertTrue(m.downloadLibs())
        LlamaEngineManager.LLAMA_LIBS.forEach {
            assertEquals(goodBytes, File(libDir, it).readText())
        }
    }

    @Test
    fun `downloadLibs rejects a download that fails verification and leaves nothing behind`() = runTest {
        libDir.mkdirs()
        mockAssets(
            digestLines = LlamaEngineManager.LLAMA_LIBS.joinToString("\n") { "${sha256("expected bytes")}  $it" },
            commitText = commit
        )

        val m = downloading(clientReturning(200, "wrong bytes"))
        assertFalse(m.downloadLibs())
        assertFalse(File(libDir, LlamaEngineManager.LLAMA_LIBS[0]).exists())
        assertFalse(File(libDir, ".llama-commit").exists())
    }
}
