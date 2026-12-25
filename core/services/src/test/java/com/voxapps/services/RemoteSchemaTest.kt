package com.voxapps.services

import com.google.gson.JsonObject
import com.voxapps.services.RemoteSchema.Refreshed
import com.voxapps.services.RemoteSchema.Source
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.SocketTimeoutException

/**
 * Which copy of a schema is in force, and what the app says about where it came from.
 *
 * The repository is a folder on this machine, so a check runs as it does on a phone, without a
 * network. Every schema here has a file name of its own: [SchemaCatalog] keeps each one that was
 * ever constructed, and a check covers all of them.
 */
class RemoteSchemaTest {

    @get:Rule val folder = TemporaryFolder()

    private val repository by lazy { folder.newFolder("repository") }
    private val filesDir by lazy { folder.newFolder("files") }

    private fun serve(fileName: String, text: String) = serve(repository, fileName, text)

    private fun check(schema: RemoteSchema<*>): Refreshed? = runBlocking {
        SchemaCatalog.refreshAll(mirrorOf(repository))[schema.fileName]
    }

    @Test
    fun `a fork's copy is still unverified after a restart`() {
        serve("restart.json", """{"items":["fork"]}""")
        val context = contextOver(filesDir)

        val first = sampleSchema("restart.json").apply { init(context) }
        assertEquals(Refreshed.Updated, check(first))
        assertEquals(Source.UNVERIFIED, first.source)

        val second = sampleSchema("restart.json").apply { init(context) }
        assertEquals(listOf("fork"), second.value?.items)
        assertEquals(Source.UNVERIFIED, second.source)
    }

    /** Nothing beside such a copy says who vouched for it, so the next check settles it. */
    @Test
    fun `a check that finds the same bytes corrects what the saved copy counts as`() {
        serve("unmarked.json", """{"items":["fork"]}""")
        File(filesDir, "unmarked.json").writeText("""{"items":["fork"]}""")
        val context = contextOver(filesDir)

        val first = sampleSchema("unmarked.json").apply { init(context) }
        assertEquals(Refreshed.Unchanged, check(first))
        assertEquals(Source.UNVERIFIED, first.source)
        assertEquals(Source.UNVERIFIED, sampleSchema("unmarked.json").apply { init(context) }.source)
    }

    @Test
    fun `a copy that the signed manifest covers counts as signed, after a restart too`() {
        useJavaBase64()
        fun external() = RemoteSchema(
            fileName = "external_services.json",
            type = JsonObject::class.java,
            usable = { true },
            tag = "RemoteSchemaTest",
            folder = "expenses"
        )
        val context = contextOver(filesDir)

        val first = external().apply { init(context) }
        runBlocking { SchemaCatalog.refreshAll(mirrorOf(repositoryRoot())) }
        assertEquals(Source.ACCEPTED, first.source)
        assertEquals(Source.ACCEPTED, external().apply { init(context) }.source)
    }

    @Test
    fun `a reset leaves nothing of the fetched copy behind`() {
        serve("reset.json", """{"items":["fork"]}""")
        val schema = sampleSchema("reset.json")
            .apply { init(contextOver(filesDir, mapOf("reset.json" to """{"items":["bundled"]}"""))) }
        check(schema)

        assertTrue(schema.resetToBundled())
        assertEquals(Source.BUNDLED, schema.source)
        assertEquals(listOf("bundled"), schema.value?.items)
        assertEquals(emptyList<String>(), filesDir.list().orEmpty().filter { it.startsWith("reset.json") })
    }

    /** The folder in the place of the temporary file makes the write fail, as a full disk does. */
    @Test
    fun `a save that fails leaves the saved copy as it was`() {
        val old = """{"items":["old"]}"""
        serve("full-disk.json", """{"items":["new"]}""")
        File(filesDir, "full-disk.json").writeText(old)
        File(filesDir, "full-disk.json.tmp/occupied").mkdirs()

        val schema = sampleSchema("full-disk.json").apply { init(contextOver(filesDir)) }
        assertEquals(Refreshed.Updated, check(schema))
        assertEquals(listOf("new"), schema.value?.items)
        assertEquals(old, File(filesDir, "full-disk.json").readText())
    }

