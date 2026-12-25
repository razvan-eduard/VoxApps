package com.voxapps.services

import android.content.Context
import com.google.gson.Gson
import com.voxapps.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * A schema that ships with the app and can be replaced by the repository it is served from.
 *
 * Every registry needs the same thing — read the bundled copy, fetch the repository's, and decide
 * between them — so it is written once, here. A registry supplies what differs: the file name, the
 * type to parse into, what counts as [usable], the tag to log under, and what to rebuild when a
 * copy is adopted.
 *
 * ### Which copy wins
 *
 *  - **`filesDir`** — what the repository served. While a usable copy is there it *is* the schema,
 *    and a check compares against it rather than against the build: the repository is the source of
 *    truth while it is in use.
 *  - **assets** — what shipped in this APK. The floor: used before the first successful fetch, when
 *    the saved copy cannot be used, and once the user turns the repository off, which deletes the
 *    saved copies.
 *
 * Nothing here reads `schema_version`: a number cannot tell whether a copy is right for this build
 * — only which was written later — and comparing it would silently override what the user chose.
 * What the app owes them instead is that the choice is theirs, visible, and undoable:
 * [resetToBundled] deletes the accepted copy and the bundled one applies again. The field is in the
 * files as documentation for whoever edits them.
 *
 * ### What a refresh actually is
 *
 * [refresh] compares the repository's bytes **by hash** with the copy in force and with the saved
 * one, so an unchanged file costs nothing beyond the download: no write, and no rebuild of whatever
 * a registry derives. The two differ where a copy could not be saved, or where the saved one cannot
 * be used, and then the served one is taken up anew.
 * Only a real change is adopted, and only if it parses, survives [usable], is not refused by
 * [SchemaSignature] and can be taken by [onLoaded]. What [usable] refuses, an empty catalogue for
 * most registries, counts as a broken download and not as a deliberate emptying.
 *
 * Gson writes an explicit `null` straight through a non-null Kotlin type, so both [usable] and
 * [onLoaded] can throw on what a file says. A throw refuses the copy, whether it was just fetched or
 * is the saved one, and the app goes on with the one that applied before or with the bundled one.
 */
