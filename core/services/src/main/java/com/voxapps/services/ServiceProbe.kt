package com.voxapps.services

import com.voxapps.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Asks a [ProbeSpec] whether its service answers — the one implementation, for every family.
 *
 * The answer comes from the service: that a key or a token sits in local storage does not say
 * whether it is accepted.
 *
 * Deliberately separate from loading a cloud engine. That happens at startup and on every switch,
 * so it must not make a request: a real call there costs money, can rate-limit the user, and tells
 * a third party the app launched. Of a credential it learns only that one is *present*, which
 * cannot tell a valid key from a mistyped one. This closes that gap at the moment it is worth a
 * request — when a screen shows the service.
 */
object ServiceProbe {

    private const val TAG = "ServiceProbe"

    private val client by lazy { OkHttpClient() }

    /** The deadline of a probe when the caller names none. Callers that own a configured timeout
     *  pass it instead. It ends the wait for the answer, whatever the request is doing — see
     *  [bounded]. */
    const val DEFAULT_TIMEOUT_SECONDS = 15

    /**
     * Awaits a network that can actually carry the request, when the app provides a way to ask.
     *
     * A probe fires when its card composes, which on a fresh launch races the network stack — the
     * request goes out before the system has validated a route, fails on the phone rather than the
     * service, and the card can blame the endpoint. This module cannot observe connectivity itself
     * (that is app-side machinery), so the app installs the wait once at startup and every probe
     * gets it. Null — an app that never sets it — means a probe goes out at once.
     */
    @Volatile
    var awaitNetwork: (suspend () -> Unit)? = null

    /**
     * Cap on that wait. A phone that is genuinely offline must still produce a verdict rather than
     * a spinner: after this, the probe proceeds and fails, which [detailed] reports as offline.
     */
    private const val NETWORK_WAIT_MS = 3000L

    private suspend fun networkReady() {
        awaitNetwork?.let { withTimeoutOrNull(NETWORK_WAIT_MS) { it() } }
    }

    /** What a probe found: whether it answered, and — for HTTP — with what. */
    data class Outcome(val ok: Boolean, val code: Int? = null, val offline: Boolean = false) {
        /** The one status worth acting on: a credential the service will not accept. An OAuth token
         *  that has merely expired can often be refreshed, which is a different thing from a wrong
         *  key and needs to be told apart from "the network is down". */
        val rejected: Boolean get() = code == 401 || code == 403
    }

    /**
     * How long to wait before the one retry of a request that did not leave the phone.
     *
     * A probe runs when its card appears, which on a fresh launch can be right after the process
     * started — before Wi-Fi has associated or DNS is answering. The request then fails on the
     * phone, not on the service, and without a retry the card would report on something it never
     * reached. One short retry covers the gap; a second would be a reconnection strategy, which is
     * not this object's job.
     */
    private const val OFFLINE_RETRY_DELAY_MS = 1500L

    /**
     * Requests [spec]'s URL and reports whether it answered.
     *
     * [timeoutSeconds] is the same budget the caller's other outbound calls obey, where it has one.
     * It bounds the request as a whole, and the connection is closed with it; an endpoint that is
     * silent, or that answers in slow pieces, has failed once it is over.
     *
     * Note what a declaration can do here: the credential is sent to whatever host the schema
     * names, and these schemas can be served from a user-configured repository. The host is logged
     * on every probe for exactly that reason.
     */
    suspend fun run(spec: ProbeSpec, timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS): Boolean =
        detailed(spec, timeoutSeconds).ok

