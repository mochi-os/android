// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.mochios.android.BuildConfig
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.ApiClient
import org.mochios.android.api.foreignClient
import org.mochios.android.api.ApiException
import org.mochios.android.api.unwrapRaw
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.Token
import org.mochios.android.auth.TokenApi
import org.mochios.android.util.Failures
import org.mochios.android.util.isServerOrigin
import org.mochios.android.model.WebSocketEvent
import org.mochios.android.websocket.Mint
import org.mochios.android.websocket.MochiWebSocket
import javax.inject.Inject
import kotlin.math.min

/**
 * Foreground service hosting the Mochi UnifiedPush distributor. Holds one
 * WebSocket subscription per Mochi identity on the `unifiedpush` channel and
 * delivers each incoming `{subscription, payload}` in process, through
 * [deliverPush].
 */
@AndroidEntryPoint
class PushService : Service() {

    @Inject
    lateinit var webSocket: MochiWebSocket
    @Inject
    lateinit var gson: Gson
    @Inject
    lateinit var accountStore: PushAccountStore
    @Inject
    lateinit var sessionManager: SessionManager
    // The device the drains and acks name, so the server reaches only the
    // rows queued for this phone's push accounts.
    @Inject
    lateinit var deviceStore: DeviceStore

    // The UnifiedPush instances of accounts whose rows have gone. The bound
    // account's sign-out retires its own ([SessionManager]); one switched
    // away from, its row removed elsewhere, has nothing else to.
    private val strays by lazy {
        Strays(accountStore, bound = { sessionManager.getBoundIdentityBlocking() }) { identity ->
            MochiPushClient.unregister(applicationContext, identity)
        }
    }

    // One client for every account's server. Never the injected shared one:
    // that carries the bound-server retarget, so a drain or ack meant for
    // account B's server would arrive at account A's holding B's bearer token.
    private val client: OkHttpClient by lazy { foreignClient().build() }

    private val store by lazy { DistributorStore(applicationContext) }

    // One channel per identity, claimed before it is opened: onStartCommand
    // fires reentrantly and a double claim dispatches every push twice. Keyed
    // by identity, since two accounts can share a server.
    private val channels = Channels { channel ->
        webSocket.unsubscribe(channel.subscription)
        webSocket.unsubscribeConnected(channel.connection)
    }

    // identity -> the token its socket, drains and acks authorise with, kept
    // current when a refused one is minted again.
    private val credentials = java.util.concurrent.ConcurrentHashMap<String, String>()

    // identity -> its drain, run one at a time.
    private val drainers = java.util.concurrent.ConcurrentHashMap<String, Drainer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // The socket hands its pushes over on the main thread; each is delivered
    // off it, one at a time in the order they came, since delivering one reads
    // the sealed distributor store and posts to the tray.
    private val deliveries = Dispatchers.IO.limitedParallelism(1)
    private var accountsJob: Job? = null

