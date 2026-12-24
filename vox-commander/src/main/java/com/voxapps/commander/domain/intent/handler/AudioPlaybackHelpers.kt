package com.voxapps.commander.domain.intent.handler

import android.content.Context
import com.voxapps.commander.domain.intent.registry.ApiIntegration
import com.voxapps.commander.domain.intent.registry.ApiIntegrationRegistry
import com.voxapps.commander.service.DeclarativeApiExecutor
import com.voxapps.commander.service.OAuth2Manager
import com.voxapps.commander.service.OAuthConfig
import com.voxapps.commander.service.SpotifyRemoteManager
import com.voxapps.logging.Logger
import com.voxapps.commander.domain.service.toOAuthConfig

/**
 * Playback helpers of [AudioIntentHandler]'s search-based `play` fallback chain, shared with
 * [GenericLaunchHandler]. [pipedPlayDirect] is the YouTube/Piped search-and-play path.
 * [tryApiIntegrationPlaySearch] goes through the generic declarative API engine
 * ([ApiIntegrationRegistry] + [DeclarativeApiExecutor] + [OAuth2Manager]), so a service with an
 * `api_integrations.json` entry needs no playback code of its own, apart from its client id
 * (see [clientIdFor]).
 */
object AudioPlaybackHelpers {

    private const val TAG = "AudioPlaybackHelpers"

    /**
     * Tries to search-and-play [query] via [pkg]'s declarative API integration (if one is loaded
     * and authorized). [mediaType] ("track"/"album"/"artist", from [com.voxapps.commander.domain.intent.model.NluIntent.mediaType])
     * selects the `play_track`/`play_album`/`play_artist` capability slot; falls back to
     * `play_track` if the service has no dedicated slot for the requested media type (a partial
     * match beats failing outright). Returns false — falling through to the generic chain — for
     * any app without a matching, authorized integration or with neither slot defined.
     */
    fun tryApiIntegrationPlaySearch(context: Context, pkg: String, query: String, mediaType: String? = null, waitMs: Long = 0): Boolean {
        val integration = ApiIntegrationRegistry.forPackage(pkg) ?: return false
        val auth = integration.auth ?: return false
        val capabilityName = "play_${mediaType ?: "track"}".takeIf { integration.capabilities.containsKey(it) }
            ?: "play_track".takeIf { integration.capabilities.containsKey(it) }
            ?: return false
        if (!OAuth2Manager.isAuthorized(integration.id)) return false

        val clientId = clientIdFor(integration.id) ?: return false
        val config = auth.toOAuthConfig(integration.id) ?: return false
        val token = OAuth2Manager.getValidAccessToken(config, clientId) ?: run {
            Logger.log("${integration.id}: no valid access token", TAG)
            return false
        }

        if (waitMs > 0) {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                // Logged, not swallowed: the sleep below exists to give this activity time to
                // come to the foreground, and the declarative API call after it assumes that
                // happened. If the launch was blocked (background-activity-launch restrictions,
                // the package disabled mid-flight), the request still goes out against an app that
                // never came up — so the failure has to be visible when diagnosing why.
                try {
                    context.startActivity(launchIntent)
                } catch (e: Exception) {
                    Logger.log("${integration.id}: could not foreground $pkg before the API call: ${e.message}", TAG)
                }
                Thread.sleep(waitMs)
            }
        }

        val result = DeclarativeApiExecutor.run(integration, capabilityName, token, query)
        if (result != null) {
            Logger.log("playSearch via ${integration.id}.$capabilityName declarative API succeeded", TAG)
            return true
        }
        Logger.log("${integration.id}.$capabilityName declarative API failed, falling back to intent", TAG)
        return false
    }

    private fun clientIdFor(serviceId: String): String? = when (serviceId) {
        // Each OAuth service needs a line here: the client id that the integrations screen stores
        // for it (SettingsRepository.setServiceClientId) is not looked up. For a service without a
        // line tryApiIntegrationPlaySearch returns false, and the generic chain plays the query.
        "spotify" -> SpotifyRemoteManager.getClientId()
        else -> null
    }


    fun pipedPlayDirect(context: Context, pkg: String?, query: String): Boolean {
        return try {
            kotlinx.coroutines.runBlocking {
                PipedSearchHelper.searchAndPlay(context, query, pkg)
            }
        } catch (e: Exception) {
            Logger.log("Piped play direct failed: ${e.message}", TAG)
            false
        }
    }
}