    /** As [run], but reporting the status so a caller can tell a rejected credential from a failure. */
    suspend fun detailed(spec: ProbeSpec, timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS): Outcome {
        if (spec.missingCredential) {
            // No point spending a request to be told what is already known.
            Logger.log("${spec.id} needs a credential and has none — not probing", TAG)
            return Outcome(ok = false)
        }

        val request = buildRequest(spec) ?: run {
            Logger.log("${spec.id} declares an unusable probe URL: ${spec.url}", TAG)
            return Outcome(ok = false)
        }

        Logger.log("Probing ${spec.id} at ${request.url.host}", TAG)
        networkReady()

        var code: Int? = null
        var offline = false
        val call: suspend () -> Boolean = {
            // The silence that the client allows by itself is shorter than a deadline can be.
            val bounded = client.newBuilder()
                .readTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .callTimeout(timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .build()
            bounded.newCall(request).execute().use { response ->
                code = response.code
                if (!response.isSuccessful) {
                    Logger.log("${spec.id} answered HTTP ${response.code}", TAG)
                }
                response.isSuccessful
            }
        }

        var ok = bounded(spec.id, timeoutSeconds, onUnresolvable = { offline = true }, block = call)

        // The service counts as never reached, so nothing was learned about it. Asked once more,
        // because the commonest reason is a network that came up a moment later — and reporting
        // "not reachable" for that blames the endpoint for the phone.
        if (!ok && offline) {
            Logger.log("${spec.id} could not be resolved — retrying once", TAG)
            kotlinx.coroutines.delay(OFFLINE_RETRY_DELAY_MS)
            offline = false
            ok = bounded(spec.id, timeoutSeconds, onUnresolvable = { offline = true }, block = call)
        }

        return Outcome(ok = ok, code = code, offline = !ok && offline)
    }

    /**
     * The same test for a service that has no URL to call.
     *
     * NewPipe is the case: a library driving YouTube, whose test is a real search whose *results*
     * are inspected — an answer no HTTP status can give, since scraping breaks while the host keeps
     * returning 200. Routed through here so it waits for the network and is logged as the test of a
     * [ProbeSpec] is. The answer is yes or no alone: a failed test is not run again, and nothing
     * says whether the phone was offline, which [detailed] reports.
     */
    suspend fun run(
        id: String,
        timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
        probe: suspend () -> Boolean
    ): Boolean {
        Logger.log("Probing $id", TAG)
        networkReady()
        return bounded(id, timeoutSeconds) { probe() }
    }

    /**
     * What both kinds share: a deadline, one log line per failure, and any exception reported as a
     * plain false. Written once because it is the part that must not differ.
     *
     * The OkHttp call and the NewPipe search block their thread, and a coroutine cannot be ended
     * while it does. So [block] runs in a scope of its own that nothing here waits for: at the
     * deadline the answer is false, and a thread that is still blocked ends in the background, with
     * its result unread.
     */
    private suspend fun bounded(
        id: String,
        timeoutSeconds: Int,
        /** Called when the request did not leave the phone — see [neverLeftThePhone]. */
        onUnresolvable: () -> Unit = {},
        block: suspend () -> Boolean
    ): Boolean {
        val job = CoroutineScope(SupervisorJob() + Dispatchers.IO).async { block() }
        return try {
            withTimeoutOrNull(timeoutSeconds * 1000L) { job.await() } ?: run {
                Logger.log("$id exceeded its ${timeoutSeconds}s deadline — giving up on it", TAG)
                false
            }
        } catch (e: UnknownHostException) {
            // Not a verdict on the service: the name never resolved, so nothing was asked of it.
            Logger.log("Probe for $id could not resolve its host: ${e.message}", TAG)
            onUnresolvable()
            false
        } catch (e: SocketException) {
            if (neverLeftThePhone(e)) {
                Logger.log("Probe for $id never reached the network: ${e.message}", TAG)
                onUnresolvable()
            } else {
                Logger.log("Probe for $id failed: ${e.message}", TAG)
            }
            false
        } catch (e: Exception) {
            Logger.log("Probe for $id failed: ${e.message}", TAG)
            false
        } finally {
            job.cancel()
        }
    }

    /**
     * Whether [e] means a route that is not up, as on a fresh launch, and not a service that
     * declined.
     *
     * A host that refuses or resets the connection was reached, so its failure is an answer. So is
     * a timeout: it already waited in full, and retrying it would double the wait for a spinner
     * someone is watching. OkHttp wraps the exception of a failed connection in one of its own, so
     * the reason can stand on a cause.
     */
    private fun neverLeftThePhone(e: SocketException): Boolean =
        e is NoRouteToHostException || e is ConnectException &&
            generateSequence<Throwable>(e) { it.cause }.any { cause ->
                val message = cause.message.orEmpty()
                "ENETUNREACH" in message || "Network is unreachable" in message
            }

    private fun buildRequest(spec: ProbeSpec): Request? {
        val credential = spec.credential.orEmpty()
        val withKey = ProbeSpec.fillKey(spec.url, credential)
        val parsed = withKey.toHttpUrlOrNull() ?: return null

        val url = when (val auth = spec.auth) {
            // Appending rather than setting, so a declaration that already carries the parameter
            // (via {key}) is not given it twice.
            is ProbeSpec.AuthStyle.Query ->
                if (parsed.queryParameter(auth.param) != null) parsed
                else parsed.newBuilder().addQueryParameter(auth.param, credential).build()
            else -> parsed
        }

        return Request.Builder()
            .url(url)
            .apply {
                if (spec.auth is ProbeSpec.AuthStyle.Bearer && credential.isNotBlank()) {
                    header("Authorization", "Bearer $credential")
                }
            }
            .get()
            .build()
    }
}
