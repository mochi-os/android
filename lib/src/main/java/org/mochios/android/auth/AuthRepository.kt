// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.Pinned
import org.mochios.android.api.unwrapRaw
import org.mochios.android.util.originOf
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed class AuthResult {
    /**
     * A login made. [joined] is whether the pending network identity it
     * carried joined the user ([VerifyResponse.joined]); null when it
     * carried none.
     */
    data class Success(val joined: Boolean? = null) : AuthResult()

    /** A login made for an account with no identity yet; [joined] as for [Success]. */
    data class NeedsIdentity(val joined: Boolean? = null) : AuthResult()
    /**
     * A login that needs the [remaining] factors, under [partial]. [unsent]
     * is why the server emailed no code where the emailed code remains
     * ([VerifyResponse.code]); null when it sent one or did not say.
     */
    data class NeedsMfa(
        val partial: String,
        val remaining: List<String>,
        val unsent: String? = null
    ) : AuthResult()

    /**
     * A sign-in with an account on [network] nobody holds yet: no one is
     * signed in, and the login that follows carries [token] so the identity
     * joins the user it proves, with [proof], the verifier the token is
     * bound to, beside it.
     */
    data class Pending(
        val network: String,
        val token: String,
        val proof: String?
    ) : AuthResult() {
        override fun toString() = "Pending(network=$network)"
    }
}

data class BeginResult(
    val allowed: List<String>,
    val hasPasskey: Boolean,
    val oauth: Boolean
)

/**
 * A passkey ceremony's options and its id, with [origin], the server that
 * answered them ([originOf]): the ceremony is judged by its site, and its
 * finish is sent there or nowhere ([Pinned]).
 */
