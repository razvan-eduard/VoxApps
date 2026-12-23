package com.voxapps.identity

/**
 * The repository this build belongs to — written once, for all code of the apps that has to name it.
 *
 * A second copy of the address can name the repository differently and work all the same, because
 * GitHub redirects a renamed repository. That is not a thing to depend on — the redirect lapses the
 * moment somebody claims the other name, and then one download breaks while every other one
 * carries on, which is the hardest kind of failure to reason about.
 *
 * Renaming the repository, or forking the family somewhere else, changes this file and the JSON
 * that writes the address out in full, in download URLs and user agents: Commander's schemas in
 * remote-schemas/, which every build copies over the ones in its assets, and Vision's
 * ocr_models.json.
 */
object VoxRepo {

    const val OWNER = "razvan-eduard"

    const val NAME = "VoxApps"

    /** The repository itself — the default the schema settings show, among other things. */
    const val URL = "https://github.com/$OWNER/$NAME"

    /** Prefix for a release asset; a tag and a file name complete it. See [releaseAsset]. */
    const val RELEASE_DOWNLOAD_BASE = "$URL/releases/download/"

    /**
     * The other address of this repository, which GitHub redirects to [URL]. An install that has it
     * saved as its schema source is following the same repository — so it is recognised, never used
     * to build a new URL.
     */
    const val LEGACY_URL = "https://github.com/$OWNER/VoxCommander"

    /**
     * What this project calls itself to a third-party API that asks who is calling.
     *
     * Carries a reachable contact, which is what the policies that ask for one (OpenStreetMap's
     * Nominatim, Wikimedia's API) actually want — a way to reach whoever is making the requests.
     */
    const val USER_AGENT = "$NAME/1.0 (Android; $URL)"

    /** Full URL of one asset on one release, e.g. `releaseAsset("whisper-libs", "libwhisper.so")`. */
    fun releaseAsset(tag: String, fileName: String): String = "$RELEASE_DOWNLOAD_BASE$tag/$fileName"
}
