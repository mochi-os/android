// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.content.Context
import android.util.Base64
import androidx.credentials.CreateCredentialResponse
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import org.mochios.android.R
import org.mochios.android.api.MochiError
import org.mochios.android.api.Pinned
import org.mochios.android.util.originOf
import org.mochios.android.util.sameServer

/**
 * The site a server's passkeys belong to, as the server names it: the host of
 * its address, without the port. Null for an address with no host.
 */
internal fun passkeySite(server: String): String? =
    runCatching { URI(server.trim()).host?.lowercase() }.getOrNull()?.takeIf { it.isNotEmpty() }

/**
 * Whether [named], the site a ceremony's options name (rp.id to make a
 * passkey, rpId to use one), is [server]'s own. A browser binds a passkey to
 * the page's site itself; this app may use the passkeys of every Mochi
 * server, so it must, or a server could hand on another server's ceremony
 * and sign in there as the user.
 */
internal fun passkeySiteMatches(named: JsonElement?, server: String): Boolean {
    val site = passkeySite(server) ?: return false
    val asked = named?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return false
    return asked.lowercase() == site
}

data class PasskeyCredentialResult(
    val id: String,
    val rawId: String,
    val type: String,
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String
)

/**
 * Each ceremony is judged by the site of `origin`, the server that answered
 * its options, as the answer itself names it ([originOf]): not the server
 * held when they were asked for, since another chosen before the request went
 * out has it sent there and answered from there, nor the one held when the
 * check runs. The caller sends the ceremony's finish to that origin or to none
 * ([org.mochios.android.api.Pinned]).
 *
 * [prompts] asks the user for the passkey: the device's Credential Manager,
 * or, in a test, one that answers.
 */
@Singleton
class PasskeyManager(
    private val sessionManager: SessionManager,
    private val prompts: Prompts,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        sessionManager: SessionManager,
    ) : this(sessionManager, Credentials(context))

    /**
     * The passkey prompts, as JSON in and out: [create] answers a
     * registration's options with its registrationResponseJson, [get] a
     * sign-in's with its authenticationResponseJson.
     */
    interface Prompts {
        suspend fun create(options: String): String

        suspend fun get(options: String): String
    }

    /** [Prompts] put to the device's Credential Manager. */
    private class Credentials(private val context: Context) : Prompts {
        private val manager = CredentialManager.create(context)

        override suspend fun create(options: String): String {
            val response: CreateCredentialResponse = manager.createCredential(
                context = context,
                request = CreatePublicKeyCredentialRequest(requestJson = options),
            )
            if (response !is CreatePublicKeyCredentialResponse) {
                throw IllegalStateException("Unexpected create-credential response: ${response.type}")
            }
            return response.registrationResponseJson
        }

        override suspend fun get(options: String): String {
            val option = GetPublicKeyCredentialOption(requestJson = options)
            val response: GetCredentialResponse = manager.getCredential(
                context = context,
                request = GetCredentialRequest(credentialOptions = listOf(option)),
            )
            val credential = response.credential
            if (credential !is PublicKeyCredential) {
                throw IllegalStateException("Expected PublicKeyCredential but got ${credential.type}")
            }
            return credential.authenticationResponseJson
        }
    }

    /**
     * Refuse a ceremony that names any site but [origin]'s own, [origin]
     * being the server that answered its options; and one whose server is no
     * longer the one held, before the user is asked for a passkey whose answer
     * would not be sent.
     */
    private fun admit(named: JsonElement?, origin: String) {
        if (!passkeySiteMatches(named, origin)) {
            throw MochiError.Local(R.string.error_passkey_site)
        }
        if (!sameServer(origin, sessionManager.server.value)) throw Pinned.Refused()
    }

    /**
     * WebAuthn registration ceremony. Takes the `passkey/register/begin`
     * options JSON and returns the registrationResponseJson to post as
     * `credential` to `passkey/register/finish`.
     */
    suspend fun register(options: JsonObject, origin: String): String {
        admit(options.get("rp")?.takeIf { it.isJsonObject }?.asJsonObject?.get("id"), origin)
        return prompts.create(options.toString())
    }

    suspend fun authenticate(options: JsonObject, origin: String): PasskeyCredentialResult {
        return extractCredential(getCredential(options, origin))
    }

    /**
     * WebAuthn assertion ceremony; returns the authenticationResponseJson that
     * step-up `passkey/verify/finish` takes as `assertion`.
     */
    suspend fun authenticateRaw(options: JsonObject, origin: String): String = getCredential(options, origin)

    /** The authenticationResponseJson for the sign-in [options], once they are admitted. */
    private suspend fun getCredential(options: JsonObject, origin: String): String {
        admit(options.get("rpId"), origin)
        return prompts.get(options.toString())
    }

    private fun extractCredential(answer: String): PasskeyCredentialResult {
        val responseJson = com.google.gson.JsonParser.parseString(answer).asJsonObject

        val id = responseJson.get("id").asString
        val rawId = responseJson.get("rawId").asString
        val type = responseJson.get("type").asString

        val responseObj = responseJson.getAsJsonObject("response")
        val clientDataJSON = responseObj.get("clientDataJSON").asString
        val authenticatorData = responseObj.get("authenticatorData").asString
        val signature = responseObj.get("signature").asString

        return PasskeyCredentialResult(
            id = id,
            rawId = rawId,
            type = type,
            clientDataJSON = clientDataJSON,
            authenticatorData = authenticatorData,
            signature = signature
        )
    }
}
