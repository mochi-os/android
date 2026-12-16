// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.content.Context
import android.util.Log
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.mochios.android.BuildConfig
import org.mochios.android.api.Pinned
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.Failures
import org.mochios.android.util.isServerOrigin
import org.unifiedpush.android.connector.MessagingReceiver
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Path only when [endpointUrl] is on [server]'s own origin, so the server takes
 * its local-delivery fast-path; any other endpoint is returned unchanged for
 * RFC 8030. Compare the whole origin, not the host: a wrong verdict either way
 * loses the push.
 */
internal fun collapseLocalEndpoint(endpointUrl: String, server: String): String {
    val ep = endpointUrl.toHttpUrlOrNull() ?: return endpointUrl
    // Our distributor never issues an endpoint carrying credentials or a
    // fragment, so refuse to treat one as local rather than reason about it.
    if (ep.encodedUsername.isNotEmpty() || ep.encodedPassword.isNotEmpty() || ep.fragment != null) {
        return endpointUrl
    }
    return if (isServerOrigin(ep, server)) ep.encodedPath else endpointUrl
}

/**
 * The UnifiedPush connector's callbacks for this app: the endpoint the
 * distributor hands out is registered with the server, and a message is
 * delivered through [deliverPush]. The instance is the identity the
 * registration was made for ([MochiPushClient.register]).
 *
 * Only a distributor's broadcasts arrive here. This app's own distributor,
 * [PushService], delivers in process instead, so nothing on this exported
 * receiver can raise a notification without the connector's decrypt.
 */
class MochiPushReceiver : MessagingReceiver() {

    private fun deps(context: Context): PushEntryPoint =
        EntryPointAccessors.fromApplication(context.applicationContext, PushEntryPoint::class.java)

