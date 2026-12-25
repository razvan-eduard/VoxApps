package com.voxapps.services

import com.google.gson.annotations.SerializedName

/**
 * How a declared service authenticates — one shape, parsed from the `auth` block of an engine, a
 * search provider or an API integration.
 *
 * `virtual_models.json`, `search_definitions.json` and `api_integrations.json` all describe
 * services that need a credential, and each has to say how it attaches and, where it goes in the
 * URL, what it is called there. An OAuth service also says how its token is obtained. As they say
 * it in one shape, one piece of code reads them all.
 *
 * [style] is a closed set the app implements ([ProbeSpec.AuthStyle]); a declaration selects among
 * them rather than describing a new one. Everything else here is data — which is why this lives
 * beside the prober rather than beside any one app's OAuth client: the fields describe the service,
 * and turning them into a client config is the consuming app's business.
 */
data class AuthDeclaration(
    /** `bearer` | `query` | `oauth2` | `none`. Where it is absent, [type] is read in its place: a
     *  schema can be served from a repository that spells the field that way. */
    val style: String? = null,
    val type: String? = null,

    /** Which OAuth flow, when [style] is `oauth2`: `pkce` | `authorization_code`.
     *
     *  Separate from [style] because they answer different questions — the family decides how the
     *  credential attaches to a request, the flow decides how it was obtained. In a declaration
     *  without it, [type] can name the flow (`oauth2_authorization_code`); one that names none is
     *  taken for PKCE. */
    val flow: String? = null,

    /** Parameter name when the credential travels in the URL: `key` for Gemini and WeatherAPI. */
    val param: String? = null,

    @SerializedName("authorize_url") val authorizeUrl: String? = null,
    @SerializedName("token_url") val tokenUrl: String? = null,
    @SerializedName("redirect_uri") val redirectUri: String? = null,
    val scopes: String? = null,

    /** The user must supply a client id before authorising. True for Spotify; most services do not
     *  ask for one, and the field exists so the screen can omit that input rather than show an empty
     *  box nobody can fill. */
    @SerializedName("requires_client_id") val requiresClientId: Boolean = false,

    /** Where the user creates the application that issues [requiresClientId] — a developer portal. */
    @SerializedName("client_id_url") val clientIdUrl: String? = null,

    /** What the file says under this name, which [setupHelpKeys] reads. Nullable because Gson
     *  writes an explicit `null` straight through a non-null type and past its default. */
    @SerializedName("setup_help_keys") private val declaredSetupHelpKeys: List<String>? = null
) {
    /** Translation keys for the setup steps, shown in order. Keys rather than sentences, so the
     *  instructions stay translated; the redirect URI to paste comes from [redirectUri] itself
     *  rather than being written out again in the dialog. */
    val setupHelpKeys: List<String> get() = declaredSetupHelpKeys.orEmpty()

    /** The declared style, falling back to the `type` spelling, then to none. */
    val effectiveStyle: String get() = (style ?: type ?: STYLE_NONE).lowercase()

    val isOAuth: Boolean get() = effectiveStyle.startsWith(STYLE_OAUTH2)

    /**
     * Translated into the closed set the prober implements.
     *
     * OAuth resolves to a bearer token, because that is what an access token is once obtained — the
     * flow that produced it is not the prober's concern.
     */
    fun probeStyle(): ProbeSpec.AuthStyle = when {
        isOAuth -> ProbeSpec.AuthStyle.Bearer
        effectiveStyle == STYLE_BEARER -> ProbeSpec.AuthStyle.Bearer
        effectiveStyle == STYLE_QUERY -> ProbeSpec.AuthStyle.Query(param ?: DEFAULT_QUERY_PARAM)
        else -> ProbeSpec.AuthStyle.None
    }

    companion object {
        const val STYLE_NONE = "none"
        const val STYLE_BEARER = "bearer"
        const val STYLE_QUERY = "query"
        const val STYLE_OAUTH2 = "oauth2"

        const val FLOW_PKCE = "pkce"
        const val FLOW_AUTHORIZATION_CODE = "authorization_code"

        /** The parameter name where a declaration gives none, as Gemini and WeatherAPI call it. */
        const val DEFAULT_QUERY_PARAM = "key"
    }
}
