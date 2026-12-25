package com.voxapps.ipc

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * A file that an app wrote into its cache for another app of the family, which reads it at [uri].
 *
 * [stage] writes it and gives the other app the right to read it. An app that learns when the file
 * has been read calls [discard]; what is left behind otherwise goes by the rules of whoever staged
 * it, see [VoxTextFile.discardLeftovers].
 */
class VoxStagedFile private constructor(val uri: Uri, private val file: File) {

    /** Deletes the file and takes back the right to read it. */
    fun discard(context: Context) {
        file.delete()
        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    companion object {
        /** The folder under the cache for what an app hands out with an export. The `file_paths.xml`
         *  of every app that answers one names it. */
        const val EXPORT_DIR = "exports"

        /** The folder under the cache for what belongs to an import. Hub hands files out from it, and
         *  its `file_paths.xml` names it. A satellite that restores a backup file of its own unpacks
         *  the zips of that into the folder of this name in its own cache, and hands out nothing. */
        const val IMPORT_DIR = "imports"

        /** The authority of the FileProvider of an app, which is the same in every app of the
         *  family but for the package name. */
        fun authorityOf(context: Context): String = "${context.packageName}.fileprovider"

        /**
         * Has [write] fill [fileName] under `cacheDir/[dirName]` and lets [readerPackage] read it.
         *
         * Null where [write] answers that there was nothing to write. No file stays behind then, nor
         * where this throws.
         */
        fun stage(
            context: Context,
            dirName: String,
            fileName: String,
            readerPackage: String,
            authority: String = authorityOf(context),
            write: (File) -> Boolean
        ): VoxStagedFile? {
            val file = File(File(context.cacheDir, dirName).apply { mkdirs() }, fileName)
            var staged = false
            try {
                if (!write(file)) return null
                val uri = FileProvider.getUriForFile(context, authority, file)
                context.grantUriPermission(readerPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                staged = true
                return VoxStagedFile(uri, file)
            } finally {
                if (!staged) file.delete()
            }
        }

        /** The staged [file] of an earlier process or transfer, to be discarded. */
        internal fun leftBehind(context: Context, file: File): VoxStagedFile =
            VoxStagedFile(FileProvider.getUriForFile(context, authorityOf(context), file), file)
    }
}