    override fun onNewEndpoint(context: Context, endpoint: PushEndpoint, instance: String) {
        // The endpoint URL ends in the subscription id, which is the unguessable
        // capability anyone can post a push to, so log only its origin; the
        // instance is the identity, and stays out of a release log.
        Log.i(TAG, "onNewEndpoint")
        if (BuildConfig.DEBUG) Log.d(TAG, "onNewEndpoint instance=$instance host=${endpointHost(endpoint.url)}")
        val keys = endpoint.pubKeySet
        if (keys == null) {
            Log.w(TAG, "Endpoint has no Web Push keys — server can't encrypt; aborting")
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                register(context, deps(context), instance, endpoint.url, keys.auth, keys.pubKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Failures.log(TAG, "Registering the endpoint with the server", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    /**
     * Register [url], the endpoint the distributor announced for [instance],
     * with its Web Push keys [auth] and [p256dh], on the server held, for the
     * account bound: posted with that account's token, and the push account
     * the server answers kept under it.
     *
     * An endpoint announced for any other account is not posted, and nothing
     * is kept: the account switched away from stays registered with the
     * distributor, and a re-announcement of its endpoint, posted with the
     * bound account's token, would register it to that account and keep that
     * account's push account under the other's instance, which the other's
     * sign-out then removes. The other registers again when it is next bound
     * ([PushTransport]). The account is checked again once the token is
     * minted, which an account switched to meanwhile would have minted, and
     * once the server has answered, before anything is kept. Each check asks
     * for the session's account as well as the binding ([holds]).
     *
     * The removals the account owes ([PushAccountStore.owe]) are settled
     * first, while it is bound and before a registration that may replace
     * them.
     */
    internal suspend fun register(
        context: Context,
        deps: PushEntryPoint,
        instance: String,
        url: String,
        auth: String,
        p256dh: String,
    ) {
        val identity = deps.sessionManager().getBoundIdentity().orEmpty()
        if (identity.isBlank() || instance != identity || !deps.sessionManager().holds(identity)) {
            Log.i(TAG, "register: endpoint announced for an account not bound; not posting")
            return
        }
        try {
            settleRemovals(deps, instance)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "register: settling owed push account removals", e)
        }
        val server = deps.sessionManager().getServerUrlBlocking()
        // When the distributor's endpoint is on our own Mochi server,
        // send the path-only form so the server can take its in-process
        // WebSocket fast-path instead of POSTing RFC 8030 back to itself
        // (which would hit the still-stubbed inbound endpoint and 501).
        val endpointToSend = collapseLocalEndpoint(url, server)
        // Which server the user is on stays out of a release log.
        Log.i(TAG, "register: local=${endpointToSend != url}")
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "register: endpoint host=${endpointHost(url)} server=$server")
        }
        // The distributor re-announces the endpoint on every register
        // call, and PushTransport registers on every resume; post it only
        // when the server has not already accepted or refused it for
        // the account signed in, which the token below is minted for.
        val credential = RegistrationMemo.fingerprint(identity, endpointToSend, auth, p256dh)
        val store = RegistrationStore(context)
        val now = System.currentTimeMillis()
        val verdict = RegistrationMemo.judge(
            now, server, PushTransport.TRANSPORT_UNIFIEDPUSH, credential, store.last(), store.refusal()
        )
        if (verdict != RegistrationMemo.Verdict.REGISTER) {
            Log.i(TAG, "register: endpoint already ${verdict.name.lowercase()}; not re-posting")
            return
        }
        val token = deps.authRepository().fetchToken("notifications").getOrNull() ?: return
        if (!deps.sessionManager().holds(identity)) {
            Log.i(TAG, "register: the account bound changed as the token was minted; not posting")
            return
        }
        val answer = postPushRegister(
            deps.okHttpClient(),
            token,
            server = server,
            label = DeviceName.resolve(context),
            auth = auth,
            p256dh = p256dh,
            endpoint = endpointToSend,
            device = deps.deviceStore().id(),
        )
        // Switched away from as the endpoint was posted, the account keeps
        // neither the push account answered nor the memo of its registration,
        // which would stand while another account is bound. It registers
        // again when it is next bound.
        if (!deps.sessionManager().holds(identity)) {
            Log.i(TAG, "register: the account bound changed as the endpoint was posted; not keeping the answer")
            return
        }
        val registration = Registration(server, PushTransport.TRANSPORT_UNIFIEDPUSH, credential, now)
        when {
            answer.accepted -> {
                store.success(registration)
                if (answer.account != null) deps.pushAccountStore().store(instance, answer.account)
            }
            answer.refused -> {
                store.refuse(registration)
                Log.w(TAG, "/notifications/-/push/register refused ${answer.code}; not retrying for a day")
            }
        }
    }

    /** Host of [endpointUrl], for logging that must not carry the subscription id. */
    private fun endpointHost(endpointUrl: String): String =
        runCatching { android.net.Uri.parse(endpointUrl).host }.getOrNull() ?: "unparseable"

    override fun onUnregistered(context: Context, instance: String) {
        Log.i(TAG, "onUnregistered")
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                unregistered(deps(context), instance)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Failures.log(TAG, "Unregistering the endpoint from the server", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    /**
     * [instance]'s registration is gone from the distributor, so the push
     * account the server holds for it is owed a removal ([PushAccountStore.owe]),
     * settled at once while [instance] is the account bound, whose
     * credentials alone may remove it. Another account bound leaves it owed,
     * for the next time [instance] is bound ([settleRemovals]): sent with the
     * bound account's token, the removal would name [instance]'s push account
     * to an account that does not hold it.
     */
    internal suspend fun unregistered(deps: PushEntryPoint, instance: String) {
        if (!deps.pushAccountStore().owe(instance)) return
        settleRemovals(deps, instance)
    }

    override fun onRegistrationFailed(
        context: Context,
        reason: org.unifiedpush.android.connector.FailedReason,
        instance: String,
    ) {
        Log.w(TAG, "onRegistrationFailed reason=$reason")
    }

    override fun onMessage(context: Context, message: PushMessage, instance: String) {
        // The only authenticity gate on push content from a third-party
        // distributor: the connector calls this with decrypted = false after a
        // failed decrypt, so without the check anyone holding the endpoint URL
        // can post an arbitrary notification.
        if (!message.decrypted) {
            Log.w(TAG, "Push payload was not decrypted; ignoring")
            return
        }
        deliverPush(context, message.content, instance)
    }

    private fun postPushRegister(
        client: OkHttpClient,
        token: String,
        server: String,
        label: String,
        auth: String,
        p256dh: String,
        endpoint: String,
        device: String,
    ): Answer {
        val url = server.trimEnd('/') + "/notifications/-/push/register"
        val form = FormBody.Builder()
            .add("label", label)
            .add("auth", auth)
            .add("p256dh", p256dh)
            .add("endpoint", endpoint)
            .build()
        // The Device header binds the push account to this device, so a later
        // registration from the same phone replaces it rather than adding to it.
        // Held to [server]: the token is its account's, and the shared client
        // would send it to whichever server is chosen by then.
        val request = Request.Builder()
            .url(url)
            .post(form)
            .header("Authorization", "Bearer $token")
            .header("Device", device)
            .tag(Pinned::class.java, Pinned(server))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "/notifications/-/push/register returned ${resp.code}")
                return Answer(resp.code, null)
            }
            val body = resp.body?.string().orEmpty()
            val account = try {
                JSONObject(body).optJSONObject("data")?.optString("id")?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                Log.w(TAG, "Could not parse /notifications/-/push/register response")
                null
            }
            return Answer(resp.code, account)
        }
    }

