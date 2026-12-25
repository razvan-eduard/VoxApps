package com.voxapps.services

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.util.Base64
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import java.io.File
import java.io.FileNotFoundException

/** What the tests parse: a schema with one list. */
data class SampleSchema(val items: List<String> = emptyList())

/** A schema of the folder `app`, which serves nothing without a list that holds something. */
internal fun sampleSchema(
    fileName: String,
    onLoaded: (SampleSchema) -> Unit = {}
): RemoteSchema<SampleSchema> = RemoteSchema(
    fileName = fileName,
    type = SampleSchema::class.java,
    usable = { it.items.isNotEmpty() },
    tag = "SampleSchema",
    folder = "app",
    onLoaded = onLoaded
)

/** Puts [text] where the repository at [root] serves [fileName] of the folder `app`. */
internal fun serve(root: File, fileName: String, text: String) {
    File(root, "remote-schemas/app/$fileName").apply { parentFile!!.mkdirs() }.writeText(text)
}

/** A context whose app keeps its files in [filesDir] and ships [bundled], file name to text. */
internal fun contextOver(filesDir: File, bundled: Map<String, String> = emptyMap()): Context {
    val assets = mockk<AssetManager>()
    every { assets.open(any<String>()) } answers {
        val name = firstArg<String>().substringAfterLast('/')
        bundled[name]?.byteInputStream() ?: throw FileNotFoundException(name)
    }
    val preferences = mockk<SharedPreferences>(relaxed = true)
    every { preferences.getLong(any(), any()) } returns 0L

    val context = mockk<Context>()
    every { context.applicationContext } returns context
    every { context.filesDir } returns filesDir
    every { context.assets } returns assets
    every { context.getSharedPreferences(any(), any()) } returns preferences
    return context
}

/** The address of a folder on this machine that holds `remote-schemas/`. */
internal fun mirrorOf(root: File): String = "file://${root.absolutePath}"

/** The checkout, whose `remote-schemas/` carries the genuine manifest and its signature. */
internal fun repositoryRoot(): File =
    generateSequence(File(".").absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "remote-schemas/manifest.json.sig").exists() }
        ?: error("remote-schemas not found from ${File(".").absolutePath}")

/** The android.jar of the unit tests has no working Base64. */
internal fun useJavaBase64() {
    mockkStatic(Base64::class)
    every { Base64.decode(any<String>(), any()) } answers {
        java.util.Base64.getMimeDecoder().decode(firstArg<String>())
    }
}
