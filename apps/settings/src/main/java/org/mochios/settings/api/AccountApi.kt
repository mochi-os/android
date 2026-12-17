// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.api

import com.google.gson.annotations.SerializedName
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.ResponseBody
import org.mochios.android.api.Pinned
import org.mochios.android.api.Slow
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Query
import retrofit2.http.Streaming
import retrofit2.http.Tag
import javax.inject.Singleton

// ---------- Shared ----------

/** Generic `{ "ok": true }` envelope used by mutate endpoints across all
 *  settings APIs. Lives here because AccountApi defines the largest set of
 *  endpoints that return it; SessionsApi imports from here. */
data class OkResponse(val ok: Boolean = false)

/** Step-up re-authentication result. A verify returns `token` once every
 *  required factor is satisfied, otherwise `remaining` lists the factors still
 *  outstanding. The TOTP verify endpoint doubles as the enrolment confirm and
 *  then returns `ok` instead. */
data class StepUpResponse(
    val token: String? = null,
    val remaining: List<String>? = null,
    val ok: Boolean? = null,
    /** Recovery codes an authenticator enrolment made, where nothing else
     *  would open the account once wrong codes lock it. Shown this once. */
    val codes: List<String>? = null,
)

/** What the OAuth step-up begin action answers: the consent to open and, when
 *  the begin named the app's scheme, the nonce its deep-link return carries. */
data class UrlResponse(val url: String = "", val nonce: String? = null)

// ---------- Identity ----------

data class IdentityResponse(
    @SerializedName("entity") val entity: String = "",
    @SerializedName("fingerprint") val fingerprint: String = "",
    @SerializedName("username") val username: String = "",
    @SerializedName("name") val name: String = "",
    @SerializedName("privacy") val privacy: String = "private",
    @SerializedName("role") val role: String = "",
)

// ---------- Login methods (per-method tri-state) ----------

/** Per-method state plus the operator policy and credential availability, so
 *  the UI can grey out options the user can't pick. Mirrors the web
 *  MethodInfo. `state`/`system` are one of disabled/allowed/required. */
data class MethodInfo(
    val state: String = "disabled",
    val system: String = "allowed",
    val available: Boolean = false,
)

/** `required` names the factors a step-up must re-verify, which a run of wrong
 *  authenticator codes raises above what the states say; null from a core
 *  that does not send it. */
data class MethodsResponse(
    val methods: Map<String, MethodInfo> = emptyMap(),
    val required: List<String>? = null,
)

// ---------- Passkeys ----------

/**
 * A passkey on the account. [transports] are the credential's WebAuthn
 * transports as the server sends them, one comma-separated string such as
 * `hybrid,internal`.
 */
data class Passkey(
    val id: String = "",
    val name: String = "",
    val transports: String = "",
    val created: Long = 0,
    @SerializedName("last_used") val lastUsed: Long = 0,
)

data class PasskeysResponse(val passkeys: List<Passkey> = emptyList())

/** Server returns the WebAuthn ceremony options plus an opaque ceremony token
 *  the client must echo back to `register/finish` (or `verify/finish`).
 *  `options` is the PublicKey...Options JSON the CredentialManager consumes. */
data class PasskeyCeremony(
    val ceremony: String = "",
    val options: com.google.gson.JsonObject = com.google.gson.JsonObject(),
)

// ---------- TOTP ----------

data class TotpStatus(val enabled: Boolean = false)

data class TotpSetupResponse(
    val secret: String = "",
    val url: String = "",
    val issuer: String = "",
    val domain: String = "",
)

// ---------- Recovery codes ----------

data class RecoveryCountResponse(val count: Int = 0)

data class RecoveryGenerateResponse(val codes: List<String> = emptyList())

// ---------- OAuth identities ----------

