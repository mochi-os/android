// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.mochios.android.BuildConfig
import org.mochios.android.api.Pinned
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.catching

/**
 * Server-driven transport selection: `/notifications/-/push/setup` answers
 * `{transport: "fcm", firebase_config: {...}}` or `{transport: "unifiedpush"}`.
 * The choice is cached with the server it was made for, since it says nothing
 * about another.
 */
object PushTransport {

    private const val TAG = "MochiPushTransport"
    private const val PREFS = "mochi_push_transport"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_SERVER = "server"

    const val TRANSPORT_FCM = "fcm"
    const val TRANSPORT_UNIFIEDPUSH = "unifiedpush"

    // Serialises configure(): MainActivity calls it from both LaunchedEffect
    // and onResume on cold start, and concurrent callers race on
    // FirebaseApp.initializeApp(). Fair, so tearDown() and configure() run in
    // the order they asked. Internal for a test to stand in for a configure
    // in flight.
    internal val configureMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Runs [configure] each time a session is held, and again each time the
     * account bound changes while one is. A session is kept before the
     * account it signs in is read and bound, and a configure with no account
     * bound registers nothing for it ([FcmRegistrar.Outcome.UNBOUND], and
     * UnifiedPush's registration skipped), so one run only as the session was
     * kept left push unregistered until the app next resumed. Returns only
     * when its caller is cancelled.
     */
    suspend fun follow(sessionManager: SessionManager, configure: suspend () -> Unit) {
        combine(sessionManager.isAuthenticated, sessionManager.boundIdentity) { held, bound -> held to bound }
            .distinctUntilChanged()
            .collect { (held, _) -> if (held) configure() }
    }

    /**
     * Fetch the server's push transport choice and apply it. Idempotent —
     * safe to call on every identity change / app start.
     */
    suspend fun configure(
        context: Context,
        sessionManager: SessionManager,
        client: OkHttpClient,
    ) = withContext(Dispatchers.IO) {
        configureMutex.withLock {
            val key = sessionManager.getServerUrlBlocking() + "|" +
                sessionManager.getBoundIdentity().orEmpty()
            if (!due(key)) return@withLock
            configureLocked(context, sessionManager, client)
            configured = Configured(key, SystemClock.elapsedRealtime())
        }
    }

    /** Whether a [configure] for [key] is due: none for it has finished within [RECONFIGURE_GAP], nor a [tearDown] since. */
    internal fun due(key: String): Boolean {
        val last = configured ?: return true
        return last.key != key || SystemClock.elapsedRealtime() - last.at >= RECONFIGURE_GAP
    }

    /** A finished [configure]: for which server and account, and when. */
    internal class Configured(val key: String, val at: Long)

    /** The last finished [configure], which a call for the same server and
     *  account within [RECONFIGURE_GAP] skips: launch asks twice, once on
     *  signing in and once on resume. A [tearDown] forgets it. Internal for a
     *  test to stand in for a configure just finished. */
    @Volatile
    internal var configured: Configured? = null

    /** How long, in ms, a finished [configure] stands for the same account. */
    private const val RECONFIGURE_GAP = 10_000L

    private suspend fun configureLocked(
        context: Context,
        sessionManager: SessionManager,
        client: OkHttpClient,
    ) {
        val server = sessionManager.getServerUrlBlocking()
        // Which server the user is on is theirs, and this runs on every resume,
        // so it stays out of a release log. Same reason ApiClient keeps its HTTP
        // logging to debug builds.
        Log.i(TAG, "configure() starting")
        if (BuildConfig.DEBUG) Log.d(TAG, "configure() server=$server")
        if (server.isBlank()) {
            Log.w(TAG, "configure(): blank server URL, bailing")
            return
        }

        // This device first, so the push account either transport registers
        // below binds to it; on every configure, so a renamed phone updates
        // itself and the server's last-seen time moves.
        DeviceRegistrar.register(context, client, server)

        val deps = EntryPointAccessors.fromApplication(context.applicationContext, PushEntryPoint::class.java)
        // The removals the account bound owes, for a registration retired
        // while another account was bound, go before either transport
        // registers it again.
        try {
            settleRemovals(deps, sessionManager.getBoundIdentity().orEmpty())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "owed push account removals not settled: ${e.message}")
        }

        val authRepository = deps.authRepository()
        val setup = try {
            fetchSetup(authRepository, client, server)
        } catch (e: CancellationException) {
            // A configure cancelled as its token is minted ends there: taken
            // as a server not reached, it would go on to start the cached
            // transport.
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "fetchSetup failed: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
        // The transport is the decision everything below branches on, and is all
        // a release log needs. The response body carries firebase_config - the
        // server admin's project id, app id, sender id and API key - which was
        // written to logcat verbatim on every resume.
        Log.i(TAG, "configure() transport=${setup?.optString("transport") ?: "none"}")
        if (BuildConfig.DEBUG) Log.d(TAG, "configure() setup response: $setup")

        if (setup == null) {
            // Transport unknown (offline / 401): falling back to UnifiedPush
            // would start the FG distributor on an FCM server, so honour the
            // cached transport, and stay quiet when there is none.
            when (current(context)) {
                TRANSPORT_FCM -> {
                    runCatching { PushService.stop(context) }
                    Log.i(TAG, "fetchSetup failed; honouring cached FCM transport (no fallback)")
                }

                TRANSPORT_UNIFIEDPUSH -> {
                    startUnifiedPush(context, sessionManager, dropFcm = true)
                    Log.i(TAG, "fetchSetup failed; honouring cached UnifiedPush transport")
                }

                else -> {
                    runCatching { PushService.stop(context) }
                    Log.i(TAG, "fetchSetup failed and no cached transport; standing by")
                }
            }
            return
        }

        val transport = setup.optString("transport")
        if (transport == TRANSPORT_FCM) {
            val configJson = setup.optJSONObject("firebase_config")
            val firebaseConfig = configJson?.let(::parseFirebaseConfig)
            val outcome = if (firebaseConfig == null) FcmRegistrar.Outcome.FAILED
            else FcmRegistrar.connect(context, client, server, firebaseConfig)
            when (outcome) {
                // UNBOUND: FCM is up, and the account is registered once one
                // is bound, by the configure that follows the binding.
                FcmRegistrar.Outcome.REGISTERED, FcmRegistrar.Outcome.FRESH, FcmRegistrar.Outcome.UNBOUND -> {
                    recordTransport(context, server, TRANSPORT_FCM)
                    // No UnifiedPush distributor, and no status notification, while
                    // on FCM.
                    runCatching { PushService.stop(context) }
                    return
                }
                FcmRegistrar.Outcome.REFUSED -> {
                    // The server wants FCM but declined this registration. Keep
                    // the Firebase registration - unregistering would also kill
                    // whatever registration the server still holds - and take
                    // UnifiedPush so pushes keep arriving; the memo keeps this
                    // from repeating on every resume.
                    Log.w(TAG, "FCM registration refused; falling back to UnifiedPush, keeping FCM registered")
                    startUnifiedPush(context, sessionManager, dropFcm = false)
                    recordTransport(context, server, TRANSPORT_UNIFIEDPUSH)
                    return
                }
                FcmRegistrar.Outcome.FAILED ->
                    Log.w(TAG, "FCM advertised but failed to connect; falling back to UnifiedPush")
            }
        }

        // UnifiedPush path: server explicitly said unifiedpush, OR server
        // said FCM but we couldn't connect to Firebase. Either way the
        // server confirmed its preference, so this is a real fallback.
        startUnifiedPush(context, sessionManager, dropFcm = true)
        recordTransport(context, server, TRANSPORT_UNIFIEDPUSH)
    }

    /**
     * Tear down all push on sign-out: stops [PushService] and unregisters from
     * FCM. Clear the session first - Firebase re-registers on the next start
     * and fires onRegistered, which only skips re-registering while no session
     * is active.
     *
     * Queued for the lock [configure] takes before anything else, with no
     * suspension before it: started undispatched, as
     * [SessionManager.vacant] starts it, it holds the lock or is queued for
     * it by the time it first suspends, and the lock is granted in the order
     * asked. A sign-in let through while it still waits, behind a configure
     * in flight, has its own configure queued behind it, so the push set up
     * for the sign-in comes after the teardown and is not taken by it. The
     * last configure is forgotten, so that one is not skipped as already made
     * when the account signed in is the one configured just before.
     */
    suspend fun tearDown(context: Context) = configureMutex.withLock {
        configured = null
        withContext(Dispatchers.IO) {
            Log.i(TAG, "tearDown(): stopping push service and unregistering FCM")
            runCatching { PushService.stop(context) }
                .onFailure { Log.w(TAG, "PushService.stop failed: ${it.message}") }
            catching { FcmRegistrar.disconnect(context) }
                .onFailure { Log.w(TAG, "FcmRegistrar.disconnect failed: ${it.message}") }
            // The next sign-in registers afresh whatever the memo held.
            RegistrationStore(context).clear()
        }
    }

    private suspend fun startUnifiedPush(
        context: Context,
        sessionManager: SessionManager,
        dropFcm: Boolean,
    ) {
        // A configure cancelled as FCM is let go goes no further: neither the
        // push service nor a registration is started for it.
        if (dropFcm) catching { FcmRegistrar.disconnect(context) }
        PushService.start(context)
        // MochiPushClient.register needs a stable instance; with no bound
        // identity yet, skip it - PushService is running and the next bootstrap
        // registers.
        val identity = sessionManager.getBoundIdentity().orEmpty()
        if (identity.isNotBlank()) {
            MochiPushClient.register(context, identity)
        } else {
            Log.i(TAG, "startUnifiedPush(): no bound identity yet; skipping UP register")
        }
    }

    /**
     * Last-known transport, or null when none was recorded for [server]. A null
     * [server] means "whatever was recorded"; pass the current one after a
     * server switch or the previous server's choice is honoured.
     */
    fun current(context: Context, server: String? = null): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (server != null && prefs.getString(KEY_SERVER, null) != server) return null
        return prefs.getString(KEY_TRANSPORT, null)
    }

