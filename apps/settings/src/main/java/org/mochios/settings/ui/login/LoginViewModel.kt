// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mochios.android.R as MochiR
import org.mochios.android.api.MochiError
import org.mochios.android.api.Pinned
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapRaw
import org.mochios.android.api.userMessage
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.OAuthPkce
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.catching
import org.mochios.android.util.originOf
import org.mochios.android.util.sameServer
import org.mochios.settings.R
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.MethodInfo
import org.mochios.settings.api.OAuthIdentity
import org.mochios.settings.api.Passkey
import org.mochios.settings.api.TotpSetupResponse
import javax.inject.Inject

/** Longest passkey name the server stores, in code points; it refuses a longer one. */
internal const val PASSKEY_NAME_MAXIMUM = 255

/** [text] cut to [PASSKEY_NAME_MAXIMUM] code points, never splitting a surrogate pair. */
internal fun passkeyNameLimit(text: String): String {
    if (text.codePointCount(0, text.length) <= PASSKEY_NAME_MAXIMUM) return text
    return text.substring(0, text.offsetByCodePoints(0, PASSKEY_NAME_MAXIMUM))
}

/** The name a new passkey is registered under: the user's, or [fallback] when blank. */
internal fun passkeyRegisterName(draft: String, fallback: String): String =
    passkeyNameLimit(draft.trim()).ifBlank { fallback }

/** The name a rename sends, or null when there is nothing to send: blank, or unchanged. */
internal fun passkeyRename(draft: String, current: String): String? {
    val name = passkeyNameLimit(draft.trim())
    return if (name.isEmpty() || name == current) null else name
}

/**
 * An authenticator code being checked as it is set up: whether the check is
 * under way, and why the last one failed, a wrong [code] or otherwise.
 */
data class TotpCheck(
    val verifying: Boolean = false,
    val failure: String? = null,
    val code: Boolean = false,
)

data class LoginUiState(
    val isLoading: Boolean = true,
    val error: MochiError? = null,
    /** Per-method tri-state from `-/user/account/methods`. */
    val methods: Map<String, MethodInfo> = emptyMap(),
    val methodBusy: Boolean = false,
    val passkeys: List<Passkey> = emptyList(),
    val totpEnabled: Boolean = false,
    val recoveryCount: Int = 0,
    val oauth: List<OAuthIdentity> = emptyList(),
    /** OAuth providers the server has configured (enabled), lowercase keys.
     *  Drives which providers are offered for linking — matching web, which
     *  reads the same `/_/auth/methods` oauth map. */
    val oauthProviders: List<String> = emptyList(),
)

