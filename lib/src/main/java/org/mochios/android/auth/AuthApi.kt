// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import org.mochios.android.api.Pinned
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Tag

data class BeginResponse(
    val allowed: List<String> = emptyList(),
    @SerializedName("has_passkey") val hasPasskey: Boolean = false,
    val oauth: Boolean = false
)

data class CodeResponse(
    val success: Boolean = false
)

data class VerifyResponse(
    @SerializedName("has_identity") val hasIdentity: Boolean = true,
    val name: String? = null,
    val mfa: Boolean? = null,
    val partial: String? = null,
    val remaining: List<String>? = null,
    /**
     * An exchange's answer for a sign-in with a Mastodon or Bluesky account
     * nobody holds yet: [network] names the network, and [token] the pending
     * identity, which the login that follows carries so it joins the user it
     * proves. No session is made.
     */
    val pending: Boolean? = null,
    val network: String? = null,
    val token: String? = null,
    /**
     * A completed login's answer, where it carried a pending identity's
     * [token]: whether the identity joined the user it proved. False when it
     * had expired or been spent, or another user holds it; the login is made
     * all the same. Null when none was carried.
     */
    val joined: Boolean? = null,
    /**
     * Beside [mfa], where the emailed code remains: why the server sent none
     * (too_many_codes, unable_to_send, email_disabled, signup_disabled,
     * invalid_email). Null when one was sent, or by a server that does not say.
     */
    val code: String? = null
)

data class PasskeyBeginResponse(
    val options: JsonObject = JsonObject(),
    val ceremony: String = ""
)

data class IdentityResponse(
    val success: Boolean = false
)

data class IdentityInfoResponse(
    val user: IdentityUserNode = IdentityUserNode(),
    val identity: IdentityEntityNode? = null
)

data class IdentityUserNode(
    val email: String = "",
    val name: String = "",
    /** Account lifecycle status. "closing" means the account is soft-deleted
     *  and pending purge; the app routes such sessions to the reactivation
     *  interstitial. */
    val status: String = "",
    /** Unix-seconds purge deadline when [status] is "closing". */
    val purge: Long = 0
)

data class IdentityEntityNode(
    val id: String = "",
    val name: String = "",
    val privacy: String = "",
    val fingerprint: String = ""
)

data class MethodsResponse(
    val email: Boolean = false,
    val passkey: Boolean = false,
    val recovery: Boolean = false,
    val signup: Boolean = false,
    val oauth: Map<String, Boolean> = emptyMap()
)

data class OAuthBeginRequest(
    val mode: String = "mobile",
    val scheme: String,
    val challenge: String,
    /** Attach the OAuth identity to the current session's user instead of signing
     *  in. Requires a Bearer token and a step-up proof in [token]. */
    val link: Boolean = false,
    /** Post-link browser redirect. Discarded for a custom scheme: core's
     *  redirect_local keeps only paths starting with a single "/". */
    val target: String = "",
    /** Step-up re-authentication proof, required by the server when [link] is
     *  true and ignored otherwise (signing in is not a credential change). */
    val token: String = "",
    /** The account's server, for a sign-in with a Mastodon account. */
    val server: String? = null,
    /** The account's handle, for a sign-in with a Bluesky account. */
    val handle: String? = null,
    /** True when the sign-in is adding a pending network identity to the account ([CodeRequest]). */
    val join: Boolean? = null
)

data class OAuthBeginResponse(
    val url: String = "",
    /**
     * Single-use value the server echoes on the deep-link return, so this
     * client can tell its own return from one delivered by another app.
     * Mobile mode only, and null against a server that predates it.
     */
    val nonce: String? = null
)

data class OAuthExchangeRequest(
    val code: String,
    val verifier: String,
    /** A pending network identity's token, for a sign-in to join ([VerifyResponse.token]). */
    val network: String? = null,
    /** The verifier [network] is bound to. */
    val proof: String? = null
)

/** What the exchange returns for a LINK ceremony: the provider now attached. */
data class OAuthLinkResponse(
    val linked: String = ""
)

/** What a grant exchange lands: the capability, on the account it names. */
data class OAuthGrantResponse(
    val granted: String = "",
    val account: String = ""
)