    // A network coming up cuts short the wait of a channel whose first token
    // could not be minted.
    private val online = Online()
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = online.available()
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        runCatching { getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(network) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Promote to the foreground first: Android raises
        // ForegroundServiceDidNotStartInTimeException unless startForeground()
        // follows every startForegroundService() within ~5s, even on paths that
        // stop immediately.
        startForegroundCompat()
        if (PushTransport.current(applicationContext) == PushTransport.TRANSPORT_FCM) {
            Log.i(TAG, "onStartCommand: transport=fcm; stopping self")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // Initial snapshot — accountsFlow does NOT emit synchronously on
        // collection, so we have to seed from MochiAccount.all() ourselves.
        reconcile(MochiAccount.all(applicationContext))
        // Then watch for changes (new identity added, identity removed) and
        // re-reconcile on every emission. The previous job is cancelled in
        // case onStartCommand fires reentrantly so we don't accumulate
        // concurrent collectors.
        accountsJob?.cancel()
        accountsJob = MochiAccount.accountsFlow(applicationContext)
            .onEach { reconcile(it) }
            .launchIn(scope)
        return START_STICKY
    }

    override fun onDestroy() {
        // First: an in-flight connectOne would otherwise finish after destroy
        // and subscribe on a service that no longer owns the subscription, so
        // nothing ever unsubscribes it.
        scope.cancel()
        accountsJob?.cancel()
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(network) }
        // And a connectOne already past its suspensions registers before this
        // closes, and is torn down with the rest, or is refused after.
        channels.close()
        credentials.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Multiplex subscriptions across the current Mochi identities: connect new
     * ones, drop vanished ones, and open again those signed in afresh - a
     * channel whose session died waits for exactly that. The UnifiedPush
     * instance of each identity vanished is retired ([Strays]). Safe to call
     * concurrently and reentrantly.
     */
    private fun reconcile(accounts: List<MochiAccount.Snapshot>) {
        for (identity in channels.stale(accounts)) {
            Log.i(TAG, "Identity gone or signed in again; unsubscribing")
            channels.release(identity)
            credentials.remove(identity)
        }
        strays.reconcile(accounts)
        if (accounts.isEmpty()) {
            Log.w(TAG, "No Mochi accounts; idle until one is added")
            return
        }
        for (account in accounts) {
            connectOne(account)
        }
    }

    private fun connectOne(account: MochiAccount.Snapshot) {
        // An account whose session cannot be read has nothing to open a
        // channel with until it can be, or is signed in again.
        val session = account.session ?: return
        // Claim the slot atomically before launching the coroutine. If a
        // concurrent reconcile() already claimed it, bail out so we don't end
        // up registering two callbacks against MochiWebSocket.subscribe and
        // dispatching every push twice.
        val slot = channels.claim(account.identity, session) ?: return

        scope.launch {
            var registered = false
            try {
                // The shell process has no login, so the cookie jar is empty.
                // Mint a JWT from the cross-app MochiAccount session cookie for
                // MochiWebSocket to authorise the upgrade with - again and again
                // while it cannot be reached, so a start with the network down
                // still brings the channel up without the app being opened.
                val token = firstToken(
                    mint = { mint(account.identity, account.server, session) },
                    held = { channels.holds(slot) },
                    pause = { attempt -> online.await(ladder(attempt)) },
                )
                // Which server the user is on, and who they are, stay out of
                // a release log.
                if (token == null) {
                    Log.w(TAG, "Could not mint a token; the push channel will not authenticate")
                    if (BuildConfig.DEBUG) Log.d(TAG, "No token for ${account.server}")
                    return@launch
                }
                Log.i(TAG, "Subscribing to a push channel")
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Push channel on ${account.server} for ${account.identity}")
                }
                val identity = account.identity
                credentials[identity] = token
                val drainer = drainers.getOrPut(identity) { Drainer() }
                registered = channels.register(slot) {
                    webSocket.subscribePush(
                        server = account.server,
                        account = identity,
                        token = token,
                        mint = {
                            mint(account.identity, account.server, session).also { minted ->
                                if (minted is Mint.Fresh) credentials[identity] = minted.token
                            }
                        },
                        // Drained events take the live dispatch path.
                        drain = {
                            scope.launch {
                                drainer.request {
                                    credentials[identity]?.let { current -> drainPending(account.server, current, identity) }
                                }
                            }
                        },
                        onEvent = { event ->
                            scope.launch(deliveries) { handleEvent(event, account.server, credentials[identity] ?: token, identity) }
                        },
                    )
                }
            } finally {
                // Without a channel the slot is given up, so the next
                // reconcile() can retry.
                if (!registered) channels.abandon(slot)
            }
        }
    }

    /**
     * A fresh notifications token for the account whose session cookie is
     * [sessionCookie], or why there is none: [Mint.Gone] once its session is
     * found dead, [Mint.Later] for anything that may pass.
     */
    private suspend fun mint(identity: String, server: String, sessionCookie: String): Mint {
        return try {
            val token = mintPushToken(client, gson, server, sessionCookie)
            Reauth.reportSuccess(applicationContext, identity)
            if (token.isBlank()) Mint.Later else Mint.Fresh(token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "/_/token", e)
            // A session found dead is told to the user once, and its channel
            // waits for the account to sign in again rather than asking on.
            if (e is ApiException && e.code == 401 && Reauth.report401(applicationContext, identity)) {
                Mint.Gone
            } else {
                Mint.Later
            }
        }
    }

    private fun handleEvent(
        event: org.mochios.android.model.WebSocketEvent,
        server: String,
        token: String,
        identity: String,
    ) {
        receivePush(event, { subId, payload -> dispatchPush(subId, payload, identity) }, ::extractTag) { account, eventId ->
            scope.launch { ackEvent(server, token, account, eventId) }
        }
    }

