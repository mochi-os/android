// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.mochios.android.api.Pinned
import org.mochios.android.util.Failures
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Per-server Firebase initialization from the config `push/setup` returns. Uses
 * the default [FirebaseApp] because FirebaseMessaging only exposes
 * getInstance() against it; switching servers tears it down and re-initializes.
 *
 * Registers by Firebase Installation ID (FID), the replacement for FCM
 * registration tokens. The manifest's `firebase_messaging_installation_id_enabled`
 * flag turns this on, and with it set the token APIs throw.
 */
object FcmRegistrar {

    private const val TAG = "MochiFcmRegistrar"

    private val registerMutex = Mutex()

    /**
     * How a registration ended. FRESH and REFUSED made no request: the memo
     * answered. UNBOUND made none either: no account was bound to register
     * for, and the configure once one is registers it. FAILED is transient
     * (Firebase, network, a 5xx) and carries no memo, so the next configure
     * tries again.
     */
    enum class Outcome { REGISTERED, FRESH, UNBOUND, REFUSED, FAILED }

    data class FirebaseConfig(
        val projectId: String,
        val applicationId: String,
        val apiKey: String,
        val messagingSenderId: String,
    )

    suspend fun connect(
        context: Context,
        client: OkHttpClient,
        server: String,
        config: FirebaseConfig,
    ): Outcome {
        val firebaseApp = try {
            initIfNeeded(context, config)
        } catch (e: Exception) {
            Log.w(TAG, "Firebase init failed: ${e.message}")
            return Outcome.FAILED
        }

        // register() reuses the existing FID, so the ID read afterwards is the
        // one FCM now delivers to.
        val installationId = try {
            FirebaseMessaging.getInstance().awaitRegister()
            FirebaseInstallations.getInstance().awaitId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "FCM registration failed: ${e.message}")
            return Outcome.FAILED
        }

