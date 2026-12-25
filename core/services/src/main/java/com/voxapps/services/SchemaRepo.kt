package com.voxapps.services

import com.voxapps.identity.VoxRepo
import java.net.URL

/**
 * Where the shipped schemas live, in the repository and in the APK.
 *
 * One place because the apps share the arrangement, not the files: each app reads its own folder,
 * and the folder is the list — dropping a JSON into it ships it, with no file name written anywhere
 * in a build script or in code.
 */
object SchemaRepo {

    /** The repository serving the schemas when nothing else is configured. */
    const val DEFAULT_BASE_URL = VoxRepo.URL

    /**
     * The addresses that this repository answers on. GitHub redirects the second to the first,
     * including raw content.
     *
     * Both count because the URL is *persisted per install*: an install that saved the second one
     * is following the same repository, and must not be treated as somebody's fork. See
     * [SchemaSignature.isDefaultRepo] — the difference decides whether a schema needs a valid
     * signature or is accepted without one.
     *
     * The redirect is also why this is worth pinning down: it ends when a new repository takes the
     * second name, and an install that saved it then asks that one. As this list holds the address,
     * a changed schema from there is refused for want of a valid signature; as the address of a
     * fork it would be adopted.
     */
    val KNOWN_BASE_URLS = listOf(
        DEFAULT_BASE_URL,
        VoxRepo.LEGACY_URL
    )

    /** The folder at the repository root holding every app's schemas. */
    const val FOLDER = "remote-schemas"

    /** Where the copies land inside an APK. Flat, because names are unique across the folders. */
    const val ASSET_FOLDER = "schemas"

    /** For a schema more than one app reads. The folder holds none, and no app's build copies it
     *  into the APK: a schema here would be signed like the others and reach an app by a fetch
     *  alone. */
    const val SHARED = "shared"

    /**
     * Which folder this app's schemas come from — `commander`, `expenses`, and so on.
     *
     * Set once by the Application before any registry starts, so a schema need not repeat it and a
     * second app cannot accidentally fetch the first one's files.
     */
    @Volatile
    var appFolder: String = ""

    /** The branch of a GitHub repository whose address names none. */
    private const val DEFAULT_BRANCH = "main"

    private const val GITHUB_HOST = "github.com"
    private const val GITHUB_RAW_HOST = "raw.githubusercontent.com"

    /** Stands at the end of the address that GitHub offers for a clone. */
    private const val GIT_SUFFIX = ".git"

    /** How long a connection may take to open, and how long it may stay silent after that. */
    private const val READ_TIMEOUT_MS = 10_000

    /** The address of a repository, taken apart. */
    internal data class Address(
        /** What stands ahead of [FOLDER] in the address of a file, with the case that was typed. */
        val root: String,
        /** Which repository it is, the same for every spelling of its address: `github.com/owner/name`
         *  for one on GitHub and otherwise host and path, in lower case. */
        val identity: String
    )

    /**
     * [baseUrl] taken apart, for everything that has to know where a repository serves its files or
     * which repository it is.
     *
     * An address on `github.com` is a page, which is HTML and would parse as nothing, so the files
     * are read from the raw host. A branch may be named there with `@`:
     * `https://github.com/you/your-fork@develop`. The first `@` divides the two, since the name of a
     * repository cannot hold one and that of a branch can. Without it `main` is assumed — so for a
     * fork that has no `main` the request ends in a 404 and the copy in force stays, and a fork is
     * the whole point of pointing this elsewhere. Any other address is taken as it stands, with
     * whatever `@` it holds, that on the raw host included, which names its branch in the path.
     *
     * GitHub tells neither owners nor names apart by their case, and it serves one repository on both
     * hosts. So all of these spellings have one identity: a repository that has to sign its files
     * has to under each of them, see [SchemaSignature.isDefaultRepo].
     */
    internal fun addressOf(baseUrl: String): Address {
        val typed = baseUrl.trim().trimEnd('/')
        val authority = typed.substringAfter("://", "").substringBefore('/')
        val path = typed.substringAfter("://", "").substringAfter('/', "")
        // Without a login ahead of it or a port behind it.
        val host = authority.substringAfterLast('@').substringBefore(':').lowercase()

        val repository = path.substringBefore('@').split('/').filter { it.isNotEmpty() }
        val identityOnGitHub = (listOf(GITHUB_HOST) + repository.take(2))
            .joinToString("/").lowercase().removeSuffix(GIT_SUFFIX)
        return when (host) {
            GITHUB_HOST -> {
                val page = repository.joinToString("/").removeSuffix(GIT_SUFFIX)
                val branch = path.substringAfter('@', "").trim('/').ifBlank { DEFAULT_BRANCH }
                Address("${typed.substringBefore("://")}://$GITHUB_RAW_HOST/$page/$branch", identityOnGitHub)
            }
            GITHUB_RAW_HOST -> Address(typed, identityOnGitHub)
            else -> Address(typed, typed.substringAfter("://").lowercase())
        }
    }

    /**
     * The address of [path], a file under [FOLDER], in the repository at [baseUrl].
     *
     * The timestamp defeats CDN caching, which otherwise serves the previous file for as long as it
     * feels like.
     */
    fun fileUrl(baseUrl: String, path: String): String =
        "${addressOf(baseUrl).root}/$FOLDER/$path?t=${System.currentTimeMillis()}"

    /**
     * The text at [url].
     *
     * [timeoutMs] bounds both the opening of the connection and each silence after that. Android
     * sets no bound of its own, so without one a server that accepts and never answers would hold
     * the check for good.
     */
    internal fun read(url: String, timeoutMs: Int = READ_TIMEOUT_MS): String =
        URL(url).openConnection().run {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            getInputStream().use { it.readBytes().decodeToString() }
        }
}