    /**
     * Deliver [payload], pushed to [subId] on [identity]'s channel. The
     * payload is cleartext by design - the server sends it over the account's
     * authenticated WebSocket rather than encrypting it to a Web Push key
     * (core/server/accounts.go, account_deliver_unifiedpush) - so it is
     * delivered here in process: a broadcast would be an exported entry point
     * that anything able to reach it could post notifications through.
     * Answers whether it was delivered: false for a subscription this phone
     * does not hold, which is another phone's or gone.
     */
    private fun dispatchPush(subId: String, payload: String, identity: String): Boolean {
        val entry = store.bySubId(subId)
        // Never log the subscription id: it is the unguessable segment of the
        // push endpoint, so anything that reads logcat would learn the
        // capability. DistributorStore and MochiPushReceiver hold the same
        // line.
        if (entry == null) {
            Log.w(TAG, "Received push for an unknown subscription; dropping")
            return false
        }
        if (entry.appPackage != packageName) {
            Log.w(TAG, "Received push for ${entry.appPackage}, which is not this app; dropping")
            return false
        }
        deliverPush(applicationContext, payload.toByteArray(Charsets.UTF_8), identity)
        return true
    }

    /**
     * Dispatch and ack everything queued at `/notifications/-/push/drain`,
     * each time the account's socket opens, on the queue live pushes are
     * delivered on.
     */
    private fun drainPending(server: String, token: String, identity: String) {
        drainQueue(client, server, token, deviceStore.id(), deliveries) { subId, payload -> dispatchPush(subId, payload, identity) }
    }

    private fun ackEvent(server: String, token: String, account: String, eventId: String) {
        val acks = org.json.JSONArray().put(
            JSONObject().put("account", account).put("event", eventId)
        )
        ackPushes(client, server, token, deviceStore.id(), acks)
    }

    private fun extractTag(payload: String): String? = runCatching {
        JSONObject(payload).optString("tag").takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun startForegroundCompat() {
        val pendingFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE

        // Tap → open the host app (whichever app is the current package's
        // launch entry — typically the Mochi shell when this service is
        // running there).
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val tapPendingIntent = launchIntent?.let {
            android.app.PendingIntent.getActivity(this, 0, it, pendingFlags)
        }

        // Hide action opens this channel's settings, so switching it off
        // silences only this notification. Swipe-to-dismiss on Samsung offers
        // to turn off all of the app's notifications, taking the per-app push
        // channels with it.
        val hideIntent =
            android.content.Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        val hidePendingIntent =
            android.app.PendingIntent.getActivity(this, 1, hideIntent, pendingFlags)

        val builder = androidx.core.app.NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(org.mochios.android.R.string.push_service_title))
            .setSmallIcon(org.mochios.android.R.drawable.ic_mochi_notification)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MIN)
            // CATEGORY_SERVICE groups this with other background-activity
            // notices in the shade and in DND filters, apart from the per-app
            // push channels.
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .apply {
                if (tapPendingIntent != null) setContentIntent(tapPendingIntent)
            }
            .addAction(
                0,
                getString(org.mochios.android.R.string.push_service_action_hide),
                hidePendingIntent,
            )

        val notification: Notification = builder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        // Group first: the channel references it. Both calls are idempotent,
        // and re-creating an existing channel updates its non-user-locked
        // fields, so an install upgraded from a build without the group picks
        // it up.
        nm.createNotificationChannelGroup(
            android.app.NotificationChannelGroup(
                CHANNEL_GROUP_ID,
                getString(org.mochios.android.R.string.push_service_group),
            )
        )
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(org.mochios.android.R.string.push_service_channel),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = getString(org.mochios.android.R.string.push_service_channel_description)
            group = CHANNEL_GROUP_ID
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "mochi_push_service"
        const val CHANNEL_GROUP_ID = "mochi_service_status"
        const val NOTIFICATION_ID = 0x4D43_0001 // 'MC' 0001
        const val FINGERPRINT = "unifiedpush"

        const val TAG = "MochiPushService"

