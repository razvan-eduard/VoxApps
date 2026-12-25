import java.io.File
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Stages the `minimal`-mode DLC libraries and records what they hash to.
 *
 * Two outputs, from one selection, on purpose. The staged `.so` files are uploaded as release
 * assets; the digests are written into the APK's assets so the running app knows what bytes to
 * expect back when it downloads them. Computing them separately would let the published library and
 * the recorded digest come from different files, which is worse than recording nothing.
 *
 * In `minimal` these libraries never reach merged_native_libs — they are excluded before it — so both
 * come from the place AGP would package them from, which the applying module names.
 */
abstract class StageDlcLibs : DefaultTask() {

    /** The directories that hold the libraries, at any depth under an `arm64-v8a` directory. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val jniDirs: ConfigurableFileCollection

    /** The libraries to publish. Their order is free: NativeLibs looks a digest up by file name. */
    @get:Input
    abstract val libs: ListProperty<String>

    /**
     * lib name → a fragment of the artifact it must come from. Two artifacts can provide the same
     * file name and they are not interchangeable; the choice is never left to directory order.
     */
    @get:Input
    abstract val preferredArtifact: MapProperty<String, String>

    /** The rest of the error `No <lib> …`: where the library was looked for and what to do. */
    @get:Input
    abstract val ifMissing: Property<String>

    /** Uploaded as release assets. */
    @get:OutputDirectory
    abstract val stagingDir: DirectoryProperty

    /** Packaged into the APK, so the digests are covered by its signature. */
    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val available = jniDirs.files.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.path.contains("arm64-v8a") }.toList()
        }
        val staging = stagingDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val assets = assetsDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val digests = StringBuilder()

        for (lib in libs.get()) {
            var candidates = available.filter { it.name == lib }
            preferredArtifact.get()[lib]?.let { marker ->
                candidates = candidates.filter { it.path.contains(marker) }
            }
            val source = when {
                candidates.isEmpty() -> throw GradleException("No $lib ${ifMissing.get()}")
                candidates.size > 1 ->
                    throw GradleException(
                        "$lib is provided by ${candidates.size} artifacts and no rule says which to publish:\n" +
                            candidates.joinToString("\n") { "  $it" }
                    )
                else -> candidates.single()
            }
            source.copyTo(File(staging, lib), overwrite = true)

            val digest = MessageDigest.getInstance("SHA-256")
            source.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            digests.append(hex).append("  ").append(lib).append('\n')

            // The path names the artifact: which dependency a lib came from is the fact worth having
            // in the log when two of them provide the same file name.
            logger.lifecycle("staged $lib (${source.length() / 1024}k, ${hex.take(12)}…) from $source")
        }
        File(assets, "dlc-libs.sha256").writeText(digests.toString())
    }
}