    private companion object {
        const val TAG = "MochiPush"
    }
}

/**
 * Remove from the server held the push accounts [instance] owes removals of
 * ([PushAccountStore.owe]), with a notifications token minted for [instance]:
 * nothing is asked while another account is bound or the session is
 * another's ([holds]), nor posted once either has changed as the token was
 * minted, since the token is then the other account's. Each removal asks
 * again before it is posted, as another account may be switched to while the
 * last was, and goes to that server or nowhere ([Pinned]): the token is
 * [instance]'s on that server alone. Each is forgotten once the server says
 * it is gone, a 2xx or a 404; any other answer, or none, leaves it owed for
 * the next time [instance] is bound, when this runs again
 * ([MochiPushReceiver.register], [PushTransport.configure]).
 */
internal suspend fun settleRemovals(deps: PushEntryPoint, instance: String) {
    val sessions = deps.sessionManager()
    val store = deps.pushAccountStore()
    val owed = store.owed(instance)
    if (owed.isEmpty()) return
    if (instance.isBlank() || !sessions.holds(instance)) return
    val server = sessions.getServerUrlBlocking()
    val token = deps.authRepository().fetchToken("notifications").getOrNull() ?: return
    removeEach(deps.okHttpClient(), token, server, owed, proceed = { sessions.holds(instance) }) { account ->
        store.settled(instance, account)
    }
}

/**
 * Ask [server] to remove each push account of [accounts] with [token], while
 * [proceed] holds before each, and tell [gone] of each the server says is
 * gone: a 2xx, or a 404 for one it no longer holds. Any other answer, or
 * none, leaves it for the next time.
 */
internal suspend fun removeEach(
    client: OkHttpClient,
    token: String,
    server: String,
    accounts: Collection<String>,
    proceed: suspend () -> Boolean = { true },
    gone: (String) -> Unit,
) {
    for (account in accounts) {
        if (!proceed()) return
        val code = postPushAccountsRemove(client, token, server, account)
        if (code in 200..299 || code == 404) {
            gone(account)
        } else {
            Log.w("MochiPush", "/notifications/-/accounts/remove returned $code; kept for the next time")
        }
    }
}

/**
 * Whether [identity] is the account bound and the account the session held
 * signs in, the one a token minted now is for. An account switch keeps the
 * next account's session before it moves the binding
 * ([SessionManager.saveSession], then [SessionManager.setBoundAccount]): in
 * between, the binding still names the account switched away from, and push
 * work for it judged by the binding alone would be done with the next
 * account's credentials. The binding is read first, as a switch moves it last.
 */
internal suspend fun SessionManager.holds(identity: String): Boolean =
    getBoundIdentity() == identity && occupant().identity == identity

/**
 * Ask [server] to remove push account [accountId] with [token]; answers the
 * status. Held to [server] ([Pinned]): refused unsent once another is chosen.
 * A caller cancelled as it waits cancels the request, and hears the
 * cancellation rather than an answer.
 */
private suspend fun postPushAccountsRemove(client: OkHttpClient, token: String, server: String, accountId: String): Int {
    val url = server.trimEnd('/') + "/notifications/-/accounts/remove"
    val form = FormBody.Builder().add("id", accountId).build()
    val request = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer $token")
        .tag(Pinned::class.java, Pinned(server))
        .post(form)
        .build()
    val call = client.newCall(request)
    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) = response.use { continuation.resume(it.code) }
        })
    }
}