        fun start(context: android.content.Context) {
            val intent = Intent(context, PushService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /**
         * Stop the distributor service; [PushTransport] calls this when the
         * server has FCM configured.
         */
        fun stop(context: android.content.Context) {
            context.stopService(Intent(context, PushService::class.java))
        }

        // Sign-outs' requests, held to the server each names: never the
        // shared client, which sends to whichever server is chosen by then.
        private val foreign: OkHttpClient by lazy { foreignClient().build() }

        /**
         * Drop the push accounts of [departure]'s account from its server so
         * delivery stops after it signs out. Call before clearing the session:
         * the requests need a notifications token minted from it. Failures
         * are logged and swallowed.
         */
        internal suspend fun removeAccount(context: android.content.Context, departure: Departure) {
            val deps = EntryPointAccessors.fromApplication(
                context.applicationContext,
                PushEntryPoint::class.java
            )
            removeAccount(deps, departure)
        }

        /**
         * [removeAccount] with [deps]. The push account the store holds for
         * the account and those it owes removals of ([PushAccountStore.owe])
         * are removed on the account's own server, with a notifications token
         * minted from its own session ([mintPushToken]), on a client that
         * sends each request to the server it names: neither the account
         * bound, nor the server or the token held by then, may be another's,
         * and core answers a removal of a push account the caller does not
         * hold as done. Each is forgotten once the server says it is gone,
         * the one held only while it is still the one held
         * ([PushAccountStore.clear]). Nothing is asked for an account not
         * known, or a session or server not read. A cancelled removal throws,
         * as the caller was cancelled: swallowed with the failures, the
         * caller went on as though it had ended and stopped at its next
         * suspension, part way through the sign-out.
         */
        internal suspend fun removeAccount(deps: PushEntryPoint, departure: Departure) {
            val identity = departure.identity?.takeIf { known -> known.isNotBlank() } ?: return
            val session = departure.session ?: return
            val server = departure.server ?: return
            val store = deps.pushAccountStore()
            val accounts = listOfNotNull(store.read(identity)) + store.owed(identity)
            if (accounts.isEmpty()) return
            try {
                val token = mintPushToken(foreign, ApiClient.provideGson(), server, session)
                if (token.isBlank()) {
                    Log.w(TAG, "No notifications token; push accounts not removed")
                    return
                }
                removeEach(foreign, token, server, accounts) { account ->
                    store.clear(identity, account)
                    store.settled(identity, account)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Failures.log(TAG, "accounts/remove", e)
            }
        }
    }
}

/**
 * The account a sign-out takes: the identity its session signs in, the
 * session, and the server that session is for. Not a data class: the session
 * is a credential, and a printed departure would show it.
 */
internal class Departure(val identity: String?, val session: String?, val server: String?)

/**
 * [server]'s notifications token for the account whose session cookie is
 * [session], asked for by the notifications service: core delivers a push only
 * to a socket opened with that service's app's token, and the drains and acks
 * go to the same app. Throws what the mint answers otherwise.
 *
 * Asked on a one-shot client built from [client] carrying just this cookie:
 * the session must not reach the shared cookie jar, and the jar releases it
 * only to this account's own origin. A redirect off that origin - or the
 * bound-server retarget [client] deliberately does not carry - would otherwise
 * hand one server a working session for another.
 */
internal suspend fun mintPushToken(client: OkHttpClient, gson: Gson, server: String, session: String): String {
    val httpUrl = (server.trimEnd('/') + "/").toHttpUrl()
    val cookie = Cookie.Builder()
        .domain(httpUrl.host)
        .path("/")
        .name("session")
        .value(session)
        .secure()
        .build()
    val held = client.newBuilder()
        .cookieJar(object : okhttp3.CookieJar {
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<Cookie>) {}
            override fun loadForRequest(url: okhttp3.HttpUrl): List<Cookie> =
                if (isServerOrigin(url, server)) listOf(cookie) else emptyList()
        })
        .build()
    val tokenApi = ApiClient.createRetrofit(server, held, gson).create(TokenApi::class.java)
    return tokenApi.fetchToken(Token.request("notifications")).unwrapRaw().token
}

/**
 * Hand a live push frame to [dispatch], and [ack] its account and event, the
 * tag [tag] reads from its payload, once it is delivered, so the server drops
 * the row it queued for a phone whose socket was down. Every phone of the user
 * hears every phone's pushes: one [dispatch] does not deliver is another
 * phone's, whose queued copy stays for it.
 */
internal fun receivePush(
    event: WebSocketEvent,
    dispatch: (subscription: String, payload: String) -> Boolean,
    tag: (payload: String) -> String?,
    ack: (account: String, event: String) -> Unit,
) {
    val subId = event.subId ?: return
    val payload = event.payload ?: return
    if (!dispatch(subId, payload)) return
    // `account` identifies the row; the subscription id is only a routing
    // token. Without it the row waits for the TTL sweep.
    val account = event.account?.takeIf { it.isNotBlank() } ?: return
    val eventId = tag(payload) ?: return
    ack(account, eventId)
}

/**
 * Fetch what [server] queued at `/notifications/-/push/drain` for [token] and
 * this [device], hand each push to [dispatch] on [deliveries], the queue live
 * pushes are delivered on one at a time, and ack those it delivered. Where the
 * server says it answered for this [device] alone (the Device header, which a
 * server names back as `device`), a push [dispatch] refuses (its subscription
 * gone from this phone, or registered to another package) is one no other
 * phone will take: acked with the rest, it does not head every page until it
 * ages out. A server that answered the whole queue (one from before devices,
 * or a device it does not know) holds the user's other phones' rows too, and
 * a refused row is left for them. The ack is a separate POST, so a crash
 * mid-drain leaves the rows for the next open. The server answers a page at a
 * time, oldest first, so the next page is asked for while the last was acked
 * whole, up to [DRAIN_PAGES] pages.
 */
internal fun drainQueue(
    client: OkHttpClient,
    server: String,
    token: String,
    device: String,
    deliveries: CoroutineDispatcher,
    dispatch: (subscription: String, payload: String) -> Boolean,
) {
    repeat(DRAIN_PAGES) {
        if (!drainPage(client, server, token, device, deliveries, dispatch)) return
    }
}

/** The most pages one [drainQueue] asks for, so a queue that refills as it drains cannot hold the socket's opening. */
internal const val DRAIN_PAGES = 20

/** One page of [drainQueue]: true when it held rows and each was acked, so another may follow. */
private fun drainPage(
    client: OkHttpClient,
    server: String,
    token: String,
    device: String,
    deliveries: CoroutineDispatcher,
    dispatch: (subscription: String, payload: String) -> Boolean,
): Boolean {
    val url = server.trimEnd('/') + "/notifications/-/push/drain"
    // The Device header has the server answer only this phone's push
    // accounts' rows.
    val request = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("Device", device)
        .post("".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
        .build()
    return runCatching {
        val answer = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(PushService.TAG, "/notifications/-/push/drain returned ${resp.code}")
                return@runCatching false
            }
            JSONObject(resp.body.string())
        }
        val queued = answer.optJSONArray("data") ?: return@runCatching false
        // The server answered this phone's rows alone: none is another's.
        val own = device.isNotBlank() && answer.optString("device") == device
        if (queued.length() == 0) return@runCatching false
        Log.i(PushService.TAG, "Draining ${queued.length()} queued event(s)")
        val acks = org.json.JSONArray()
        // Waited for, so the ack follows the delivery and a second drain
        // cannot read the rows before they are acked.
        runBlocking(deliveries) {
            for (i in 0 until queued.length()) {
                val event = queued.getJSONObject(i)
                val subId = event.optString("subscription")
                val payload = event.optString("payload")
                val account = event.optString("account")
                val eventId = event.optString("event")
                val delivered = subId.isNotBlank() && payload.isNotBlank() && dispatch(subId, payload)
                if ((delivered || own) && account.isNotBlank() && eventId.isNotBlank()) {
                    acks.put(JSONObject().put("account", account).put("event", eventId))
                }
            }
        }
        val acked = acks.length() > 0 && ackPushes(client, server, token, device, acks)
        acked && acks.length() == queued.length()
    }.onFailure { Failures.log(PushService.TAG, "Drain", it) }.getOrDefault(false)
}

