package com.voxapps.commander.data.remote

import android.content.Context
import com.voxapps.identity.VoxRepo
import com.voxapps.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manages downloading the llama.cpp runtime (libllama.so). Same contract as
 * [WhisperEngineManager], which this is a structural clone of: libraries live in one
 * build-independent directory, are tied to a build by a marker beside them that holds its build
 * pin, verified against digests the APK's signature covers, and fetched from a release named for
 * that pin.
 *
 * No enable/disable pair here: the local LLM has no system-wide toggle the way Whisper does —
 * the load path (LocalLlmInterpreter) asks [needsRefresh]/[downloadLibs] when it has a model to
 * load, and nothing else fetches the libraries.
 *
 * All of that is for a build that leaves the library out of its APK. In one that packs it, nothing
 * here downloads, and a packed library that does not load has no replacement.
 */
class LlamaEngineManager(
    private val context: Context,
    private val httpClient: okhttp3.OkHttpClient = okhttp3.OkHttpClient(),
    /** Whether this build ships the library inside the APK. */
    private val bundled: Boolean = BUNDLED
) {
    companion object {
        private const val TAG = "LlamaEngineManager"

        /** A transient CDN hiccup (HTTP/2 REFUSED_STREAM) aborts one attempt; a fresh connection
         *  clears it. Bounded so a genuinely unreachable release still fails in finite time. */
        private const val MAX_DOWNLOAD_ATTEMPTS = 4
        private const val DOWNLOAD_BACKOFF_MS = 800L

        /**
         * One directory, named the same for every build; [libDir] is the only place any code
         * derives this path from, so the downloader and the loaders cannot disagree on it.
         * Contents are tied to a build by the [COMMIT_MARKER] beside them, not by the name.
         */
        private const val LIB_DIR_NAME = "llama_libs"

        /** Release tag prefix; the full tag is "$TAG_PREFIX-<build pin12>", the pin being the
         *  build fingerprint the APK recorded (submodule, JNI bridge, CMake build directory and
         *  OpenCL shim — see scripts/llama_build_pin.sh). There is no bare tag to fall back on, as
         *  whisper has for a build that recorded none. */
        private const val TAG_PREFIX = "llama-libs"

        /** Written beside the libraries, naming the build pin they were fetched for. */
        private const val COMMIT_MARKER = ".llama-commit"

        /** Both written into the APK of a `minimal` release by recordLlamaDigests; see
         *  vox-commander/build.gradle.kts. */
        private const val DIGEST_ASSET = "llama-libs.sha256"
        private const val COMMIT_ASSET = "llama-libs.commit"

        /**
         * The build's one answer for every library the app needs. It is no look for the file, which
         * would turn an APK that lacks the library into a silent download.
         */
        private val BUNDLED = NativeLibManager.bundled

        // The .so files that make up the llama engine, in load order. One file: ggml is linked in
        // statically and OpenMP is compiled out, so there is no dependency to order against.
        val LLAMA_LIBS = listOf(
            "libllama.so"
        )

        /** Where the downloaded libraries live. */
        private fun libDir(context: Context): File = File(context.filesDir, LIB_DIR_NAME)

        /**
         * The directory in which this build looks for a library that the system loader does not
         * give, or null in a build that packs the library: a file in [libDir] is then one that
         * another build of the app has downloaded for its own version of the JNI bridge. Static so
         * call sites without a manager instance — the diagnostics, the GPU probe — look where the
         * loader looks.
         */
        fun loadDir(context: Context, bundled: Boolean = BUNDLED): File? =
            if (bundled) null else libDir(context)
    }

    /**
     * The build pin of the llama runtime this build expects, or null on a build that recorded none.
     */
    private val llamaCommit: String? by lazy {
        runCatching { context.assets.open(COMMIT_ASSET).bufferedReader().use { it.readText() }.trim() }
            .getOrNull()?.takeIf { it.length >= 12 }
    }

    /** The release these libraries come from — named for the build, so it cannot serve another.
     *  Null when the build recorded no pin: with no tag to ask for, there is nothing this build
     *  can correctly download. */
    private val releaseTag: String?
        get() = llamaCommit?.let { "$TAG_PREFIX-${it.take(12)}" }

    private val libDir: File
        get() = libDir(context)

    /** What the loader gets, see [loadDir] of the companion. */
    val loadDir: File?
        get() = loadDir(context, bundled)

    /**
     * Are the libraries on disk the ones this build asks for? Same marker logic as whisper's:
     * a marker naming another build means stale; a missing marker on an install that has the
     * files is accepted (they are what it has been running).
     */
    private fun libsAreStale(): Boolean {
        val expected = llamaCommit ?: return false
        val recorded = runCatching { File(libDir, COMMIT_MARKER).readText().trim() }.getOrNull()
            ?: return false
        return recorded != expected
    }

    /**
     * True when the load path should bring the directory in line with this build before loading:
     * the commit marker names another build, or a listed file is missing or empty. Never in a build
     * that packs the libraries, which does not use the directory.
     */
    fun needsRefresh(): Boolean {
        if (bundled) return false
        if (libsAreStale()) return true
        return !LLAMA_LIBS.all { File(libDir, it).length() > 0 }
    }

    /**
     * Removes the directory in a build that packs the libraries: what a build that downloads has
     * left there takes up storage and is never loaded. Does nothing in a build that downloads.
     */
    fun removeLeftovers() {
        if (!bundled || !libDir.exists()) return
        val removed = libDir.deleteRecursively()
        Logger.log("Downloaded llama libs, unused by a build that packs its own: removed=$removed", TAG)
    }

    /**
     * Replaces the on-disk libraries outright, then refetches. For the load path's one repair
     * attempt: bytes that exist but cannot be loaded tell nothing a digest check can use. False in a
     * build that packs the libraries, where [downloadLibs] fetches nothing.
     */
    suspend fun repairLibs(): Boolean = withContext(Dispatchers.IO) {
        libDir.listFiles()?.forEach { it.delete() }
        downloadLibs()
    }

    /**
     * What each library should hash to, read from the asset the build records — inside the APK,
     * so its signature covers them. Same format as dlc-libs.sha256: "<sha256>  <name>" per line.
     */
    private fun expectedDigests(): Map<String, String> = runCatching {
        context.assets.open(DIGEST_ASSET).bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size == 2 && parts[0].length == 64) parts[1] to parts[0].lowercase() else null
            }.toMap()
        }
    }.getOrElse { emptyMap() }

    private fun sha256Of(file: File): String =
        java.security.MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    /**
     * Downloads the llama .so files to [libDir]. Same discipline as whisper's: stale set removed
     * first, present files adopted only when they hash to the recorded digest, transfers land in
     * .tmp and are renamed after verification, marker written last so it is only ever present
     * beside a complete set. A build that packs the libraries makes no request and gets false.
     */
    suspend fun downloadLibs(
        onProgress: (Float) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        if (bundled) {
            Logger.log("This build packs the llama libs — nothing is downloaded", TAG)
            return@withContext false
        }
        val tag = releaseTag
        if (tag == null) {
            Logger.log("This build recorded no llama.cpp commit — nothing correct to download", TAG)
            return@withContext false
        }
        if (libsAreStale()) {
            Logger.log("llama libs are from an earlier llama.cpp — refetching", TAG)
            libDir.listFiles()?.forEach { it.delete() }
        }
        if (!libDir.exists()) libDir.mkdirs()

        var downloadedCount = 0
        val totalFiles = LLAMA_LIBS.size
        val expected = expectedDigests()
        val baseUrl = VoxRepo.RELEASE_DOWNLOAD_BASE + tag + "/"

        for (libName in LLAMA_LIBS) {
            val targetFile = File(libDir, libName)
            val want = expected[libName]
            if (targetFile.exists()) {
                val keep = when {
                    targetFile.length() <= 0 -> false
                    want == null -> {
                        Logger.log("$libName already exists, keeping (no digest to check against)", TAG)
                        true
                    }
                    sha256Of(targetFile) == want -> {
                        Logger.log("$libName matches the recorded digest, keeping", TAG)
                        true
                    }
                    else -> false
                }
                if (keep) {
                    downloadedCount++
                    onProgress(downloadedCount.toFloat() / totalFiles)
                    continue
                }
                Logger.log("$libName on disk cannot be tied to this build — refetching", TAG)
                targetFile.delete()
            }

            val url = baseUrl + libName
            val tempFile = File(libDir, "$libName.tmp")

            // Retry with backoff. GitHub's asset CDN answers a fresh request over a new
            // connection, so a transient HTTP/2 stream reset (REFUSED_STREAM) that aborts one
            // attempt clears on the next — a single fail-fast attempt would leave the whole
            // runtime missing on one hiccup. A 404 is definitive, not transient: it stops
            // immediately rather than burning the budget. A digest mismatch is retried, since a
            // truncated transfer gives one too. Same shape as core:nativelibs' loader.
            var settled = false
            for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
                Logger.log("Downloading $libName from $url (attempt $attempt/$MAX_DOWNLOAD_ATTEMPTS)", TAG)
                try {
                    val request = okhttp3.Request.Builder().url(url).build()
                    httpClient.newCall(request).execute().use { response ->
                        if (response.code == 404) {
                            Logger.log("$libName not found at $url — not retrying", TAG)
                            return@withContext false
                        }
                        if (!response.isSuccessful) error("HTTP ${response.code}")
                        response.body?.byteStream()?.use { input ->
                            tempFile.outputStream().use { output -> input.copyTo(output) }
                        } ?: error("empty response body")
                    }

                    if (want != null) {
                        val actual = sha256Of(tempFile)
                        if (actual != want) {
                            // A truncated transfer fails this too, so it is a retryable attempt,
                            // not a hard stop.
                            tempFile.delete()
                            error("sha256 mismatch: expected $want, got $actual")
                        }
                    } else {
                        Logger.log("No recorded digest for $libName — downloaded without verification", TAG)
                    }

                    if (tempFile.length() <= 0 || !tempFile.renameTo(targetFile)) {
                        tempFile.delete()
                        error("could not finalise the download")
                    }

                    Logger.log("Downloaded $libName (${targetFile.length()} bytes)", TAG)
                    downloadedCount++
                    onProgress(downloadedCount.toFloat() / totalFiles)
                    settled = true
                    break
                } catch (e: Exception) {
                    Logger.log("Error downloading $libName (attempt $attempt): ${e.message}", TAG)
                    tempFile.delete()
                    if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                        kotlinx.coroutines.delay(DOWNLOAD_BACKOFF_MS * attempt)
                    }
                }
            }
            if (!settled) return@withContext false
        }

        // Written last, so it is only ever present beside a complete set.
        llamaCommit?.let { runCatching { File(libDir, COMMIT_MARKER).writeText(it) } }

        Logger.log("All llama libs downloaded successfully", TAG)
        true
    }
}
