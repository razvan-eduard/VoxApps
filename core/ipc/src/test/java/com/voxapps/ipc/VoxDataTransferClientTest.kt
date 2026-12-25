package com.voxapps.ipc

import android.content.Context
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What goes out on the bus, and what becomes of a send that Android refuses. */
class VoxDataTransferClientTest {

    @get:Rule val folder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val payload = slot<String>()

    @Before
    fun setup() {
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setPackage(any()) } answers { self as Intent }
        every { anyConstructed<Intent>().addFlags(any()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers { self as Intent }
        every { anyConstructed<Intent>().putExtra(VoxIpc.EXTRA_PAYLOAD, capture(payload)) } answers { self as Intent }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun stagedTexts(dirName: String): List<File> =
        File(folder.root, dirName).listFiles().orEmpty().toList()

    private fun refuseToSend() {
        every {
            context.sendOrderedBroadcast(any(), any(), any(), any(), any(), any(), any())
        } throws RuntimeException("data parcel size 2097152 bytes")
    }

    private fun assertReachesAStoppedApp() =
        verify { anyConstructed<Intent>().addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES) }

    @Test
    fun `a pushed schema reaches a Commander that was force-stopped`() {
        VoxDataTransferClient.pushSchemaChanged(
            context,
            VoxSatelliteSchema.of(asksModel = false, promptTemplate = null, taskId = "X")
        )
        assertReachesAStoppedApp()
    }

    @Test
    fun `a capability query reaches a Commander that was force-stopped`() = runTest {
        VoxCapabilityClient.isMultimodal(context, timeoutMs = 1)
        assertReachesAStoppedApp()
    }

    /** Android refuses an Intent that does not fit, by a throw out of the send. */
    @Test
    fun `a send that Android refuses is a failed result and not a crash`() = runTest {
        refuseToSend()
        val result = VoxDataTransferClient.sendCommand(context, "com.voxapps.notes", VoxCommand(op = "x"))
        assertNotNull(result)
        assertFalse(result!!.ok)
    }

    @Test
    fun `a large import goes out as a file and a small one as text`() = runTest {
        serveStagedFiles(context, folder.root)
        val large = "x".repeat(VoxTextFile.INLINE_LIMIT + 1)
        var handedOver: String? = null
        every {
            context.sendOrderedBroadcast(any(), any(), any(), any(), any(), any(), any())
        } answers { handedOver = stagedTexts("imports").singleOrNull()?.readText() }

        VoxDataTransferClient.requestImport(context, "com.voxapps.notes", large, timeoutMs = 1)
        val file = VoxCommand.fromJson(payload.captured)!!
        assertEquals(large, handedOver)
        assertNotNull(file.textUri)
        assertNull(file.text)
        verify { context.grantUriPermission("com.voxapps.notes", any(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }

        VoxDataTransferClient.requestImport(context, "com.voxapps.notes", "small", timeoutMs = 1)
        val inline = VoxCommand.fromJson(payload.captured)!!
        assertNull(inline.textUri)
        assertEquals("small", inline.text)
    }

    /** It is a whole backup in plain text, and nobody reads it any more. */
    @Test
    fun `the file of an import is gone once its time is up`() = runTest {
        serveStagedFiles(context, folder.root)
        VoxDataTransferClient.requestImport(
            context, "com.voxapps.notes", "x".repeat(VoxTextFile.INLINE_LIMIT + 1), timeoutMs = 1
        )

        assertEquals(emptyList<File>(), stagedTexts("imports"))
        verify { context.revokeUriPermission(any(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** Its caller had stopped waiting, so nobody deleted it. */
    @Test
    fun `any import deletes the file of an earlier one`() = runTest {
        serveStagedFiles(context, folder.root)
        val left = File(folder.root, "imports/text_left.json").apply {
            parentFile!!.mkdirs()
            writeText("old")
            setLastModified(System.currentTimeMillis() - 5 * 60_000L)
        }

        VoxDataTransferClient.requestImport(context, "com.voxapps.notes", "small", timeoutMs = 1)

        assertFalse(left.exists())
    }

    /** A satellite that does not know `textUri` reads `text` and finds none. */
    private fun oldSatellite(command: VoxCommand): VoxResult {
        val text = JSONObject(command.toJson()).optString("text")
        return if (text.isEmpty()) VoxResult(ok = false, text = "Invalid import payload")
        else VoxResult(ok = true, text = "${text.length} characters")
    }

    private suspend fun hand(payload: String, satellite: (VoxCommand) -> VoxResult?): Pair<VoxResult?, Int> {
        var asked = 0
        val result = VoxDataTransferClient.importByFile(payload, VoxIpc.IMPORT_MODE_MERGE, "content://x/a.json") {
            asked++
            satellite(it)
        }
        return result to asked
    }

    @Test
    fun `a satellite that does not read files gets the import as text`() = runTest {
        val payload = "x".repeat(150_000)
        assertEquals(VoxResult(ok = true, text = "150000 characters") to 2, hand(payload, ::oldSatellite))
    }

    @Test
    fun `a text that no transaction holds is not sent`() = runTest {
        // Two bytes a character: above the half of the buffer that a broadcast gets.
        val (result, asked) = hand("x".repeat(260_000), ::oldSatellite)
        assertFalse(result!!.ok)
        assertEquals(1, asked)
    }

    /** It may have written a part of the records, and a second import would write them again. */
    @Test
    fun `a refusal by a satellite that read the file stands`() = runTest {
        val refusal = VoxResult(ok = false, text = "locked", textUriRead = true)
        assertEquals(refusal to 1, hand("x".repeat(150_000)) { refusal })
        assertEquals(null to 1, hand("x".repeat(150_000)) { null })
    }

    /** An app that does not know the field answers with the text itself. */
    @Test
    fun `an export says that its answer may come as a file`() = runTest {
        VoxDataTransferClient.requestExport(context, "com.voxapps.notes", timeoutMs = 1)
        assertEquals(true, VoxCommand.fromJson(payload.captured)!!.acceptsTextUri)
    }
}