data class PasskeyChallenge(
    val options: com.google.gson.JsonObject,
    val ceremony: String,
    val origin: String,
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

    // Each login below carries [network], the token of a pending network
    // identity (AuthResult.Pending), when the app holds one, and [proof], the
    // verifier it is bound to, and then asks to join it ([joining]).

    /**
     * The join a login carrying [network] asks for: true where it carries
     * one, as the user's own sign-in with that account is what left it, and
     * left out otherwise, which a server joins nothing to.
     */
    private fun joining(network: String?): Boolean? = if (network != null) true else null

    suspend fun verifyCode(code: String, network: String? = null, proof: String? = null): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verify(CodeRequest(code, network, proof, joining(network)))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun verifyTotp(email: String, code: String, network: String? = null, proof: String? = null): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verifyTotp(TotpRequest(email, code, network, proof, joining(network)))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun completeMfa(partial: String, emailCode: String?, totpCode: String?, network: String? = null, proof: String? = null): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.completeMfa(MfaRequest(partial, emailCode, totpCode, network, proof, joining(network)))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun beginPasskey(): PasskeyChallenge {
        val response = authApi.passkeyBegin()
        val body = response.unwrapRaw()
        return PasskeyChallenge(
            options = body.options,
            ceremony = body.ceremony,
            origin = originOf(response),
        )
    }

    /**
     * Finish the ceremony [origin] began ([PasskeyChallenge.origin]): sent
     * there, or not at all once another server is held ([Pinned.Refused]).
     */
    suspend fun finishPasskey(
        origin: String,
        ceremony: String,
        id: String,
        rawId: String,
        type: String,
        clientDataJSON: String,
        authenticatorData: String,
        signature: String,
        network: String? = null,
        proof: String? = null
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
                ),
                network = network,
                proof = proof,
                join = joining(network)
            ),
            Pinned(origin),
        )
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data)
    }

    suspend fun verifyRecoveryCode(username: String, code: String, network: String? = null, proof: String? = null): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.verifyRecoveryCode(RecoveryRequest(username, code, network, proof, joining(network)))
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
     * Replaced is told by the [SessionManager.Moment] it was asked under,
     * the generation as well as the session: the session's value alone reads
     * the same again once the account switched away from is switched back
     * to, and the generation alone moves only once the replacing session's
     * write has landed, after which the mint may have gone out with the
     * session before.
     *
     * A mint whose caller is cancelled throws the cancellation rather than
     * fail: handed back as a failure, it reads as a server not reached, and
     * the caller goes on as though it had not been cancelled.
     */
    suspend fun fetchToken(app: String, fresh: Boolean = false): Result<String> {
        if (!fresh) {
            val cached = sessionManager.getToken(app)
            if (cached != null && Token.fresh(cached, System.currentTimeMillis())) {
                return Result.success(cached)
            }
        }
        return runCatching {
            val moment = sessionManager.moment()
            val response = tokenApi.fetchToken(Token.request(app)).unwrapRaw()
            if (!sessionManager.keepToken(app, response.token, moment)) throw Replaced()
            hold(app, moment, response.asset)
            response.token
        }.onFailure { e -> if (e is CancellationException) throw e }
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
        val moment = sessionManager.moment()
        moment.digest ?: return null
        held(app, moment)?.let { held -> return held.token.ifEmpty { null } }
        return minting.computeIfAbsent(app) { Mutex() }.withLock {
            held(app, moment)?.let { held -> return@withLock held.token.ifEmpty { null } }
            val response = try {
                tokenApi.fetchToken(Token.request(app)).unwrapRaw()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock null
            }
            // Minted as the session was replaced, it may be either account's,
            // though the session held now reads as the one it was asked under,
            // or the generation has not yet moved.
            if (!sessionManager.current(moment)) return@withLock null
            hold(app, moment, response.asset)
            held(app, moment)?.token?.ifEmpty { null }
        }
    }

    /** [asset] for the asset client's threads, which have no coroutine. */
    fun assetBlocking(app: String): String? = runBlocking { asset(app) }

    /**
     * Drops [app]'s held asset token [token], which the server said it no
     * longer honours (its `invalid_token` mark, which AssetHttp reads): it would otherwise go
     * with every image until the phone counted it out. Another token held since
     * is kept.
     */
    fun refused(app: String, token: String) {
        assets.computeIfPresent(app) { _, held -> held.takeUnless { it.token == token } }
    }

    /**
     * What [app] holds for the session of [moment] ([SessionManager.moment])
     * with life left: an asset token, or the answer that there is none.
     */
    private fun held(app: String, moment: SessionManager.Moment): HeldAsset? =
        assets[app]?.takeIf { held -> held.moment == moment && held.until - SystemClock.elapsedRealtime() > ASSET_MARGIN }

    private fun hold(app: String, moment: SessionManager.Moment, asset: String) {
        // A token's life is counted on the phone's monotonic clock from its
        // receipt, for as long as the server issued it for (its own two
        // claims): the server's `exp` against the phone's wall clock sent
        // expired tokens from a phone behind, and minted for every image on
        // one far enough ahead. A token that names no issue is left to its
        // `exp` on the phone's clock. A server that issues none answers the
        // same until a token would have ended: asked again, every image of
        // the app would wait on a mint.
        val lifetime = when {
            asset.isBlank() -> ASSET_LIFETIME
            else -> Token.lifetime(asset) ?: Token.expiry(asset)?.let { expiry -> expiry - System.currentTimeMillis() } ?: return
        }
        assets[app] = HeldAsset(moment, asset.ifBlank { "" }, SystemClock.elapsedRealtime() + lifetime)
    }

    /**
     * An asset token, empty for none, the session it was minted for by its
     * moment, and until when it stands, on [SystemClock.elapsedRealtime].
     */
    private class HeldAsset(val moment: SessionManager.Moment, val token: String, val until: Long)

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
     * Held under the [SessionManager.Moment] read before it was asked, and
     * only while that moment still stands once it is answered: an answer read
     * as the session was replaced, perhaps another account's, is handed to the
     * caller that asked under the session before, and held for none, even
     * where the session then held reads the same as the one it was asked
     * under or the generation has not yet moved.
     */
    suspend fun getIdentityInfo(): IdentityInfo {
        val moment = sessionManager.moment()
        val held = heldIdentity
        if (held != null && held.moment == moment &&
            SystemClock.elapsedRealtime() - held.at < IDENTITY_LIFETIME
        ) {
            return held.info
        }
        val info = readIdentityInfo()
        if (sessionManager.current(moment)) heldIdentity = HeldIdentity(moment, SystemClock.elapsedRealtime(), info)
        return info
    }

    /** The last [getIdentityInfo] answer, for the session of which moment, and when. */
    private class HeldIdentity(val moment: SessionManager.Moment, val at: Long, val info: IdentityInfo)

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
     * server that does not send one. A Mastodon sign-in names the account's
     * [server], a Bluesky one its [handle]; the other providers neither.
     * [join] when the sign-in is adding a pending network identity the app
     * holds to the account ([joining]).
     */
    suspend fun beginOAuth(
        provider: String,
        scheme: String,
        challenge: String,
        server: String? = null,
        handle: String? = null,
        join: Boolean = false,
    ): OAuthBeginResponse {
        return authApi.oauthBegin(
            provider,
            OAuthBeginRequest(
                mode = "mobile",
                scheme = scheme,
                challenge = challenge,
                server = server,
                handle = handle,
                join = if (join) true else null,
            )
        ).unwrapRaw()
    }

    /**
     * Begin an OAuth flow that links the provider identity to the current user.
     * Any app's Bearer works - JWT verification is core-level. The link is
     * written at [exchangeOAuthLink], not at the callback, so hold the verifier
     * and nonce.
     *
     * Sent to [issuer], the server that issued the step-up proof
     * [stepUpToken], or not at all once another server is held
     * ([Pinned.Refused]): the proof is that server's alone.
     */
    suspend fun beginOAuthLink(
        provider: String,
        scheme: String,
        target: String,
        challenge: String,
        bearerToken: String,
        stepUpToken: String,
        issuer: String,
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
            ),
            Pinned(issuer),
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

    /**
     * Complete a sign-in ceremony with its exchange [code] and [verifier]. The
     * server binds a pending network identity the exchange answers to
     * [verifier]'s challenge, so its token joins only beside [verifier], which
     * [AuthResult.Pending.proof] holds.
     */
    suspend fun exchangeOAuth(code: String, verifier: String, network: String? = null, proof: String? = null): AuthResult {
        val expected = sessionManager.generation
        val response = authApi.oauthExchange(OAuthExchangeRequest(code, verifier, network, proof))
        extractSessionCookie(response, expected)
        val data = response.unwrapRaw()
        return mapVerifyResponse(data, verifier)
    }

    /** [verifier] is the exchange's, which a pending network identity's token is bound to. */
    private fun mapVerifyResponse(data: VerifyResponse, verifier: String? = null): AuthResult {
        if (data.pending == true && !data.network.isNullOrBlank() && !data.token.isNullOrBlank()) {
            return AuthResult.Pending(network = data.network, token = data.token, proof = verifier)
        }
        if (data.mfa == true && data.partial != null && data.remaining != null) {
            return AuthResult.NeedsMfa(
                partial = data.partial,
                remaining = data.remaining,
                unsent = data.code?.takeIf { "email" in data.remaining }
            )
        }
        if (!data.hasIdentity) {
            return AuthResult.NeedsIdentity(joined = data.joined)
        }
        return AuthResult.Success(joined = data.joined)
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
