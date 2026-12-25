package com.voxapps.commander.domain.intent.registry

import android.content.Context
import com.google.gson.annotations.SerializedName
import com.voxapps.commander.data.preferences.SettingsRepository
import com.voxapps.services.RemoteSchema

/**
 * Declarative external-app-API integration schema. One entry describes a service to the generic
 * engines this data feeds — see [com.voxapps.commander.service.OAuth2Manager] and
 * [com.voxapps.commander.service.DeclarativeApiExecutor] — so a service needs no OAuth manager,
 * REST client or playback orchestrator of its own.
 *
 * Every service fills in only the capability slots it actually supports; an absent slot means
 * "no override, fall back to the generic mechanism" (MEDIA_PLAY_FROM_SEARCH / NewPipe /
 * intents.json / MediaSessionListenerService) — mirrors
 * [com.voxapps.commander.domain.engine.ITtsEngine]'s "fixed interface, silent no-op for unsupported
 * parts" pattern.
 */
data class ApiIntegrationsSchema(
    @SerializedName("schema_version") val schemaVersion: Int = 1,
    val integrations: List<ApiIntegration> = emptyList()
)

data class ApiIntegration(
    val id: String = "",
    val label: String = "",
    @SerializedName("package_name") val packageName: String = "",
    val auth: com.voxapps.services.AuthDeclaration? = null,
    /** Where the service lives. A copy of this file from a repository may spell the key `base_url`,
     *  which [legacyBaseUrl] reads; [serviceUrl] takes either. */
    val endpoint: String? = null,
    @SerializedName("base_url") val legacyBaseUrl: String? = null,
    /** Path that proves the credential still works — `me` for Spotify. Relative to [endpoint]; one
     *  with a leading `/` is taken from the root of the host. */
    @SerializedName("probe_url") val probeUrl: String? = null,

    /** Which of the icons the app carries represents this service, and the colour it is known by.
     *  A closed set, chosen the same way an auth style is: a declaration selects among what the app
     *  has compiled, it does not ship an image. Without them a card is a generic link on a themed
     *  circle. */
    val icon: String? = null,
    @SerializedName("accent_color") val accentColor: String? = null,
    /** What the file says under this name, which [capabilities] reads. Nullable because Gson writes
     *  an explicit `null` straight through a non-null type and past its default. */
    @SerializedName("capabilities") private val declaredCapabilities: Map<String, CapabilitySlot>? = null
) {
    val capabilities: Map<String, CapabilitySlot> get() = declaredCapabilities.orEmpty()

    /** The endpoint under either spelling. */
    val serviceUrl: String get() = (endpoint ?: legacyBaseUrl).orEmpty()
}

data class CapabilitySlot(
    val type: String = "", // api_call | api_sequence | deep_link
    val method: String? = null,
    val path: String? = null,
    val body: String? = null,
    @SerializedName("response_path") val responsePath: String? = null,
    @SerializedName("uri_template") val uriTemplate: String? = null,
    val steps: List<SequenceStep>? = null,
    // Extra named extractions from the same response, alongside the primary response_path — e.g.
    // search_track's primary result is the track URI, but play_track's queueing step also needs
    // that track's artist id from the SAME search response, without a second HTTP call.
    val extract: Map<String, String>? = null
)

/**
 * One step of an `api_sequence` slot. Either a `capability` reference (invoke another slot and
 * store its result) or a `type`-dispatched step (`api_call` / `device_select` / `queue_array`).
 *
 * `optional`/`group`/`retry`/`delay_before_ms` exist specifically to let a purely declarative
 * sequence retry a step, wait before one and fall back to another. `api_call` steps sharing the
 * same `group` are tried in order as alternatives — the first to succeed satisfies the whole group
 * (later members are skipped, but the sequence continues to steps *after* the group); the group
 * only aborts the sequence if its LAST member fails and isn't `optional`. E.g. Spotify's
 * device-transfer dance ignores the transfer call's own result (`optional: true`), then tries
 * play-on-device (with a retry) and play-without-a-device as two `group: "play"` alternatives —
 * whichever succeeds lets the sequence continue on to queue a few more tracks afterward.
 *
 * `queue_array` fields (`from`/`uriField`/`limit`/`skip`/`queuePath`) implement "queue a few more
 * items from an array a prior step fetched" — e.g. play_track queueing an artist's other top
 * tracks after the requested one starts playing. Spotify's Recommendations endpoint would fit
 * better, but it is deprecated and unavailable to new apps.
 */
data class SequenceStep(
    val capability: String? = null,
    val type: String? = null, // api_call | device_select | queue_array
    val method: String? = null,
    val path: String? = null,
    val body: String? = null,
    @SerializedName("response_path") val responsePath: String? = null,
    val from: String? = null,
    val prefer: List<PreferRule>? = null,
    @SerializedName("id_field") val idField: String? = null,
    val `as`: String? = null,
    val optional: Boolean = false,
    val group: String? = null,
    @SerializedName("delay_before_ms") val delayBeforeMs: Long = 0,
    val retry: RetryDef? = null,
    // queue_array only:
    @SerializedName("uri_field") val uriField: String? = null,
    val limit: Int = 0,
    val skip: String? = null,
    @SerializedName("queue_path") val queuePath: String? = null
)

data class RetryDef(val times: Int = 0, @SerializedName("delay_ms") val delayMs: Long = 0)

data class PreferRule(val field: String = "", val equals: Any? = null)

/**
 * Serves the integrations of `api_integrations.json`, as [IntentCatalog] serves `intents.json`: the
 * copy in assets ships with the app, and one fetched from the schema repository takes its place
 * (see [RemoteSchema]).
 */
object ApiIntegrationRegistry {

    private const val TAG = "ApiIntegrationRegistry"

    /**
     * A [RemoteSchema], like those of the engines, the search providers and the media backends,
     * because the contents change without the app changing: an authorize URL moves, a scope is
     * added, a service starts requiring a client id. Read from assets alone, each of those would
     * take an app release.
     */
    private val schema = RemoteSchema(
        fileName = "api_integrations.json",
        type = ApiIntegrationsSchema::class.java,
        usable = { it.integrations.isNotEmpty() },
        tag = TAG
    )

    fun init(context: Context) = schema.init(context)


    private val cached: List<ApiIntegration> get() = schema.value?.integrations ?: emptyList()

    fun forPackage(packageName: String): ApiIntegration? = cached.firstOrNull { it.packageName == packageName }

    /**
     * Every declared integration. The integrations screen draws a card for each that declares an
     * `auth`, so such an entry in `api_integrations.json` shows up there without code. A screen
     * that asked for one by package name ([forPackage]) would show only the services it names.
     */
    fun all(): List<ApiIntegration> = cached

    fun byId(serviceId: String): ApiIntegration? = cached.firstOrNull { it.id == serviceId }
}
