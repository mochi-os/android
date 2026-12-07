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
 * Each ceremony is judged by the site of `server`, the server its options came
 * from, which the caller reads ([server]) before asking for them: read when
 * the check runs, the server held may be another, the account having been
 * switched in between.
 */
@Singleton
class PasskeyManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val sessionManager: SessionManager,
) {
    private val credentialManager = CredentialManager.create(context)

    /** The server held now: capture this before asking for a ceremony's options. */
    fun server(): String = sessionManager.server.value

    /** Refuse a ceremony that names any site but [server]'s own. */
    private fun requireSite(named: JsonElement?, server: String) {
        if (!passkeySiteMatches(named, server)) {
            throw MochiError.Local(R.string.error_passkey_site)
        }
    }

    /**
     * WebAuthn registration ceremony. Takes the `passkey/register/begin`
     * options JSON and returns the registrationResponseJson to post as
     * `credential` to `passkey/register/finish`.
     */
    suspend fun register(options: JsonObject, server: String): String {
        requireSite(options.get("rp")?.takeIf { it.isJsonObject }?.asJsonObject?.get("id"), server)
        val request = CreatePublicKeyCredentialRequest(requestJson = options.toString())
        val response: CreateCredentialResponse = credentialManager.createCredential(
            context = context,
            request = request,
        )
        if (response !is CreatePublicKeyCredentialResponse) {
            throw IllegalStateException("Unexpected create-credential response: ${response.type}")
        }
        return response.registrationResponseJson
    }

    suspend fun authenticate(options: JsonObject, server: String): PasskeyCredentialResult {
        return extractCredential(getCredential(options, server))
    }

    /**
     * WebAuthn assertion ceremony; returns the authenticationResponseJson that
     * step-up `passkey/verify/finish` takes as `assertion`.
     */
    suspend fun authenticateRaw(options: JsonObject, server: String): String {
        val response = getCredential(options, server)
        val credential = response.credential
        if (credential !is PublicKeyCredential) {
            throw IllegalStateException("Expected PublicKeyCredential but got ${credential.type}")
        }
        return credential.authenticationResponseJson
    }

    private suspend fun getCredential(options: JsonObject, server: String): GetCredentialResponse {
        requireSite(options.get("rpId"), server)
        val publicKeyOption = GetPublicKeyCredentialOption(requestJson = options.toString())
        val request = GetCredentialRequest(credentialOptions = listOf(publicKeyOption))
        return credentialManager.getCredential(context = context, request = request)
    }

    private fun extractCredential(response: GetCredentialResponse): PasskeyCredentialResult {
        val credential = response.credential
        if (credential !is PublicKeyCredential) {
            throw IllegalStateException("Expected PublicKeyCredential but got ${credential.type}")
        }

        val responseJson = com.google.gson.JsonParser.parseString(
            credential.authenticationResponseJson
        ).asJsonObject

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
