package com.voxapps.nativelibs

import android.content.Context
import android.content.pm.ApplicationInfo
import com.voxapps.logging.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Where [NativeLibs] loads from and which downloaded folders it keeps, in a build that packs its
 * libraries and in one that downloads them.
 *
 * No JVM has the libraries of an APK. So an empty list stands for libraries that all load, and
 * libabsent.so for one that the linker does not find.
 */
class NativeLibsLoadTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val context = mockk<Context>()
    private lateinit var filesDir: File

    @Before
    fun setup() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } returns Unit
        every { Logger.e(any(), any(), any()) } returns Unit

        filesDir = folder.newFolder("files")
        every { context.filesDir } returns filesDir
        every { context.applicationInfo } returns
            ApplicationInfo().apply { nativeLibraryDir = folder.newFolder("apk").path }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun packing(vararg libs: String) = NativeLibs("planted", "2", libs.toList(), bundled = true)
    private fun downloading(vararg libs: String) = NativeLibs("planted", "2", libs.toList(), bundled = false)

    /** Puts a copy of libabsent.so into a folder under filesDir. It is text, so no linker takes it. */
    private fun copyIn(name: String) =
        File(filesDir, name).apply { mkdirs() }.let { File(it, "libabsent.so") }.apply { writeText("a copy") }

    private fun foldersLeft() = filesDir.list().orEmpty().sorted()

    @Test
    fun `a build that packs its libraries removes every downloaded copy once its own are loaded`() {
        listOf("native_libs", "native_libs_planted-v1", "native_libs_planted-v2", "models").forEach(::copyIn)
        val libs = packing()

        runBlocking { libs.init(context) }

        assertEquals(NativeLibs.Status.READY, libs.status.value)
        assertEquals(listOf("models"), foldersLeft())
    }

    @Test
    fun `a build that downloads keeps the folder of its version and removes the others once it is loaded`() {
        listOf("native_libs", "native_libs_planted-v1", "native_libs_planted-v2", "models").forEach(::copyIn)
        val libs = downloading()

        runBlocking { libs.init(context) }

        assertEquals(NativeLibs.Status.READY, libs.status.value)
        assertEquals(listOf("models", "native_libs_planted-v2"), foldersLeft())
    }

    @Test
    fun `a packed library that does not load is an error with the reason of the linker, with a copy on the device or without`() {
        for (copied in listOf(false, true)) {
            if (copied) copyIn("native_libs_planted-v2")
            val libs = packing("libabsent.so")

            runBlocking { libs.init(context) }

            assertEquals(NativeLibs.Status.ERROR, libs.status.value)
            verify(exactly = if (copied) 2 else 1) {
                Logger.e(any(), match { "no absent in java.library.path" in it }, any())
            }
        }
        assertEquals(listOf("native_libs_planted-v2"), foldersLeft())
    }

    @Test
    fun `a build that downloads loads the copy it has fetched, and names a library it has no copy of`() {
        val missing = assertThrows(IllegalStateException::class.java) { downloading("libabsent.so").loadAll(context) }
        assertEquals("Missing native library: libabsent.so", missing.message)

        val copy = copyIn("native_libs_planted-v2")
        val refused = assertThrows(UnsatisfiedLinkError::class.java) { downloading("libabsent.so").loadAll(context) }
        assertTrue("the linker was not given the copy: ${refused.message}", copy.path in refused.message.orEmpty())
    }

    @Test
    fun `a downloaded copy counts as a library of a build that downloads alone`() {
        copyIn("native_libs_planted-v2")

        assertTrue(downloading("libabsent.so").hasLib(context, "libabsent.so"))
        assertFalse(packing("libabsent.so").hasLib(context, "libabsent.so"))
    }
}