    /** The new copy is in force and only the old one is saved. */
    @Test
    fun `a repository that goes back to the saved copy is followed`() {
        val old = """{"items":["old"]}"""
        File(filesDir, "goes-back.json").writeText(old)
        val blocked = File(filesDir, "goes-back.json.tmp/occupied").apply { mkdirs() }
        val schema = sampleSchema("goes-back.json").apply { init(contextOver(filesDir)) }

        serve("goes-back.json", """{"items":["new"]}""")
        assertEquals(Refreshed.Updated, check(schema))
        assertEquals(listOf("new"), schema.value?.items)

        serve("goes-back.json", old)
        assertEquals(Refreshed.Updated, check(schema))
        assertEquals(listOf("old"), schema.value?.items)

        // Once the copy in force can be saved, the check does that too.
        blocked.parentFile!!.deleteRecursively()
        serve("goes-back.json", """{"items":["newer"]}""")
        assertEquals(Refreshed.Updated, check(schema))
        assertEquals("""{"items":["newer"]}""", File(filesDir, "goes-back.json").readText())
        assertEquals(Refreshed.Unchanged, check(schema))
    }

    /** The bundled copy applies then, so "unchanged" would say that the served one does. */
    @Test
    fun `a saved copy that the app cannot use is not called unchanged`() {
        val bad = """{"items":["bad"]}"""
        serve("not-in-force.json", bad)
        File(filesDir, "not-in-force.json").writeText(bad)
        val schema = sampleSchema("not-in-force.json", onLoaded = { if ("bad" in it.items) error("cannot be read") })
            .apply { init(contextOver(filesDir, mapOf("not-in-force.json" to """{"items":["bundled"]}"""))) }

        assertEquals(Refreshed.Rejected, check(schema))
        assertEquals(listOf("bundled"), schema.value?.items)
        assertEquals(Source.BUNDLED, schema.source)
    }

    @Test
    fun `a served copy that its registry cannot take is refused and not saved`() {
        serve("throws.json", """{"items":["bad"]}""")
        val schema = sampleSchema("throws.json", onLoaded = { if ("bad" in it.items) error("cannot be read") })
            .apply { init(contextOver(filesDir, mapOf("throws.json" to """{"items":["bundled"]}"""))) }

        assertEquals(Refreshed.Rejected, check(schema))
        assertEquals(listOf("bundled"), schema.value?.items)
        assertEquals(Source.BUNDLED, schema.source)
        assertFalse(File(filesDir, "throws.json").exists())
    }

    @Test
    fun `a saved copy that its registry cannot take gives way to the bundled one`() {
        File(filesDir, "stranded.json").writeText("""{"items":["bad"]}""")
        val schema = sampleSchema("stranded.json", onLoaded = { if ("bad" in it.items) error("cannot be read") })
            .apply { init(contextOver(filesDir, mapOf("stranded.json" to """{"items":["bundled"]}"""))) }

        assertEquals(listOf("bundled"), schema.value?.items)
        assertEquals(Source.BUNDLED, schema.source)
    }

    /** Gson leaves an explicit null in a list that Kotlin takes for never null. */
    @Test
    fun `a copy that cannot even be judged is refused`() {
        serve("null-list.json", """{"items":null}""")
        val schema = sampleSchema("null-list.json").apply { init(contextOver(filesDir)) }

        assertEquals(Refreshed.Rejected, check(schema))
        assertFalse(File(filesDir, "null-list.json").exists())
    }

    @Test
    fun `a server that accepts and never answers ends the read`() {
        ServerSocket(0).use { silent ->
            val started = System.nanoTime()
            // Without a deadline of its own the read would end only here, with another exception.
            Thread { Thread.sleep(3_000); silent.close() }.apply { isDaemon = true }.start()
            assertThrows(SocketTimeoutException::class.java) {
                SchemaRepo.read("http://127.0.0.1:${silent.localPort}/x.json", timeoutMs = 200)
            }
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
        }
    }
}