data class OAuthIdentity(
    val provider: String = "",
    val email: String = "",
    val name: String = "",
    val created: Long = 0,
    val used: Long = 0,
    /** Whether the server can confirm the user's identity through it; null from a core that does not say. */
    val verify: Boolean? = null,
    /** For a network's sign-in, the address of the linked account it signs in with; empty otherwise. */
    val account: String = "",
)

data class OAuthIdentitiesResponse(val identities: List<OAuthIdentity> = emptyList())

/** Self-service account closure result: the unix-seconds timestamp at which
 *  the soft-deleted account will be hard-purged. */
data class CloseResponse(val purge: Long = 0)

/**
 * How a data export stands: `building`, `ready` with the bundle's [file],
 * which the client streams through the export/download action, `failed` with
 * the server's translated [error], or `none`. An older server answers the
 * export with [filename] alone, once the bundle is built.
 */
data class ExportResponse(
    val state: String = "",
    val file: String = "",
    val filename: String = "",
    val error: String = "",
)

// ---------- Retrofit ----------

interface AccountApi {
    // Identity
    @GET("settings/-/user/account/identity")
    suspend fun getIdentity(): Response<IdentityResponse>

    @FormUrlEncoded
    @POST("settings/-/user/account/identity/update")
    suspend fun updateIdentity(
        @Field("name") name: String? = null,
        @Field("privacy") privacy: String? = null,
    ): Response<Map<String, Any>>

    // Login methods
    @GET("settings/-/user/account/methods")
    suspend fun getMethods(): Response<MethodsResponse>

    /**
     * Set one method's state. Gated on step-up re-authentication: sent to
     * [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/methods/set")
    suspend fun configureMethod(
        @Field("token") token: String,
        @Field("method") method: String,
        @Field("state") state: String,
        @Tag pinned: Pinned,
    ): Response<OkResponse>

    // Passkeys
    @GET("settings/-/user/account/passkeys")
    suspend fun listPasskeys(): Response<PasskeysResponse>

    @POST("settings/-/user/account/passkey/register/begin")
    suspend fun beginPasskeyRegister(): Response<PasskeyCeremony>

    /**
     * Complete passkey registration. Gated on step-up re-authentication. Sent
     * to [pinned]'s server, the one that began the ceremony, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/passkey/register/finish")
    suspend fun finishPasskeyRegister(
        @Field("token") token: String,
        @Field("ceremony") ceremony: String,
        @Field("credential") credential: String,
        @Field("name") name: String,
        @Tag pinned: Pinned,
    ): Response<OkResponse>

    @FormUrlEncoded
    @POST("settings/-/user/account/passkey/rename")
    suspend fun renamePasskey(
        @Field("id") id: String,
        @Field("name") name: String,
    ): Response<OkResponse>

    /**
     * Delete a passkey. Gated on step-up re-authentication: sent to
     * [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/passkey/delete")
    suspend fun deletePasskey(
        @Field("token") token: String,
        @Field("id") id: String,
        @Tag pinned: Pinned,
    ): Response<OkResponse>

    // TOTP
    @GET("settings/-/user/account/totp")
    suspend fun getTotp(): Response<TotpStatus>

    /**
     * Begin authenticator enrolment. Gated on step-up re-authentication:
     * sent to [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/totp/setup")
    suspend fun setupTotp(@Field("token") token: String, @Tag pinned: Pinned): Response<TotpSetupResponse>

    /** Confirm enrolment (returns ok) or re-verify as a step-up factor
     *  (returns token/remaining). */
    @FormUrlEncoded
    @POST("settings/-/user/account/totp/verify")
    suspend fun verifyTotp(@Field("code") code: String): Response<StepUpResponse>