/**
 * Ack [acks], each an account and event, so [server] drops their queued rows:
 * only those of this [device]'s push accounts, which the Device header names.
 * Answers whether the server took them.
 */
internal fun ackPushes(client: OkHttpClient, server: String, token: String, device: String, acks: org.json.JSONArray): Boolean {
    val url = server.trimEnd('/') + "/notifications/-/push/ack"
    val form = okhttp3.FormBody.Builder()
        .add("events", acks.toString())
        .build()
    val request = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .header("Device", device)
        .post(form)
        .build()
    return runCatching {
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(PushService.TAG, "/notifications/-/push/ack returned ${resp.code}")
            }
            resp.isSuccessful
        }
    }.onFailure { Failures.log(PushService.TAG, "Ack", it) }.getOrDefault(false)
}

/** The push channel of one account: the ids to hand back when it leaves. */
internal data class PushChannel(val subscription: String, val connection: String)

/**
 * Subscribe [account]'s push channel on [server], authorised with that
 * account's own [token]. Each account gets a socket of its own, so two on one
 * server each hear their own pushes. It stays open in the background, where
 * push is delivered and every other socket closes, and stands apart from the
 * signed-in session: the account may be another one, and it keeps its push
 * when the signed-in one logs out. [PushService] drops it as the account
 * leaves.
 *
 * @param mint a fresh token for the account, when core refuses the one held.
 * @param drain asks for the server's queue to be drained. Called each time the
 *   socket opens, first open and every reopen alike: what was queued while no
 *   socket was live reaches the phone no other way, and a drain before the
 *   socket is open would miss a push queued between the two.
 */
