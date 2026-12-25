package com.voxapps.backup

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.voxapps.ipc.VoxCommand
import com.voxapps.ipc.VoxIpc
import com.voxapps.ipc.VoxResult
import com.voxapps.ipc.VoxTextFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException

/** How the text of an import gets in and that of an export gets out: inside the broadcast, or as a
 *  file where it is too large for that. */
class VoxBackupDispatchTest {

    @get:Rule val folder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val large = VoxResult(ok = true, text = "x".repeat(VoxTextFile.INLINE_LIMIT + 1), attachmentUri = "content://zip")
    private val reader = VoxCommand(op = VoxIpc.OP_EXPORT, acceptsTextUri = true)

    @Before
    fun setup() {
        every { context.cacheDir } returns folder.root
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(any(), any(), any()) } answers {
            mockk<Uri> { every { this@mockk.toString() } returns "content://text" }
        }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun staged(): List<File> = File(folder.root, "exports").listFiles().orEmpty().toList()

    @Test
    fun `a large export goes back as a file`() {
        assertEquals(
            VoxResult(ok = true, text = "", attachmentUri = "content://zip", textUri = "content://text"),
            VoxBackupDispatch.asItFits(context, reader, large)
        )
        assertEquals(large.text, staged().single().readText())
    }

    /** It would take the empty text for the export. */
    @Test
    fun `a sender that does not read files gets the text`() {
        assertEquals(large, VoxBackupDispatch.asItFits(context, VoxCommand(op = VoxIpc.OP_EXPORT), large))
        assertEquals(emptyList<File>(), staged())
    }

    @Test
    fun `a small export goes back as text`() {
        val small = VoxResult(ok = true, text = "{}")
        assertEquals(small, VoxBackupDispatch.asItFits(context, reader, small))
    }

    @Test
    fun `a text that cannot be handed over as a file goes back inside the answer`() {
        every { FileProvider.getUriForFile(any(), any(), any()) } throws IllegalArgumentException("no such root")
        assertEquals(large, VoxBackupDispatch.asItFits(context, reader, large))
        assertEquals("and the file does not stay", emptyList<File>(), staged())
    }

    /** Not every export is large, and the text of the last one has long been read. */
    @Test
    fun `any answer deletes the file of an earlier one`() = runTest {
        val left = File(folder.root, "exports/text_left.json").apply {
            parentFile!!.mkdirs()
            writeText("old")
            setLastModified(System.currentTimeMillis() - 5 * 60_000L)
        }

        VoxBackupDispatch.answer(context, reader) { VoxResult(ok = true, text = "{}") }

        assertEquals(false, left.exists())
    }

    private val import = VoxCommand(op = VoxIpc.OP_IMPORT, textUri = "content://import")

    /** The mark keeps the sender from sending the import a second time. */
    @Test
    fun `an import that was read says so, whatever became of it`() = runTest {
        mockkObject(VoxTextFile)
        every { VoxTextFile.read(context, "content://import") } returns "payload"

        assertEquals(
            VoxResult(ok = true, text = "payload", textUriRead = true),
            VoxBackupDispatch.answer(context, import) { VoxResult(ok = true, text = it) }
        )
        assertEquals(
            VoxResult(ok = false, text = "half done", textUriRead = true),
            VoxBackupDispatch.answer(context, import) { error("half done") }
        )
    }

    @Test
    fun `an import that could not be read is refused without the mark`() = runTest {
        mockkObject(VoxTextFile)
        every { VoxTextFile.read(context, "content://import") } throws FileNotFoundException("gone")

        assertEquals(
            VoxResult(ok = false, text = "gone"),
            VoxBackupDispatch.answer(context, import) { error("nothing to work on") }
        )
    }
}
