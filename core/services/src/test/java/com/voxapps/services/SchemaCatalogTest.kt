package com.voxapps.services

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** What a check over every schema does where something else happens at the same time. */
class SchemaCatalogTest {

    @get:Rule val folder = TemporaryFolder()

    private fun repositoryWith(vararg fileNames: String): File =
        folder.newFolder("repository").also { root ->
            fileNames.forEach { serve(root, it, """{"items":["served"]}""") }
        }

    @Test
    fun `a reset ends the check that is running`() {
        val repository = repositoryWith("first.json", "second.json")
        val filesDir = folder.newFolder("files")
        val context = contextOver(filesDir)

        var hasReset = false
        sampleSchema("first.json") {
            if (!hasReset) {
                hasReset = true
                SchemaCatalog.resetAll()
            }
        }.init(context)
        val second = sampleSchema("second.json").apply { init(context) }

        val results = runBlocking { SchemaCatalog.refreshAll(mirrorOf(repository)) }

        assertTrue(hasReset)
        assertFalse(File(filesDir, "second.json").exists())
        assertEquals(null, second.value)
        assertFalse("second.json" in results)
    }

    @Test
    fun `a check after a reset runs in full`() {
        val repository = repositoryWith("after-reset.json")
        val filesDir = folder.newFolder("files")
        val schema = sampleSchema("after-reset.json").apply { init(contextOver(filesDir)) }

        SchemaCatalog.resetAll()
        runBlocking { SchemaCatalog.refreshAll(mirrorOf(repository)) }

        assertEquals(listOf("served"), schema.value?.items)
        assertTrue(File(filesDir, "after-reset.json").exists())
    }

    /** The settings screen starts a check from the main thread, where Android refuses a request. */
    @Test
    fun `no file is read on the thread that asks for the check`() {
        val repository = repositoryWith("threads.json")
        sampleSchema("threads.json").init(contextOver(folder.newFolder("files")))

        val readers = CopyOnWriteArrayList<Thread>()
        mockkObject(SchemaRepo)
        try {
            every { SchemaRepo.read(any(), any()) } answers {
                readers += Thread.currentThread()
                callOriginal()
            }
            runBlocking { SchemaCatalog.refreshAll(mirrorOf(repository)) }
        } finally {
            unmockkObject(SchemaRepo)
        }

        assertTrue(readers.isNotEmpty())
        assertFalse(Thread.currentThread() in readers)
    }
}