        return register(context, client, server, installationId)
    }

    /**
     * Register or refresh this installation with the server, resolving the
     * device name itself so [MochiFirebaseMessagingService.onRegistered] can
     * reuse it.
     *
     * Serialized: [connect] and [MochiFirebaseMessagingService.onRegistered]
     * both land here for the same installation, and the one that waits reads
     * the memo the other just wrote instead of posting a second time.
     */
    suspend fun register(
        context: Context,
        client: OkHttpClient,
        server: String,
        installationId: String,
    ): Outcome = registerMutex.withLock {
        registerLocked(context, client, server, installationId)
    }

    private suspend fun registerLocked(
        context: Context,
        client: OkHttpClient,
        server: String,
        installationId: String,
    ): Outcome = registerFor(
        EntryPointAccessors.fromApplication(context.applicationContext, PushEntryPoint::class.java),
        context,
        client,
        server,
        installationId,
    )

    /**
     * [registerWith] for the account bound as it begins, with [deps]: the
     * push account the server answers is kept under that account, never
     * under one bound by the time the answer comes, whose sign-out would
     * then remove it while the account it belongs to found nothing to
     * remove. Switched away from as the installation was posted, or with the
     * session another's ([holds]), the account keeps neither the push
     * account nor the memo of its registration, which would stand while
     * another account is bound. It registers again when it is next bound.
     *
     * With no account bound nothing is posted ([Outcome.UNBOUND]), as
     * UnifiedPush registers nothing then ([PushTransport]): the server would
     * hold a push account for the session's account that no account's
     * sign-out knows to remove. The configure once one is bound registers it.
     */
    internal suspend fun registerFor(
        deps: PushEntryPoint,
        context: Context,
        client: OkHttpClient,
        server: String,
        installationId: String,
        keys: () -> FcmKeys.Public? = { publicKeys(context) },
    ): Outcome {
        val sessions = deps.sessionManager()
        val identity = sessions.getBoundIdentity().orEmpty()
        if (identity.isBlank()) {
            Log.i(TAG, "No account bound; not registering the FCM installation yet")
            return Outcome.UNBOUND
        }
        return registerWith(
            context,
            client,
            server,
            installationId,
            identity = identity,
            token = { deps.authRepository().fetchToken("notifications").getOrNull() },
            device = { deps.deviceStore().id() },
            accepted = { account ->
                // Keep the account id: sign-out hands it to
                // `/notifications/-/accounts/remove` so the server stops pushing to
                // this device. Keyed by identity, matching the UnifiedPush path.
                deps.pushAccountStore().store(identity, account)
            },
            current = { sessions.holds(identity) },
            keys = keys,
        )
    }

    /**
     * [registerLocked] with its dependencies given: [identity] is the account
     * signed in, which [token] mints the notifications app token for, [device]
     * is this phone's device id, [accepted] keeps the push account id the
     * server answers with, [current] says once the server has answered
     * whether [identity] is still the account signed in, and [keys] gives
     * this device's Web Push keys. An answer [current] says came for an
     * account signed in no longer is kept neither by [accepted] nor in the
     * memo; the outcome is still what the server said.
     *
     * A device without keys does not register: the server would send its
     * notifications through Google in the clear. [Outcome.FAILED] sends the
     * caller to UnifiedPush, which unregisters this installation, so a
     * registration an earlier build made without keys is retired too.
     */
    internal suspend fun registerWith(
        context: Context,
        client: OkHttpClient,
        server: String,
        installationId: String,
        identity: String = "",
        token: suspend () -> String?,
        device: () -> String,
        accepted: suspend (String) -> Unit,
        current: suspend () -> Boolean = { true },
        keys: () -> FcmKeys.Public? = { publicKeys(context) },
    ): Outcome {
        val held = keys() ?: run {
            Log.w(TAG, "FCM keys unavailable; not registering for FCM")
            return Outcome.FAILED
        }

        // The memo: an unchanged FID and keys were registered on an earlier
        // resume, or were refused and re-posting them would only be refused
        // again. The keys are part of it, so a build that first has them
        // registers them once over a memo of the FID alone. So is the
        // account: the FID and keys are the phone's, the same for every
        // account on this server, and another account switched to would be
        // judged registered and its registration never posted.
        val credential = RegistrationMemo.fingerprint(identity, installationId, held.auth, held.p256dh)
        val store = RegistrationStore(context)
        val now = System.currentTimeMillis()
        when (RegistrationMemo.judge(now, server, PushTransport.TRANSPORT_FCM, credential, store.last(), store.refusal())) {
            RegistrationMemo.Verdict.FRESH -> {
                Log.i(TAG, "FCM installation already registered; not re-posting")
                return Outcome.FRESH
            }
            RegistrationMemo.Verdict.REFUSED -> {
                Log.i(TAG, "FCM registration was refused recently; not retrying")
                return Outcome.REFUSED
            }
            RegistrationMemo.Verdict.REGISTER -> {}
        }

        return try {
            val answer = postRegisterFcm(
                client,
                server,
                token() ?: error("Could not mint notifications app token"),
                installationId,
                label = DeviceName.resolve(context),
                device = device(),
                keys = held,
            )
            val registration = Registration(server, PushTransport.TRANSPORT_FCM, credential, now)
            val kept = current()
            if (!kept) Log.i(TAG, "The account signed in changed as the FCM installation was posted; not keeping the answer")
            when {
                answer.accepted -> {
                    if (kept) {
                        answer.account?.let { account -> accepted(account) }
                        store.success(registration)
                    }
                    Log.i(TAG, "Registered FCM installation")
                    Outcome.REGISTERED
                }
                answer.refused -> {
                    // Ours to fix, not to retry: an ID the server will not take,
                    // or a wire format this build no longer shares with it.
                    if (kept) store.refuse(registration)
                    Log.w(TAG, "/notifications/-/push/register/fcm refused ${answer.code}; not retrying for a day")
                    Outcome.REFUSED
                }
                else -> {
                    Log.w(TAG, "/notifications/-/push/register/fcm returned ${answer.code}")
                    Outcome.FAILED
                }
            }
        } catch (e: CancellationException) {
            // A registration cancelled as its token is minted ends there:
            // taken as a failure, its caller would go on to UnifiedPush.
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "Posting the FCM installation to the server", e)
            Outcome.FAILED
        }
    }

    /**
     * This device's Web Push keys for FCM ([FcmKeys]), made on first use: the
     * server seals every message to them, and [fcmFields] opens it. Null when
     * they cannot be stored, and the device then does not register for FCM.
     */
    private fun publicKeys(context: Context): FcmKeys.Public? = try {
        FcmKeys(context).public()
    } catch (e: Exception) {
        Log.w(TAG, "FCM keys unavailable: ${e.message}")
        null
    }

    /**
     * Tear down on logout / server switch. The installation stays deliverable
     * on Google's side until unregistered, so drop it and the FirebaseApp too,
     * and the keys, so the next server or account is given new ones.
     */
    suspend fun disconnect(context: Context) {
        try {
            FcmKeys(context).delete()
        } catch (e: Exception) {
            Log.w(TAG, "FCM keys not deleted: ${e.message}")
        }
        val app = try {
            FirebaseApp.getInstance()
        } catch (_: IllegalStateException) {
            return
        }
        try {
            FirebaseMessaging.getInstance().awaitUnregister()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "FCM unregister failed: ${e.message}")
        }
        try {
            app.delete()
        } catch (_: Exception) { /* idempotent */
        }
    }

    private fun initIfNeeded(context: Context, config: FirebaseConfig): FirebaseApp {
        val existing = try {
            FirebaseApp.getInstance()
        } catch (_: IllegalStateException) {
            null
        }
        if (existing != null) {
            if (existing.options.projectId == config.projectId) return existing
            // Different project — tear down so initializeApp below replaces it.
            existing.delete()
        }
        val options = FirebaseOptions.Builder()
            .setProjectId(config.projectId)
            .setApplicationId(config.applicationId)
            .setApiKey(config.apiKey)
            .setGcmSenderId(config.messagingSenderId)
            .build()
        return FirebaseApp.initializeApp(context, options)
    }

    private suspend fun FirebaseMessaging.awaitRegister(): Unit =
        suspendCancellableCoroutine { cont ->
            register().addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { error -> cont.resumeWithException(error) }
        }

    private suspend fun FirebaseMessaging.awaitUnregister(): Unit =
        suspendCancellableCoroutine { cont ->
            unregister().addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { error -> cont.resumeWithException(error) }
        }

    private suspend fun FirebaseInstallations.awaitId(): String =
        suspendCancellableCoroutine { cont ->
            id.addOnSuccessListener { fid -> cont.resume(fid) }
                .addOnFailureListener { error -> cont.resumeWithException(error) }
        }

    /**
     * The status the server answered, with the push account id when it
     * accepted. Held to [server] ([Pinned]): the token is its account's, and
     * the shared client would send it to whichever server is chosen by then.
     */
    private fun postRegisterFcm(
        client: OkHttpClient,
        server: String,
        appToken: String,
        installationId: String,
        label: String,
        device: String,
        keys: FcmKeys.Public,
    ): Answer {
        // The FID goes in `token` as well as `installation`: FCM's send API
        // accepts an FID in its `token` field while it moves to `fid`, so a
        // server that still sends by token keeps delivering.
        val json = JSONObject()
            .put("token", installationId)
            .put("installation", installationId)
            .put("label", label)
            // The keys the server seals messages to; a server that predates
            // them ignores them and sends plain fields, which fcmFields still
            // reads.
            .put("auth", keys.auth)
            .put("p256dh", keys.p256dh)
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val url = server.trimEnd('/') + "/notifications/-/push/register/fcm"
        // The Device header binds the push account to this device, so a later
        // registration from the same phone replaces it rather than adding to it.
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $appToken")
            .header("Device", device)
            .post(body)
            .tag(Pinned::class.java, Pinned(server))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return Answer(resp.code, null)
            val raw = resp.body.string()
            val account = try {
                JSONObject(raw).optJSONObject("data")
                    ?.optString("id")
                    ?.takeIf { id -> id.isNotBlank() }
            } catch (_: Exception) {
                Log.w(TAG, "Could not parse /notifications/-/push/register/fcm response")
                null
            }
            return Answer(resp.code, account)
        }
    }
}