class RemoteSchema<T : Any>(
    /** The file's name in the shipped folder — also how a screen names it to the user. */
    val fileName: String,
    private val type: Class<T>,
    private val usable: (T) -> Boolean,
    private val tag: String,
    /** Which folder in the repository serves this file. Defaults to the app's own — pass
     *  [SchemaRepo.SHARED] for a schema more than one app reads. */
    private val folder: String? = null,
    /** Called whenever a schema is adopted, so a registry can rebuild what it derives from it. */
    private val onLoaded: (T) -> Unit = {}
) {
    /** Where the schema in [value] came from — for a screen that shows the user what they are on. */
    enum class Source {
        /** What the app shipped with. */
        BUNDLED,

        /** Fetched, and covered by a manifest signed with the key this build embeds. A saved copy
         *  without a mark beside it counts as this. */
        ACCEPTED,

        /** Fetched from a repository this build's key cannot vouch for — a fork the user chose.
         *  A file beside the saved copy marks it, so a launch loads it as this again. */
        UNVERIFIED
    }

    /** What a [refresh] did, so a caller can say so rather than guess. */
    sealed interface Refreshed {
        /** The repository's copy differed and is now in force. */
        data object Updated : Refreshed
        /** The repository has the same bytes that are in force and saved. */
        data object Unchanged : Refreshed
        /** The repository could not be read — offline, wrong URL, moved file. */
        data class Unreachable(val reason: String) : Refreshed
        /** It was read and refused: not parseable, empty enough to be a broken download, or holding
         *  something that the app cannot take, such as a null where a value has to stand. */
        data object Rejected : Refreshed
        /** It parsed, but no valid signature covers it and it came from the default repository. */
        data object Unsigned : Refreshed
    }

    init {
        SchemaCatalog.register(this)
    }

    private val gson = Gson()

    /** Assigned on Main in [init], read on Dispatchers.IO throughout [refresh]. */
    @Volatile private var appContext: Context? = null

    /** Written from Main ([init]) and IO ([refresh]); read from every thread that uses it. */
    @Volatile var value: T? = null
        private set

    @Volatile var source: Source = Source.BUNDLED
        private set

    /** The hash of the text that [value] was read from. */
    @Volatile private var hashInForce: String? = null

    val isLoaded: Boolean get() = value != null

    /** Whether an app has claimed this schema by initialising it — see [SchemaCatalog]. */
    val isInitialised: Boolean get() = appContext != null

    /** When the saved copy was written, or null when there is none. */
    val acceptedAt: Long?
        get() = savedFile()?.takeIf { it.exists() }?.lastModified()

    /** Loads the accepted copy if there is a usable one, otherwise the bundled one. No network, no
     *  waiting. */
    fun init(context: Context) {
        appContext = context.applicationContext
        // Hooked here rather than asking every app to remember a second init call: any app that has
        // a schema at all initialises one, and the signature store needs the same Context. Cheap and
        // idempotent, so being called once per schema costs nothing.
        SchemaSignature.init(context)
        loadLocal()
    }

    /**
     * Fetches the repository's copy and adopts it if it differs, is usable and is not refused for
     * want of a valid signature. [manifest] is what [SchemaSignature.fetchManifest] found at the
     * same address.
     *
     * The caller decides when this happens — a toggle the user left on, or a button they pressed.
     * Nothing here decides on its own that the repository knows better.
     *
     * [commit] runs the step that changes what is in force and what is saved, and answers null
     * where the check that this belongs to has ended meanwhile; nothing changes then, and null is
     * the answer here too. See [SchemaCatalog.refreshAll].
     */
    internal suspend fun refresh(
        baseUrl: String,
        manifest: Map<String, String>,
        commit: (() -> Refreshed) -> Refreshed?
    ): Refreshed? = withContext(Dispatchers.IO) {
        // Resolved per call rather than captured at construction: a registry is an object, so it may
        // be built before the Application has said which app this is.
        val path = "${folder ?: SchemaRepo.appFolder}/$fileName"
        val url = SchemaRepo.fileUrl(baseUrl, path)
        Logger.log("Checking $fileName at $url", tag)

        val text = try {
            SchemaRepo.read(url)
        } catch (e: Exception) {
            Logger.log("Could not read $fileName: ${e.message}", tag)
            return@withContext Refreshed.Unreachable(e.message ?: "unreachable")
        }

        val served = when (SchemaSignature.verdictFor(path, text, SchemaSignature.isDefaultRepo(baseUrl), manifest)) {
            SchemaSignature.Verdict.SIGNED -> Source.ACCEPTED
            SchemaSignature.Verdict.UNVERIFIED_FORK -> Source.UNVERIFIED
            SchemaSignature.Verdict.FAILED -> null
        }

        val servedHash = hash(text)
        if (servedHash == hashInForce && servedHash == savedHash()) {
            Logger.log("$fileName is unchanged", tag)
            return@withContext commit {
                // The same bytes can come from another repository now, or be covered by a manifest
                // that could not be read before, so what the copy in force counts as goes by this
                // check. A check that vouches for nothing changes nothing.
                if (served != null) {
                    runCatching { mark(served) }
                    source = served
                }
                Refreshed.Unchanged
            }
        }

        val schema = parse(text)
        if (schema == null || !isUsable(schema)) {
            Logger.log("Refusing $fileName: it did not parse, or arrived empty", tag)
            return@withContext Refreshed.Rejected
        }

        // Parsing proves the bytes are well-formed, not that they are the maintainer's. These files
        // decide engine endpoints and the NLU prompt, and they are adopted unattended at launch, so
        // a change from the default repository has to be covered by the signed manifest before it
        // takes effect. A fork cannot sign with the embedded key, so it is accepted and marked
        // unverified rather than refused — following your own repository is a feature.
        if (served == null) {
            Logger.log("Refusing $fileName: no valid signature covers it", tag)
            return@withContext Refreshed.Unsigned
        }

        commit {
            // Saved only once it is in force: a copy that the registry cannot take must not be what
            // the next launch starts from.
            if (adopt(schema, servedHash, served)) {
                write(text, served)
                Refreshed.Updated
            } else {
                Refreshed.Rejected
            }
        }
    }

    /**
     * Throws away the accepted copy and returns to what shipped in the app.
     *
     * The way back from a repository that served something broken — or that the user simply wants to
     * stop following. Nothing else deletes this file.
     */
    fun resetToBundled(): Boolean {
        val deleted = savedFile()?.takeIf { it.exists() }?.delete() ?: false
        unverifiedMark()?.delete()
        loadLocal()
        if (deleted) Logger.log("Reset $fileName to the bundled copy", tag)
        return deleted
    }

    private fun loadLocal() {
        val saved = savedFile()?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }
        val fromSaved = parse(saved)
        val savedAs = if (unverifiedMark()?.exists() == true) Source.UNVERIFIED else Source.ACCEPTED
        if (saved != null && fromSaved != null && isUsable(fromSaved) && adopt(fromSaved, hash(saved), savedAs)) return
        if (saved != null) Logger.log("The accepted $fileName is unusable — falling back to the bundled copy", tag)

        val shipped = assetText()
        val bundled = parse(shipped)
        if (shipped == null || bundled == null || !isUsable(bundled) || !adopt(bundled, hash(shipped), Source.BUNDLED)) {
            Logger.log("Bundled $fileName is missing or unusable", tag)
        }
    }

    private fun isUsable(schema: T): Boolean = runCatching { usable(schema) }.getOrDefault(false)

    /**
     * Puts [schema], read from the text of [hash], in force, or answers false where [onLoaded] throws
     * on it. What applied before applies again then, and the registry rebuilds from that: the throw
     * may have come halfway.
     */
    private fun adopt(schema: T, hash: String, from: Source): Boolean {
        val valueBefore = value
        val hashBefore = hashInForce
        val sourceBefore = source
        value = schema
        hashInForce = hash
        source = from
        return try {
            onLoaded(schema)
            Logger.log("Loaded $fileName (${from.name.lowercase()})", tag)
            true
        } catch (e: Exception) {
            Logger.log("Refusing $fileName: the app cannot take what it says: ${e.message}", tag)
            value = valueBefore
            hashInForce = hashBefore
            source = sourceBefore
            valueBefore?.let { runCatching { onLoaded(it) } }
            false
        }
    }

    /**
     * The hash of the copy we hold from the repository, or null when we hold none.
     *
     * Deliberately *not* falling back to the bundled copy. The repository is the source of truth
     * while it is in use, so "have we got this already?" is a question about what was downloaded.
     * Compared against assets, a repository that happens to match the build would count as
     * unchanged: nothing would be saved, and the schema would go on calling itself bundled, which
     * is a different claim.
     */
    private fun savedHash(): String? =
        savedFile()?.takeIf { it.exists() }?.let { runCatching { it.readText() }.getOrNull() }?.let(::hash)

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun savedFile(): File? = appContext?.let { File(it.filesDir, fileName) }

    /** An empty file that stands beside the saved copy while that copy is [Source.UNVERIFIED]. */
    private fun unverifiedMark(): File? = savedFile()?.let { File("${it.path}.unverified") }

    private fun mark(from: Source) {
        val mark = unverifiedMark() ?: return
        if (from == Source.UNVERIFIED) mark.createNewFile() else mark.delete()
    }

    private fun parse(text: String?): T? =
        text?.let { runCatching { gson.fromJson(it, type) }.getOrNull() }

    private fun assetText(): String? {
        val ctx = appContext ?: return null
        return runCatching {
            ctx.assets.open("${SchemaRepo.ASSET_FOLDER}/$fileName").use { it.readBytes().decodeToString() }
        }.onFailure {
            Logger.log("Failed to read $fileName from assets: ${it.message}", tag)
        }.getOrNull()
    }

    /**
     * Saves [text] for the next launch, under a name of its own that is then given to the saved
     * copy: a write that fails or is cut short leaves the old copy whole.
     *
     * The mark of an unverified copy is set ahead of the copy and taken away after it, so whatever
     * interrupts this never leaves an unverified copy that counts as signed.
     */
    private fun write(text: String, from: Source) {
        val file = savedFile() ?: return
        val temporary = File("${file.path}.tmp")
        runCatching {
            temporary.writeText(text)
            if (from == Source.UNVERIFIED) mark(from)
            if (!temporary.renameTo(file)) error("the new copy could not take the place of the old one")
            mark(from)
        }.onFailure {
            temporary.delete()
            Logger.log("Failed to save $fileName: ${it.message}", tag)
        }
    }
}