internal fun MochiWebSocket.subscribePush(
    server: String,
    account: String,
    token: String,
    mint: suspend () -> Mint,
    drain: () -> Unit,
    onEvent: (WebSocketEvent) -> Unit,
): PushChannel {
    val connection = subscribeConnected(server, PushService.FINGERPRINT, account) { drain() }
    val subscription = subscribe(
        serverUrl = server,
        fingerprint = PushService.FINGERPRINT,
        token = token,
        background = true,
        account = account,
        mint = mint,
        onEvent = onEvent,
    )
    // Once now as well: a socket that cannot open - refused at the cap,
    // websockets blocked on the way - would otherwise leave the queue
    // undrained. Overlapping drains are folded into one.
    drain()
    return PushChannel(subscription, connection)
}

/**
 * The push channels the service holds, one per account, with the session each
 * was opened under. Registering a channel and closing the lot are mutually
 * exclusive: a channel being opened as the service is destroyed is either
 * registered first and torn down with the rest, or never opened.
 *
 * @param drop tears a channel down.
 */
internal class Channels(private val drop: (PushChannel) -> Unit) {

    /** One account's claim on a channel. */
    internal class Slot(val identity: String, val session: String) {
        var channel: PushChannel? = null
    }

    private val slots = HashMap<String, Slot>()
    private var closed = false

    /**
     * Claim [identity]'s channel, to be opened under [session].
     *
     * @return the claim, or null when one is held or the service has gone.
     */
    @Synchronized
    fun claim(identity: String, session: String): Slot? {
        if (closed || identity in slots) return null
        return Slot(identity, session).also { slot -> slots[identity] = slot }
    }

    /**
     * Open [slot]'s channel with [open] and keep it, unless the claim was
     * released meanwhile - the service gone, the account with it - in which
     * case nothing opens.
     */
    @Synchronized
    fun register(slot: Slot, open: () -> PushChannel): Boolean {
        if (slots[slot.identity] !== slot || slot.channel != null) return false
        slot.channel = open()
        return true
    }

    /** Whether [slot] is still the claim on its account's channel. */
    @Synchronized
    fun holds(slot: Slot): Boolean = slots[slot.identity] === slot

    /** Give up [slot] if it never got a channel. */
    @Synchronized
    fun abandon(slot: Slot) {
        if (slots[slot.identity] === slot && slot.channel == null) slots.remove(slot.identity)
    }

    /** Give up [identity]'s claim, tearing its channel down. */
    fun release(identity: String) {
        val channel = synchronized(this) { slots.remove(identity)?.channel }
        channel?.let(drop)
    }

    /**
     * The identities held that are gone from [accounts], or signed in again
     * under another session. One whose session cannot be read now keeps the
     * channel it has.
     */
    @Synchronized
    fun stale(accounts: List<MochiAccount.Snapshot>): List<String> {
        val held = accounts.associateBy { account -> account.identity }
        return slots.values.filter { slot ->
            val account = held[slot.identity] ?: return@filter true
            val session = account.session ?: return@filter false
            session != slot.session
        }.map { slot -> slot.identity }
    }

    /** Tear every channel down, and open no more. */
    fun close() {
        val held = synchronized(this) {
            closed = true
            slots.values.mapNotNull { slot -> slot.channel }.also { slots.clear() }
        }
        held.forEach(drop)
    }
}