// Request bodies. A login's [network] is the token of a pending network
// identity ([VerifyResponse.token]), which the login joins to the user it
// proves, and its [proof] the verifier that token is bound to: the one the
// exchange that answered the token proved ([OAuthExchangeRequest.verifier]);
// both null when the app holds none. Its [join] is true when the user's own
// sign-in is adding the pending identity to their account, and left out
// otherwise: the server joins the pending identity a browser holds to a
// login that asks for it alone.
data class EmailRequest(val email: String)
data class CodeRequest(val code: String, val network: String? = null, val proof: String? = null, val join: Boolean? = null)
data class TotpRequest(val email: String, val code: String, val network: String? = null, val proof: String? = null, val join: Boolean? = null)
data class MfaRequest(
    val partial: String,
    @SerializedName("email_code") val emailCode: String? = null,
    @SerializedName("totp_code") val totpCode: String? = null,
    val network: String? = null,
    val proof: String? = null,
    val join: Boolean? = null
)
data class PasskeyFinishRequest(
    val ceremony: String,
    val id: String,
    val rawId: String,
    val type: String,
    val response: PasskeyResponseData,
    val network: String? = null,
    val proof: String? = null,
    val join: Boolean? = null
)
data class PasskeyResponseData(
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String
)
data class IdentityRequest(val name: String, val privacy: String = "public")
data class RecoveryRequest(val username: String, val code: String, val network: String? = null, val proof: String? = null, val join: Boolean? = null)

interface AuthApi {

    @POST("_/auth/begin")
    suspend fun begin(@Body body: EmailRequest): Response<BeginResponse>

    @POST("_/auth/code")
    suspend fun requestCode(@Body body: EmailRequest): Response<CodeResponse>

    @POST("_/auth/verify")
    suspend fun verify(@Body body: CodeRequest): Response<VerifyResponse>

    @POST("_/auth/totp")
    suspend fun verifyTotp(@Body body: TotpRequest): Response<VerifyResponse>

    @POST("_/auth/methods")
    suspend fun completeMfa(@Body body: MfaRequest): Response<VerifyResponse>

    @POST("_/auth/passkey/begin")
    suspend fun passkeyBegin(): Response<PasskeyBeginResponse>

    /** Sent to [pinned]'s server, the one that began the ceremony, or to none. */
    @POST("_/auth/passkey/finish")
    suspend fun passkeyFinish(@Body body: PasskeyFinishRequest, @Tag pinned: Pinned): Response<VerifyResponse>

    @POST("_/identity")
    suspend fun createIdentity(@Body body: IdentityRequest): Response<IdentityResponse>

    @GET("_/identity")
    suspend fun getIdentity(): Response<IdentityInfoResponse>

    @GET("_/auth/methods")
    suspend fun getAvailableMethods(): Response<MethodsResponse>

    @POST("_/auth/recovery")
    suspend fun verifyRecoveryCode(@Body body: RecoveryRequest): Response<VerifyResponse>

    @POST("_/auth/oauth/{provider}/begin")
    suspend fun oauthBegin(
        @retrofit2.http.Path("provider") provider: String,
        @Body body: OAuthBeginRequest
    ): Response<OAuthBeginResponse>

    /**
     * A link's begin, carrying a step-up proof: sent to [pinned]'s server,
     * the one that issued the proof, or to none.
     */
    @POST("_/auth/oauth/{provider}/begin")
    suspend fun oauthBeginAuthorised(
        @retrofit2.http.Path("provider") provider: String,
        @retrofit2.http.Header("Authorization") authorization: String,
        @Body body: OAuthBeginRequest,
        @Tag pinned: Pinned,
    ): Response<OAuthBeginResponse>

    @POST("_/auth/oauth/exchange")
    suspend fun oauthExchange(@Body body: OAuthExchangeRequest): Response<VerifyResponse>

    /**
     * Exchange for a LINK ceremony. The Bearer is required: the server writes
     * the link only for the user it names.
     */
    @POST("_/auth/oauth/exchange")
    suspend fun oauthExchangeLink(
        @retrofit2.http.Header("Authorization") authorization: String,
        @Body body: OAuthExchangeRequest
    ): Response<OAuthLinkResponse>

    /**
     * Exchange for a GRANT ceremony, a capability granted to a connected
     * account. The Bearer is required: the server lands the grant only for the
     * user it names.
     */
    @POST("_/auth/oauth/exchange")
    suspend fun oauthExchangeGrant(
        @retrofit2.http.Header("Authorization") authorization: String,
        @Body body: OAuthExchangeRequest
    ): Response<OAuthGrantResponse>

    /** Cancel a pending self-service closure, reactivating the account. */
    @POST("_/auth/close/cancel")
    suspend fun cancelClose(): Response<Unit>
}