@HiltViewModel
class LoginViewModel @Inject constructor(
    private val api: AccountApi,
    private val passkeyManager: PasskeyManager,
    private val authRepository: AuthRepository,
    private val sessionManager: SessionManager,
    private val stepUpClient: SettingsStepUpClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    /** Every change to a login factor re-verifies one first; the screen hosts
     *  the dialog with [StepUpHost]. */
    val stepUp = StepUpController(
        client = stepUpClient,
        scope = viewModelScope,
        onError = { e -> _uiState.update { it.copy(error = e.toMochiError()) } },
    )

    private val _newTotpSetup = MutableStateFlow<TotpSetupResponse?>(null)
    val newTotpSetup: StateFlow<TotpSetupResponse?> = _newTotpSetup.asStateFlow()

    private val _totpCheck = MutableStateFlow(TotpCheck())
    val totpCheck: StateFlow<TotpCheck> = _totpCheck.asStateFlow()

    private val _newRecoveryCodes = MutableStateFlow<List<String>?>(null)
    val newRecoveryCodes: StateFlow<List<String>?> = _newRecoveryCodes.asStateFlow()

    private val _oauthLaunchUrl = MutableStateFlow<String?>(null)
    val oauthLaunchUrl: StateFlow<String?> = _oauthLaunchUrl.asStateFlow()

    init {
        refresh()
        viewModelScope.launch {
            sessionManager.oauthLinkReturn.collect { (code, error) ->
                if (error != null) {
                    sessionManager.clearOAuthLinkReturn()
                    sessionManager.consumeOAuthLinkVerifier()
                    _uiState.value = _uiState.value.copy(
                        error = MochiError.Local(R.string.account_oauth_link_failed)
                    )
                } else if (code != null) {
                    sessionManager.clearOAuthLinkReturn()
                    completeOAuthLink(code)
                }
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val methods = api.getMethods().unwrapRaw().methods
                val passkeys = api.listPasskeys().unwrapRaw().passkeys
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                val totp = api.getTotp().unwrapRaw().enabled
                val recovery = api.recoveryCount().unwrapRaw().count
                val oauth = api.listOAuth().unwrapRaw().identities
                    .sortedWith(compareBy(NaturalCompare) { it.provider })
                // Server-configured OAuth providers (best-effort: a failure
                // here shouldn't blank the whole security page).
                val oauthProviders = catching {
                    authRepository.getAvailableMethods().oauth
                        .filterValues { it }
                        .keys
                        .map { it.lowercase() }
                        .sorted()
                }.getOrDefault(emptyList())
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    methods = methods,
                    passkeys = passkeys,
                    totpEnabled = totp,
                    recoveryCount = recovery,
                    oauth = oauth,
                    oauthProviders = oauthProviders,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    private fun requestStepUp(run: suspend (String) -> Unit) = stepUp.request(run = run)

    private fun pin(token: String): Pinned = stepUpClient.pin(token)

    /** Whether the server administrator has turned [method] off: the server
     *  refuses to enrol it then, so no step-up is spent on asking. */
    private fun turnedOff(method: String): Boolean =
        _uiState.value.methods[method]?.system == "disabled"

    // ---------- Login methods (tri-state) ----------

    fun setMethodState(method: String, state: String) = requestStepUp { token ->
        val pinned = pin(token)
        _uiState.value = _uiState.value.copy(methodBusy = true)
        try {
            api.configureMethod(token, method, state, pinned).unwrapRaw()
            refresh()
        } finally {
            _uiState.value = _uiState.value.copy(methodBusy = false)
        }
    }

    // ---------- Passkeys ----------

    /** [fallback] is the translated name a passkey takes when the user gives none. */
    fun registerPasskey(name: String, fallback: String) {
        if (turnedOff("passkey")) return
        requestStepUp { token ->
            // Taken as the proof is handed over: the client knows only the
            // latest proof, which another step-up proven while the options
            // are asked for would replace ([SettingsStepUpClient.pin]).
            val issuer = stepUpClient.issuer(token)
            val answer = api.beginPasskeyRegister()
            val begin = answer.unwrapRaw()
            if (begin.ceremony.isBlank()) throw RuntimeException("missing ceremony")
            // Judged by the server that answered the options, and finished
            // there or nowhere.
            val origin = originOf(answer)
            // The finish carries the step-up's proof to that server alone, so
            // it must be that server's own: one issued by the server held
            // before another was chosen is refused unsent, before the
            // passkey is asked for.
            if (issuer == null || !sameServer(issuer, origin)) throw Pinned.Refused()
            val credentialJson = passkeyManager.register(begin.options, origin)
            val finishName = passkeyRegisterName(name, fallback)
            api.finishPasskeyRegister(token, begin.ceremony, credentialJson, finishName, Pinned(origin)).unwrapRaw()
            refresh()
        }
    }

    fun renamePasskey(id: String, name: String) {
        val current = _uiState.value.passkeys.firstOrNull { it.id == id } ?: return
        val next = passkeyRename(name, current.name) ?: return
        mutate {
            api.renamePasskey(id, next).unwrapRaw()
            refresh()
        }
    }

    fun deletePasskey(id: String) = requestStepUp { token ->
        api.deletePasskey(token, id, pin(token)).unwrapRaw()
        refresh()
    }

    // ---------- TOTP ----------

    fun beginTotpSetup() {
        if (turnedOff("totp")) return
        requestStepUp { token ->
            _newTotpSetup.value = api.setupTotp(token, pin(token)).unwrapRaw()
        }
    }

    /**
     * Check the code the set-up dialog was given. It stays open until the
     * code is taken: a wrong code is said on its field, any other failure
     * under the form, never in the snackbar the dialog covers. One check at
     * a time.
     */
    fun verifyTotp(code: String) {
        if (_totpCheck.value.verifying) return
        _totpCheck.value = TotpCheck(verifying = true)
        viewModelScope.launch {
            try {
                val answer = api.verifyTotp(code).unwrapRaw()
                if (answer.ok == true) {
                    _newTotpSetup.value = null
                    _uiState.value = _uiState.value.copy(totpEnabled = true)
                    _totpCheck.value = TotpCheck()
                    // The codes the enrolment made are shown as freshly
                    // generated ones are, this once.
                    answer.codes?.takeIf { it.isNotEmpty() }?.let { codes ->
                        _newRecoveryCodes.value = codes
                        _uiState.value = _uiState.value.copy(recoveryCount = codes.size)
                    }
                } else {
                    _totpCheck.value = TotpCheck(failure = AppContext.get().getString(R.string.login_invalid_code), code = true)
                }
            } catch (e: CancellationException) {
                _totpCheck.value = TotpCheck()
                throw e
            } catch (e: Exception) {
                _totpCheck.value = TotpCheck(failure = e.toMochiError().userMessage())
            }
        }
    }

    /** The code was edited: what was said of the last one no longer holds. */
    fun editTotpCode() {
        if (_totpCheck.value.failure != null) _totpCheck.value = _totpCheck.value.copy(failure = null, code = false)
    }

    fun cancelTotpSetup() {
        _newTotpSetup.value = null
        _totpCheck.value = TotpCheck()
    }

    fun disableTotp() = requestStepUp { token ->
        api.disableTotp(token, pin(token)).unwrapRaw()
        _uiState.value = _uiState.value.copy(totpEnabled = false)
    }

    // ---------- Recovery codes ----------

    fun generateRecovery() {
        if (turnedOff("recovery")) return
        requestStepUp { token ->
            val codes = api.generateRecovery(token, pin(token)).unwrapRaw().codes
            _newRecoveryCodes.value = codes
            _uiState.value = _uiState.value.copy(recoveryCount = codes.size)
        }
    }

    fun acknowledgeRecoveryCodes() {
        _newRecoveryCodes.value = null
    }

    // ---------- OAuth identities (both directions are step-up gated) ----------

    // Linking ADDS a way to sign in, under an identity the caller names, and it
    // outlives every later passphrase, passkey and TOTP change - so it earns a
    // step-up proof exactly as unlinking does. Core requires the proof on the
    // begin request; without it the link is refused.
    fun linkOAuth(provider: String) = requestStepUp { proof ->
        val pinned = pin(proof)
        val token = sessionManager.getToken("settings")
            ?: throw RuntimeException("no settings token to authorise OAuth link")
        // The verifier is held for the exchange step: core writes the link only
        // when this app presents it with its Bearer (core's oauth_mobile_link).
        val verifier = OAuthPkce.generateVerifier()
        val challenge = OAuthPkce.challengeFor(verifier)
        val begun = authRepository.beginOAuthLink(
            provider = provider,
            scheme = "mochi",
            target = "mochi:oauth-link-return",
            challenge = challenge,
            bearerToken = token,
            stepUpToken = proof,
            issuer = pinned.origin,
        )
        // Recorded only once the server has answered, and in one write with
        // the nonce: a verifier left behind by a failed /begin is exactly what
        // an injected return needs to satisfy the outstanding-ceremony check.
        sessionManager.saveOAuthLinkVerifier(verifier, begun.nonce)
        _oauthLaunchUrl.value = begun.url
    }

    private fun completeOAuthLink(code: String) {
        viewModelScope.launch {
            try {
                val verifier = sessionManager.consumeOAuthLinkVerifier()
                if (verifier == null) {
                    _uiState.value = _uiState.value.copy(error = MochiError.Local(R.string.account_oauth_link_failed))
                    return@launch
                }
                val token = sessionManager.getToken("settings")
                if (token == null) {
                    _uiState.value = _uiState.value.copy(error = MochiError.Local(R.string.account_oauth_link_failed))
                    return@launch
                }
                authRepository.exchangeOAuthLink(code, verifier, token)
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun consumeOAuthLaunchUrl() {
        _oauthLaunchUrl.value = null
    }

    fun unlinkOAuth(provider: String) = requestStepUp { token ->
        api.unlinkOAuth(token, provider, pin(token)).unwrapRaw()
        refresh()
    }

    // ---------- Helpers ----------

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }
}
