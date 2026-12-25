package com.voxapps.ipc

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** What stays in the cache of an app that hands a text over as a file. */
class VoxTextFileTest {

    @get:Rule val folder = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val exports by lazy { File(folder.root, "exports").apply { mkdirs() } }

    @Before
    fun setup() = serveStagedFiles(context, folder.root)

    @After
    fun tearDown() = unmockkAll()

    private fun stage() = VoxTextFile.stage(context, "exports", "text", "com.voxapps.hub")

    private fun leave(name: String, minutesAgo: Int): File = File(exports, name).apply {
        writeText("old")
        setLastModified(System.currentTimeMillis() - minutesAgo * 60_000L)
    }

    /** An export is read within a minute, so an older text has served its purpose. */
    @Test
    fun `only the text of an earlier transfer is left behind`() {
        val served = leave("text_served.json", minutesAgo = 5)
        val beingRead = leave("text_being_read.json", minutesAgo = 0)
        val archive = leave("export_receipts_1.zip", minutesAgo = 5)

        VoxTextFile.discardLeftovers(context)

        assertEquals(false, served.exists())
        assertEquals("another transfer may still read it", true, beingRead.exists())
        assertEquals("the archives are read later, when every app has answered", true, archive.exists())
        verify(exactly = 1) { context.revokeUriPermission(any(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    @Test
    fun `a text that cannot be handed over does not stay`() {
        every { FileProvider.getUriForFile(any(), any(), any()) } throws IllegalArgumentException("no such root")

        assertThrows(IllegalArgumentException::class.java) { stage() }
        assertEquals(emptyList<String>(), exports.list().orEmpty().toList())
    }
}
