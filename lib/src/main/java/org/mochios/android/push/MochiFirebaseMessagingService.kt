// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.Base64

private const val TAG = "MochiFcm"

/**
 * The fields an FCM message carries. A server holding this device's keys
 * ([FcmKeys]) seals them (RFC 8291) into the one field `encrypted`,
 * base64url, so Google relays ciphertext; a registration an earlier build
 * made without keys is sent them as the message's data. [held] says whether
 * the device holds keys, and [open] answers the plaintext, or null when it
 * holds none. Null for a sealed message that will not open, and for one that
 * is not sealed on a device that holds keys: every registration such a device
 * makes gives the server its keys, and the server seals every message to a
 * registration that holds them, so a message in the clear did not come from
 * the user's server, and the seal is all that ties one to it.
 */
internal fun fcmFields(data: Map<String, String>, held: Boolean, open: (ByteArray) -> ByteArray?): Map<String, String>? {
    val sealed = data["encrypted"] ?: run {
        if (!held) return data
        Log.w(TAG, "FCM message is not sealed, though this device holds keys")
        return null
    }
    val plain = try {
        open(Base64.getUrlDecoder().decode(sealed))
    } catch (e: Exception) {
        Log.w(TAG, "FCM message did not open: ${e.message}")
        return null
    }
    if (plain == null) {
        Log.w(TAG, "FCM message is sealed, but this device holds no keys")
        return null
    }
    return pushFields(plain)
}

/**
 * Receives FCM messages. The server sends the UnifiedPush payload's fields
 * (`app`, `link`, `title`, `body`, `tag`, `id`, or `sync`), sealed to this
 * device's keys ([fcmFields]), so both transports deliver through
 * [deliverPush]. FCM is registered for the signed-in account alone, so a
 * message names no account.
 */
class MochiFirebaseMessagingService : FirebaseMessagingService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun deps(): PushEntryPoint =
        EntryPointAccessors.fromApplication(applicationContext, PushEntryPoint::class.java)

    override fun onMessageReceived(message: RemoteMessage) {
        val keys = FcmKeys(applicationContext)
        val fields = fcmFields(message.data, keys.held(), keys::open) ?: return
        deliverPush(applicationContext, fields, null)
    }

    override fun onRegistered(installationId: String) {
        Log.i(TAG, "FCM installation registered")
        scope.launch {
            val deps = deps()
            // Auto-init re-registers on the next start after a sign-out's
            // unregister() and fires this callback. Registering it would
            // re-subscribe the device we signed out of, so skip when there's
            // no session.
            if (!deps.sessionManager().isAuthenticated.first()) {
                Log.i(TAG, "No active session; skipping FCM registration")
                return@launch
            }
            val server = deps.sessionManager().getServerUrlBlocking()
            if (server.isBlank()) {
                Log.w(TAG, "No server bound; skipping FCM registration")
                return@launch
            }
            FcmRegistrar.register(applicationContext, deps.okHttpClient(), server, installationId)
        }
    }
}