    private fun recordTransport(context: Context, server: String, transport: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER, server)
            .putString(KEY_TRANSPORT, transport)
            .apply()
    }

    /**
     * [server]'s push setup, asked with the notifications token of the
     * session held. Held to [server] ([Pinned]): the token is its account's,
     * and the shared client would send it to whichever server is chosen by
     * then, so another chosen meanwhile has the request refused unsent.
     */
    internal suspend fun fetchSetup(
        authRepository: AuthRepository,
        client: OkHttpClient,
        server: String,
    ): JSONObject? {
        val appToken = authRepository.fetchToken("notifications").getOrNull() ?: return null
        val url = server.trimEnd('/') + "/notifications/-/push/setup"
        // A POST with an empty body: the action takes no parameters and
        // answers from the server's settings.
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $appToken")
            .post(JSONObject().toString().toRequestBody("application/json".toMediaType()))
            .tag(Pinned::class.java, Pinned(server))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "/notifications/-/push/setup returned ${resp.code}")
                return null
            }
            val body = resp.body?.string().orEmpty()
            return JSONObject(body).optJSONObject("data")
        }
    }

    private fun parseFirebaseConfig(json: JSONObject): FcmRegistrar.FirebaseConfig? {
        val project = json.optString("project_id")
        val app = json.optString("app_id")
        val key = json.optString("api_key")
        val sender = json.optString("messaging_sender_id")
        if (project.isBlank() || app.isBlank() || key.isBlank() || sender.isBlank()) {
            Log.w(TAG, "firebase_config missing required fields")
            return null
        }
        return FcmRegistrar.FirebaseConfig(project, app, key, sender)
    }
}
