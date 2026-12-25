package com.voxapps.ipc

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import java.io.File

/** Lets [context] stage files under [cacheDir], with a FileProvider that serves each by its name. */
internal fun serveStagedFiles(context: Context, cacheDir: File) {
    every { context.cacheDir } returns cacheDir
    every { context.packageName } returns "com.voxapps.app"
    mockkStatic(FileProvider::class)
    every { FileProvider.getUriForFile(any(), any(), any()) } answers {
        val address = "content://${secondArg<String>()}/${thirdArg<File>().name}"
        mockk<Uri> { every { this@mockk.toString() } returns address }
    }
}