    /**
     * Turn the authenticator off. Gated on step-up re-authentication: sent
     * to [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/totp/disable")
    suspend fun disableTotp(@Field("token") token: String, @Tag pinned: Pinned): Response<OkResponse>

    // Recovery codes
    @GET("settings/-/user/account/recovery")
    suspend fun recoveryCount(): Response<RecoveryCountResponse>

    /**
     * Make a new set of recovery codes. Gated on step-up re-authentication:
     * sent to [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/recovery/generate")
    suspend fun generateRecovery(@Field("token") token: String, @Tag pinned: Pinned): Response<RecoveryGenerateResponse>

    // OAuth identities
    @GET("settings/-/user/account/oauth")
    suspend fun listOAuth(): Response<OAuthIdentitiesResponse>

    /**
     * Unlink an OAuth provider. Gated on step-up re-authentication: sent to
     * [pinned]'s server, the one that issued the proof, or to none.
     */
    @FormUrlEncoded
    @POST("settings/-/user/account/oauth/unlink")
    suspend fun unlinkOAuth(
        @Field("token") token: String,
        @Field("provider") provider: String,
        @Tag pinned: Pinned,
    ): Response<OkResponse>

    /** Close the user's own account (soft delete + grace period). Gated on
     *  step-up re-authentication. Returns the purge timestamp. */
    @FormUrlEncoded
    @POST("settings/-/user/account/close")
    suspend fun closeAccount(@Field("token") token: String, @Tag pinned: Pinned): Response<CloseResponse>

    /** Starts the restorable backup bundle; gated on step-up. The server waits a
     *  few seconds for it, so a small one comes back ready with its file, a
     *  larger one building; the bytes come from the public export/download
     *  action. Slow, because an older server builds the bundle before it
     *  answers. */
    @Slow
    @FormUrlEncoded
    @POST("settings/-/user/account/export")
    suspend fun exportData(
        @Field("token") token: String,
        @Field("passphrase") passphrase: String,
        @Tag pinned: Pinned,
    ): Response<ExportResponse>

    /** How the export stands, asked again every few seconds while it is built. */
    @GET("settings/-/user/account/export/status")
    suspend fun exportStatus(): Response<ExportResponse>

    /** The built bundle itself, not a JSON envelope; the server keeps it until
     *  it expires or a new export replaces it. @Streaming keeps it off the heap. */
    @Streaming
    @GET("settings/-/user/account/export/download")
    suspend fun downloadExport(@Query("file") file: String): Response<ResponseBody>

    // ---------- Step-up re-authentication ----------

    /** Email a step-up code. */
    @POST("settings/-/user/account/code")
    suspend fun sendCode(): Response<OkResponse>

    @FormUrlEncoded
    @POST("settings/-/user/account/code/verify")
    suspend fun verifyCode(@Field("code") code: String): Response<StepUpResponse>

    @POST("settings/-/user/account/passkey/verify/begin")
    suspend fun beginPasskeyVerify(): Response<PasskeyCeremony>

    /** Sent to [pinned]'s server, the one that began the ceremony, or to none. */
    @FormUrlEncoded
    @POST("settings/-/user/account/passkey/verify/finish")
    suspend fun finishPasskeyVerify(
        @Field("ceremony") ceremony: String,
        @Field("assertion") assertion: String,
        @Tag pinned: Pinned,
    ): Response<StepUpResponse>

    @FormUrlEncoded
    @POST("settings/-/user/account/oauth/verify/begin")
    suspend fun beginOauthVerify(
        @Field("provider") provider: String,
        @Field("challenge") challenge: String,
        @Field("scheme") scheme: String,
    ): Response<UrlResponse>

    /** A null [code] is left out: the poll of a step-up whose return
     *  carries no code. */
    @FormUrlEncoded
    @POST("settings/-/user/account/oauth/verify/finish")
    suspend fun finishOauthVerify(
        @Field("verifier") verifier: String,
        @Field("code") code: String?,
    ): Response<StepUpResponse>
}

@Module
@InstallIn(SingletonComponent::class)
object AccountApiModule {
    @Provides
    @Singleton
    fun provideAccountApi(@SettingsRetrofit retrofit: Retrofit): AccountApi =
        retrofit.create(AccountApi::class.java)
}
