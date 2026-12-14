// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.settings

import org.mochios.android.api.ApiResponse
import org.mochios.android.api.MochiError
import org.mochios.android.api.Pinned
import org.mochios.android.api.unwrap
import org.mochios.android.auth.OAuthPkce
import org.mochios.android.auth.OAuthVerifyReturn
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.StepUpClient
import org.mochios.android.auth.StepUpResult
import org.mochios.android.util.originOf
import org.mochios.forums.api.ForumsApi
import org.mochios.forums.model.ReauthenticationMethods
import org.mochios.forums.model.ReauthenticationResult
import retrofit2.Response
import javax.inject.Inject
import javax.inject.Singleton

// The app's own scheme: naming it is what has the server hand the step-up's
// proof back to the app rather than to the browser that finished the consent.
private const val OAUTH_SCHEME = "mochi"

/**
 * Forums' [StepUpClient]: the shared StepUpDialog cannot name app action
 * paths, so forums supplies its own re-authentication actions, as settings
 * does (mirrors web's step-up-client.ts). Withdrawing a community, or deleting
 * a forum published as one, asks for the step-up: the community goes with
 * what it published and its followers.
 */
@Singleton
class ForumsStepUpClient @Inject constructor(
    private val api: ForumsApi,
    private val passkeyManager: PasskeyManager,
    // Hilt hands every holder the one the app's deep links deliver to.
    private val returns: OAuthVerifyReturn = OAuthVerifyReturn(),
) : StepUpClient {

    // One step-up runs at a time; the OAuth verifier the dialog began with is
    // held here for the poll, with whether its proof returns to the app.
    private var oauthVerifier: String? = null
    private var oauthNative = false

    /** A step-up's proof, and the origin of the server that issued it. */
    private class Proof(val token: String, val origin: String)

    /** The last proof a step-up was answered with. */
    @Volatile
    private var proof: Proof? = null

    /**
     * What holds a request carrying the step-up proof [token] to the server
     * that issued it: the proof is that server's alone, so once another is
     * chosen the request is refused unsent ([Pinned.Refused]), as it is at
     * once for a proof this client was not answered with.
     */
    fun pin(token: String): Pinned =
        Pinned(proof?.takeIf { held -> held.token == token }?.origin ?: throw Pinned.Refused())

    /** [answer] as a result, its proof kept with the server that issued it. */
    private fun kept(answer: Response<ApiResponse<ReauthenticationResult>>): StepUpResult {
        val result = answer.unwrap()
        result.token?.let { token -> proof = Proof(token, originOf(answer)) }
        return StepUpResult(token = result.token, remaining = result.remaining)
    }

    private suspend fun states(): ReauthenticationMethods = api.reauthenticationMethods().unwrap()

    // The required step-up factors. The server names them: a run of wrong
    // authenticator codes adds the emailed code, which no method's state
    // shows. A server that does not name them is read from the states: those
    // "required", recovery excluded.
    private fun requiredFactors(states: ReauthenticationMethods): List<String> =
        states.required?.distinct()
            ?: states.methods.filter { it.value.state == "required" }.keys.filter { it != "recovery" }

    override suspend fun methods(): List<String> {
        val states = states()
        val map = states.methods
        val required = requiredFactors(states)
        // OAuth is offered separately via oauthProviders, never as a code
        // field, so drop it from the code-factor list.
        if (required.isNotEmpty()) return required.filter { it != "oauth" }
        // Nothing required: offer every usable code/credential factor so any
        // one satisfies the step-up.
        return listOf("email", "passkey", "totp").filter {
            map[it] != null && map[it]!!.state != "disabled"
        }
    }

    override suspend fun send() {
        api.reauthenticationCode().unwrap()
    }

    override suspend fun verifyEmail(code: String): StepUpResult = kept(api.reauthenticationCodeVerify(code))

    override suspend fun verifyTotp(code: String): StepUpResult = kept(api.reauthenticationTotp(code))

    override suspend fun passkey(): StepUpResult {
        val answer = api.reauthenticationPasskeyBegin()
        val begin = answer.unwrap()
        if (begin.ceremony.isBlank()) throw MochiError.Unknown()
        // Judged by the server that answered the options, and finished there
        // or nowhere.
        val origin = originOf(answer)
        val assertion = passkeyManager.authenticateRaw(begin.options, origin)
        return kept(api.reauthenticationPasskeyFinish(begin.ceremony, assertion, Pinned(origin)))
    }

    override suspend fun oauthProviders(): List<String> {
        val states = states()
        val map = states.methods
        val required = requiredFactors(states)
        // OAuth re-verifies the oauth factor: acceptable only when oauth is
        // required, or nothing is required (any one factor) and the user
        // hasn't disabled it. A required email factor needs a real email code.
        val oauth = map["oauth"]
        val acceptable = required.contains("oauth") ||
            (required.isEmpty() && oauth != null && oauth.state != "disabled")
        if (!acceptable) return emptyList()
        // Only the providers the server can confirm an identity through.
        return api.reauthenticationOauth().unwrap().identities.filter { it.verify != false }.map { it.provider }.distinct()
    }

    override suspend fun oauthBegin(provider: String): String {
        val verifier = OAuthPkce.generateVerifier()
        oauthVerifier = verifier
        val challenge = OAuthPkce.challengeFor(verifier)
        val begun = api.reauthenticationOauthBegin(provider, challenge, OAUTH_SCHEME).unwrap()
        oauthNative = !begun.nonce.isNullOrBlank()
        returns.expect(begun.nonce.orEmpty())
        return begun.url
    }

    override suspend fun oauthPoll(): StepUpResult {
        val verifier = oauthVerifier ?: return StepUpResult()
        // A server that answered no nonce proves the consent where the browser
        // finished it, so the proof is polled for; otherwise the proof comes
        // back to the app as a code, and nothing is asked until it does.
        if (!oauthNative) return kept(api.reauthenticationOauthFinish(verifier, null))
        val (code, error) = returns.take() ?: return StepUpResult()
        if (error != null || code == null) throw MochiError.Unknown()
        val result = kept(api.reauthenticationOauthFinish(verifier, code))
        // The code is spent either way: one the server would not redeem leaves
        // nothing to wait for.
        if (result.token == null && result.remaining == null) throw MochiError.Unknown()
        return result
    }
}
