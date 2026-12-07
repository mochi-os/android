// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.unwrapRaw
import org.mochios.android.util.originOf
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed class AuthResult {
    data object Success : AuthResult()
    data object NeedsIdentity : AuthResult()
    data class NeedsMfa(
        val partial: String,
        val remaining: List<String>
    ) : AuthResult()
}

data class BeginResult(
    val allowed: List<String>,
    val hasPasskey: Boolean,
    val oauth: Boolean
)

data class PasskeyChallenge(
    val options: com.google.gson.JsonObject,
    val ceremony: String
)

data class Identity(
    val identity: String,    // canonical entity ID, network-unique
    val name: String,
    val email: String,
    val fingerprint: String
)

/** Account lifecycle status plus the purge deadline used by the reactivation
 *  interstitial. */
data class AccountStatus(
    val status: String,
    val purge: Long
)

/** Everything a single `_/identity` fetch yields — the bound identity entity
 *  and the account lifecycle status. Lets callers that need both (bootstrap)
 *  avoid issuing the same request twice. */
data class IdentityInfo(
    val identity: Identity,
    val status: AccountStatus
)

@Singleton
class AuthRepository @Inject constructor(
    private val authApi: AuthApi,
    private val tokenApi: TokenApi,
    private val sessionManager: SessionManager
) {
    suspend fun beginLogin(email: String): BeginResult {
        val response = authApi.begin(EmailRequest(email)).unwrapRaw()
        return BeginResult(
            allowed = response.allowed,
            hasPasskey = response.hasPasskey,
            oauth = response.oauth
        )
    }

    suspend fun requestCode(email: String) {
        authApi.requestCode(EmailRequest(email)).unwrapRaw()
    }

    suspend fun verifyCode(code: String): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verify(CodeRequest(code))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun verifyTotp(email: String, code: String): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verifyTotp(TotpRequest(email, code))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun completeMfa(partial: String, emailCode: String?, totpCode: String?): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.completeMfa(MfaRequest(partial, emailCode, totpCode))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun beginPasskey(): PasskeyChallenge {
        val response = authApi.passkeyBegin().unwrapRaw()
        return PasskeyChallenge(
            options = response.options,
            ceremony = response.ceremony
        )
    }

    suspend fun finishPasskey(
        ceremony: String,
        id: String,
        rawId: String,
        type: String,
        clientDataJSON: String,
        authenticatorData: String,
        signature: String
    ): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.passkeyFinish(
            PasskeyFinishRequest(
                ceremony = ceremony,
                id = id,
                rawId = rawId,
                type = type,
                response = PasskeyResponseData(
                    clientDataJSON = clientDataJSON,
                    authenticatorData = authenticatorData,
                    signature = signature
                )
            )
        )
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun verifyRecoveryCode(username: String, code: String): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verifyRecoveryCode(RecoveryRequest(username, code))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    /**
     * The app's JWT: the cached one while it has more than [Token.MARGIN] of
     * life left, otherwise a fresh mint. [fresh] forces the mint - the
     * bootstrap uses the mint's 401 as its session-liveness probe. A cached
     * token dies with its session, and the sign-out that follows clears it.
     * A mint that the session was replaced during fails ([Replaced]): its
     * token may be either account's, so it is neither kept nor handed back.
     * Replaced is told by [SessionManager.generation], not by the session's
     * value, which reads the same again once the account switched away from
     * is switched back to.
     */
    suspend fun fetchToken(app: String, fresh: Boolean = false): Result<String> {
        if (!fresh) {
            val cached = sessionManager.getToken(app)
            if (cached != null && Token.fresh(cached, System.currentTimeMillis())) {
                return Result.success(cached)
            }
        }
        return runCatching {
            val generation = sessionManager.generation
            val response = tokenApi.fetchToken(Token.request(app)).unwrapRaw()
            if (!sessionManager.keepToken(app, response.token, generation)) throw Replaced()
            hold(app, generation, response.asset)
            response.token
        }
    }

    /**
     * A token mint the session was replaced during. Its callers take it as
     * they take a server not reached: they go on without the token, and the
     * next mint, under the session held then, is the next account's.
     */
    class Replaced : IOException("The session was replaced while the token was minted")

    /**
     * [app]'s asset token, for the images, media and files the app shows from
     * the user's server: the one held while it has more than
     * [ASSET_MARGIN] of its half hour left and was minted for the session
     * held now, otherwise a fresh mint. Null when there is no session, the
     * mint fails, or the server issues none. Held in memory only: it lives
     * half an hour. One mint at a time per app, so a screen of images asks
     * once.
     */
    suspend fun asset(app: String): String? {
        val generation = sessionManager.generation
        sessionManager.currentToken.first() ?: return null
        held(app, generation)?.let { held -> return held.token.ifEmpty { null } }
        return minting.computeIfAbsent(app) { Mutex() }.withLock {
            held(app, generation)?.let { held -> return@withLock held.token.ifEmpty { null } }
            val response = try {
                tokenApi.fetchToken(Token.request(app)).unwrapRaw()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock null
            }
            // Minted as the session was replaced, it may be either account's,
            // though the session held now reads as the one it was asked under.
            if (sessionManager.generation != generation) return@withLock null
            hold(app, generation, response.asset)
            held(app, generation)?.token?.ifEmpty { null }
        }
    }

    /** [asset] for the asset client's threads, which have no coroutine. */
    fun assetBlocking(app: String): String? = runBlocking { asset(app) }

    /**
     * What [app] holds for the session of [generation] ([SessionManager.generation])
     * with life left: an asset token, or the answer that there is none.
     */
    private fun held(app: String, generation: Long): HeldAsset? =
        assets[app]?.takeIf { held -> held.generation == generation && held.until - System.currentTimeMillis() > ASSET_MARGIN }

    private fun hold(app: String, generation: Long, asset: String) {
        // A server that issues none answers the same until a token would have
        // ended: asked again, every image of the app would wait on a mint.
        val until = if (asset.isBlank()) System.currentTimeMillis() + ASSET_LIFETIME else Token.expiry(asset) ?: return
        assets[app] = HeldAsset(generation, asset.ifBlank { "" }, until)
    }

    /** An asset token, empty for none, the session it was minted for by its generation, and until when it stands. */
    private class HeldAsset(val generation: Long, val token: String, val until: Long)

    private val assets = ConcurrentHashMap<String, HeldAsset>()

    private val minting = ConcurrentHashMap<String, Mutex>()

    /**
     * Creates the signed-in user's identity and drops the held
     * [getIdentityInfo] answer, which still says there is none.
     */
    suspend fun createIdentity(name: String, privacy: String = "public") {
        try {
            authApi.createIdentity(IdentityRequest(name, privacy)).unwrapRaw()
        } finally {
            heldIdentity = null
        }
    }

    /**
     * The signed-in identity and the account status, from one `_/identity`
     * round-trip. A read for the same session within [IDENTITY_LIFETIME] is
     * answered from the last one: launch asks for it in the app's bootstrap
     * and again for the home menu. Calls that change either half drop the
     * held answer.
     *
     * Held under the [SessionManager.generation] read before it was asked,
     * which every change of server or session moves on: an answer read as
     * the session was replaced, perhaps another account's, is filed under a
     * session no read asks for again, even where the one held then reads the
     * same as the one it was asked under.
     */
    suspend fun getIdentityInfo(): IdentityInfo {
        val generation = sessionManager.generation
        val held = heldIdentity
        if (held != null && held.generation == generation &&
            SystemClock.elapsedRealtime() - held.at < IDENTITY_LIFETIME
        ) {
            return held.info
        }
        val info = readIdentityInfo()
        heldIdentity = HeldIdentity(generation, SystemClock.elapsedRealtime(), info)
        return info
    }

    /** The last [getIdentityInfo] answer, for the session of which generation, and when. */
    private class HeldIdentity(val generation: Long, val at: Long, val info: IdentityInfo)

    @Volatile
    private var heldIdentity: HeldIdentity? = null

    private suspend fun readIdentityInfo(): IdentityInfo {
        val response = authApi.getIdentity().unwrapRaw()
        return IdentityInfo(
            identity = Identity(
                identity = response.identity?.id.orEmpty(),
                name = response.identity?.name?.takeIf { it.isNotBlank() }
                    ?: response.user.name,
                email = response.user.email,
                fingerprint = response.identity?.fingerprint.orEmpty()
            ),
            status = AccountStatus(response.user.status, response.user.purge)
        )
    }

    /**
     * Cancels a pending closure, reactivating the account. Drops the held
     * [getIdentityInfo] answer, whose status still says "closing": the
     * bootstrap that follows must read the account fresh, or the first
     * Reactivate tap leaves the user on the reactivation screen.
     */
    suspend fun cancelClose() {
        try {
            authApi.cancelClose().unwrapRaw()
        } finally {
            heldIdentity = null
        }
    }

    suspend fun getAvailableMethods(): MethodsResponse {
        return authApi.getAvailableMethods().unwrapRaw()
    }

    /**
     * Begin a sign-in ceremony. Hold the returned nonce; it is null against a
     * server that does not send one.
     */
    suspend fun beginOAuth(provider: String, scheme: String, challenge: String): OAuthBeginResponse {
        return authApi.oauthBegin(
            provider,
            OAuthBeginRequest(mode = "mobile", scheme = scheme, challenge = challenge)
        ).unwrapRaw()
    }

    /**
     * Begin an OAuth flow that links the provider identity to the current user.
     * Any app's Bearer works - JWT verification is core-level. The link is
     * written at [exchangeOAuthLink], not at the callback, so hold the verifier
     * and nonce.
     */
    suspend fun beginOAuthLink(
        provider: String,
        scheme: String,
        target: String,
        challenge: String,
        bearerToken: String,
        stepUpToken: String,
    ): OAuthBeginResponse {
        return authApi.oauthBeginAuthorised(
            provider,
            "Bearer $bearerToken",
            OAuthBeginRequest(
                mode = "mobile",
                scheme = scheme,
                challenge = challenge,
                link = true,
                target = target,
                token = stepUpToken,
            )
        ).unwrapRaw()
    }

    /**
     * Complete a grant ceremony: the verifier proves the app instance, the
     * Bearer the user. Returns the capability landed and its account.
     */
    suspend fun exchangeOAuthGrant(code: String, verifier: String, bearerToken: String): OAuthGrantResponse {
        return authApi.oauthExchangeGrant(
            "Bearer $bearerToken",
            OAuthExchangeRequest(code = code, verifier = verifier)
        ).unwrapRaw()
    }

    /**
     * Complete a link ceremony: the verifier proves the app instance, the
     * Bearer the user. Returns the provider linked.
     */
    suspend fun exchangeOAuthLink(code: String, verifier: String, bearerToken: String): String {
        return authApi.oauthExchangeLink(
            "Bearer $bearerToken",
            OAuthExchangeRequest(code, verifier)
        ).unwrapRaw().linked
    }

    suspend fun exchangeOAuth(code: String, verifier: String): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.oauthExchange(OAuthExchangeRequest(code, verifier))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    private fun mapVerifyResponse(data: VerifyResponse): AuthResult {
        if (data.mfa == true && data.partial != null && data.remaining != null) {
            return AuthResult.NeedsMfa(
                partial = data.partial,
                remaining = data.remaining
            )
        }
        if (!data.hasIdentity) {
            return AuthResult.NeedsIdentity
        }
        return AuthResult.Success
    }

    /**
     * Keep the session [response] sets, for the server that answered, if the
     * session held is still the one held as it was asked for, [expected]
     * being [SessionManager.generation] then.
     *
     * @throws Moved when another server or account was chosen while it was
     *   asked for.
     */
    private suspend fun <T> extractSessionCookie(response: retrofit2.Response<T>, expected: Long) {
        val setCookie = response.headers().values("Set-Cookie")
        for (cookie in setCookie) {
            if (cookie.startsWith("session=")) {
                val value = cookie.substringAfter("session=").substringBefore(";")
                if (!sessionManager.saveSession(value, origin = originOf(response.raw().request.url), expected = expected)) throw Moved()
                break
            }
        }
    }

    /**
     * A sign-in answered after another server was chosen, or another account
     * taken up. Its session is not kept, as the server now chosen would be
     * sent it, or it would replace the account taken up, and the sign-in
     * fails as one whose server was not reached.
     */
    class Moved : IOException("Another server or account was chosen while signing in")

    private companion object {
        /** How long, in ms, an identity read stands for the same session. */
        const val IDENTITY_LIFETIME = 10_000L

        /** How much life, in ms, a held asset token must have left to be used. */
        const val ASSET_MARGIN = 5L * 60 * 1000

        /** How long, in ms, an asset token lives: how long an answer of none is held. */
        const val ASSET_LIFETIME = 30L * 60 * 1000
    }
}
