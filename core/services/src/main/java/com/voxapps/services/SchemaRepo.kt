package com.voxapps.services

import com.voxapps.identity.VoxRepo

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
}