/**
 * The UnifiedPush instances of accounts whose rows have gone from the phone,
 * each retired ([unregister]) as the lists of the phone's accounts
 * ([reconcile]) show it gone: one listed before and not now, and, for a row
 * removed while the app was not running, which no list shows leaving, one
 * holding a push account in [store] with no row. Its push account is owed a removal
 * ([PushAccountStore.owe]), settled should it be signed in again, so it is
 * retired once. Left, a distributor other than Mochi's own would go on
 * decrypting and showing what the server still pushes to an account signed
 * out. An account listed again under another session, signed in again, is
 * not gone.
 */
internal class Strays(
    private val store: PushAccountStore,
    private val bound: () -> String?,
    private val unregister: (String) -> Unit,
) {
    private var listed: Set<String> = emptySet()

    /**
     * Retire the instance of each account gone from [accounts], the rows on
     * the phone now. The account [bound] stays while no row has listed it
     * ([PushAccountStore.listed], kept across starts): one whose row could
     * not be written as it was taken up stays signed in, and retired, it
     * would lose its push while it is. Once a row has listed it, its row
     * going is a sign-out, here or in a sibling app, whatever the binding
     * still says while no screen is open to clear it, and whether or not the
     * app was running as it went.
     */
    @Synchronized
    fun reconcile(accounts: List<MochiAccount.Snapshot>) {
        val present = accounts.mapTo(HashSet()) { account -> account.identity }
        store.list(present)
        val rowed = store.listed()
        bound()?.takeIf { identity -> identity.isNotBlank() && identity !in rowed }?.let { identity -> present += identity }
        val gone = (listed + store.instances()) - present
        listed = present
        for (identity in gone) {
            Log.i(PushService.TAG, "An account's row is gone; retiring its UnifiedPush instance")
            store.owe(identity)
            unregister(identity)
            store.delist(identity)
        }
    }
}

/**
 * Runs an account's drains one at a time. Two at once would each read the
 * queue before either acked it, and dispatch the same rows twice. A request
 * while one runs asks for one more pass once it ends, since what it read may
 * already be behind; further requests meanwhile fold into that pass.
 */
internal class Drainer {
    private val state = java.util.concurrent.atomic.AtomicInteger(IDLE)

    fun request(drain: () -> Unit) {
        while (true) {
            when (state.get()) {
                IDLE -> if (state.compareAndSet(IDLE, RUNNING)) break
                RUNNING -> if (state.compareAndSet(RUNNING, AGAIN)) return
                else -> return
            }
        }
        while (true) {
            // A drain that throws must not leave the next one locked out.
            runCatching(drain)
            if (state.compareAndSet(RUNNING, IDLE)) return
            state.set(RUNNING)
        }
    }

    private companion object {
        const val IDLE = 0
        const val RUNNING = 1
        const val AGAIN = 2
    }
}

/**
 * The first token for an account's channel. Asked for again along a backoff
 * ladder while the answer is [Mint.Later] - the network down at boot, say - so
 * the channel comes up without the app being opened.
 *
 * @param held whether the channel is still wanted; a claim released meanwhile
 *   stops the asking.
 * @param pause waits before the [attempt]th asking again.
 * @return the token, or null for a session that is gone, which only signing
 *   in again mends, or a claim given up.
 */
internal suspend fun firstToken(
    mint: suspend () -> Mint,
    held: () -> Boolean,
    pause: suspend (attempt: Int) -> Unit,
): String? {
    var attempt = 0
    while (held()) {
        when (val minted = mint()) {
            is Mint.Fresh -> return minted.token
            Mint.Gone -> return null
            Mint.Later -> pause(++attempt)
        }
    }
    return null
}

/** The wait before the [attempt]th try: 1s doubling to five minutes. */
internal fun ladder(attempt: Int): Long = min(1000L shl (attempt - 1).coerceIn(0, 8), 300_000L)

/**
 * A wait along the backoff ladder that a network coming up cuts short. A signal
 * given while nobody waits is not kept: the ladder covers it.
 */
internal class Online {
    private val signal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** A network has come up. */
    fun available() {
        signal.tryEmit(Unit)
    }

    /** Wait [millis], or until a network comes up. */
    suspend fun await(millis: Long) {
        withTimeoutOrNull(millis) { signal.first() }
    }
}
