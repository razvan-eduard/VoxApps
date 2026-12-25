package com.voxapps.ipc

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID

/**
 * A text that is too large for an Intent, handed to another app of the family as a file.
 *
 * A command and its result each cross in one binder transaction, and a character takes two bytes
 * there. The buffer of about 1 MB is shared by the whole process, and a broadcast gets half of it,
 * since it reaches its receiver as a one-way transaction. A text longer than [INLINE_LIMIT] is
 * therefore written to a [VoxStagedFile], and the other app gets the address of the file and the
 * right to read it: [VoxCommand.textUri] and [VoxResult.textUri].
 *
 * The file is a whole backup in plain text, with the API keys where they were asked for, so it does
 * not stay. Whoever sends an import learns from the reply that it has been read and discards it
 * then. Whoever answers an export learns nothing of the kind, so [discardLeftovers] deletes that
 * file later.
 */
object VoxTextFile {

    /** In characters. Far enough below the buffer to leave room for the escapes that JSON adds, and
     *  for what else is on its way. */
    const val INLINE_LIMIT = 100_000

    /** In bytes: the half of the buffer that a broadcast can have, less a little for the rest of the
     *  Intent. */
    private const val TRANSACTION_LIMIT = 500_000

    private const val PREFIX = "text_"

    /** Hub waits for an export for half a minute at the most and reads it at once. */
    private const val KEPT_MILLIS = 60_000L

    fun isTooLargeInline(text: String): Boolean = text.length > INLINE_LIMIT

    /** Whether [command] has a chance to arrive with its text inside, whatever [isTooLargeInline]
     *  says of that. Counted as a Parcel writes a string, with two bytes for each character. */
    internal fun fitsOneTransaction(command: VoxCommand): Boolean =
        command.toJson().length * 2L <= TRANSACTION_LIMIT

    /** Hands [text] to [readerPackage] through [dirName], one of the folders of [VoxStagedFile]. */
    fun stage(context: Context, dirName: String, text: String, readerPackage: String): VoxStagedFile {
        val fileName = "$PREFIX${UUID.randomUUID()}.json"
        return checkNotNull(
            VoxStagedFile.stage(context, dirName, fileName, readerPackage) { it.writeText(text); true }
        )
    }

    /**
     * Deletes the texts of earlier transfers and takes back the right to read them. One that is less
     * than a minute old may still be read, so it stays until the next call. Every app that hands
     * over texts calls this when its process starts, and ahead of each import that it sends and each
     * export or import that it answers, whatever the size of that.
     */
    fun discardLeftovers(context: Context) {
        val before = System.currentTimeMillis() - KEPT_MILLIS
        for (dirName in listOf(VoxStagedFile.EXPORT_DIR, VoxStagedFile.IMPORT_DIR)) {
            File(context.cacheDir, dirName)
                .listFiles { file -> file.name.startsWith(PREFIX) && file.lastModified() < before }
                ?.forEach { file ->
                    runCatching { VoxStagedFile.leftBehind(context, file).discard(context) }
                        .onFailure { file.delete() }
                }
        }
    }

    /** What [command] hands over, whichever way it carries it. Throws where the file cannot be
     *  read. */
    fun textOf(context: Context, command: VoxCommand): String =
        command.textUri?.let { read(context, it) } ?: command.text.orEmpty()

    /** The text at [uri], as [stage] wrote it. Throws where it cannot be read. */
    fun read(context: Context, uri: String): String =
        context.contentResolver.openInputStream(Uri.parse(uri))
            ?.use { it.readBytes().decodeToString() }
            ?: error("nothing to read at $uri")
}
