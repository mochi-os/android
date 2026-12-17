// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import android.security.NetworkSecurityPolicy
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.mochios.android.R
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.AuthRepository
import org.mochios.android.i18n.AppContext
import org.mochios.android.auth.AuthResult
import org.mochios.android.auth.BeginResult
import org.mochios.android.auth.MethodsResponse
import org.mochios.android.auth.OAuthPkce
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.providerName
import java.util.UUID
import javax.inject.Inject

data class AuthUiState(
    val isLoading: Boolean = false,
    val error: MochiError? = null,
    val serverUrl: String = "https://mochi-os.org",
    val email: String = "",
    val beginResult: BeginResult? = null,
    val codeSent: Boolean = false,
    val code: String = "",
    val totpCode: String = "",
    val mfaPartial: String? = null,
    val mfaRemaining: List<String> = emptyList(),
    /** Why the server emailed no code where the emailed code remains ([AuthResult.NeedsMfa.unsent]). */
    val mfaUnsent: String? = null,
    val mfaEmailCode: String = "",
    val mfaTotpCode: String = "",
    val identityName: String = "",
    val identityPrivacy: String = "public",
    val recoveryCode: String = "",
    val authComplete: Boolean = false,
    val needsIdentity: Boolean = false,
    val serverValidated: Boolean = false,
    val methods: MethodsResponse? = null,
    val oauthLaunchUrl: String? = null,
    /** The method button whose action [isLoading] tracks: `email`, `passkey` or an OAuth
     *  provider. Null when it tracks the screen's primary button. */
    val busyMethod: String? = null,
    /** The network provider asking for its account's server or handle
     *  ([networkAsks]) before its sign-in begins; null when none is. */
    val networkPrompt: String? = null,
    /** What is typed into [networkPrompt]'s field. */
    val networkValue: String = "",
    /** The network a sign-in left waiting on the login that follows, once,
     *  for the flow to go to the email step; cleared by [AuthViewModel.consumeNetworkPending]. */
    val networkPending: String? = null,
    /** The network whose pending identity the next login joins, for as long as
     *  its token is held; the email step says so. Null when none is held. */
    val networkHeld: String? = null
) {
    /** Whether the primary button shows its spinner, rather than a method button. */
    val primaryLoading: Boolean
        get() = isLoading && busyMethod == null
}

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val sessionManager: SessionManager,
    private val passkeyManager: PasskeyManager,
    /** Where the pending network sign-in is kept ([networkToken], [networkProof],
     *  [AuthUiState.networkHeld]), so a process the system ends while the user
     *  fetches the emailed code from their mail app comes back holding it. Only
     *  as long as the activity's own saved state lasts: an app closed by its
     *  user, or a sign-out ([resetForLogin]), drops it. */
    private val saved: SavedStateHandle = SavedStateHandle()
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState(networkHeld = saved[NETWORK_HELD]))
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    /**
     * This view model's own name, saved by the sign-in flow beside what it has
     * done with it ([AuthNavigation]), so that what a process restored after
     * its death hands back, done with a view model gone with it, is not taken
     * for this one's.
     */
    val instance: String = UUID.randomUUID().toString()

    private var oauthProvider: String? = null

    /** The deep-link scheme the network provider asking ([AuthUiState.networkPrompt]) begins with. */
    private var networkScheme: String? = null

    /**
     * The token of the pending identity a sign-in with a Mastodon or Bluesky
     * account left ([AuthResult.Pending]): every login that follows carries
     * it, so the one that proves a user joins the identity to them. Dropped
     * once a login is made, which spends it, and as the flow restarts.
     */
    private var networkToken: String?
        get() = saved[NETWORK_TOKEN]
        set(value) {
            saved[NETWORK_TOKEN] = value
        }

    /** The verifier [networkToken] is bound to, carried beside it ([AuthResult.Pending.proof]). */
    private var networkProof: String?
        get() = saved[NETWORK_PROOF]
        set(value) {
            saved[NETWORK_PROOF] = value
        }

    /**
     * Whether the pending network sign-in came back with the process, from
     * the activity's saved state, and the flow has not been entered since
     * ([enter]).
     */
    private var restored: Boolean = saved.get<String>(NETWORK_TOKEN) != null

    /** Hold the network whose pending identity the next login joins, for the
     *  email step to name and to outlive the process, or none. */
    private fun held(network: String?) {
        saved[NETWORK_HELD] = network
    }

    /**
     * The session the identity step is shown for: the one the sign-in that
     * led to it kept, read as it answered. Null when none was held then, or
     * the one held named an account, as a session an account taken up does
     * and a sign-in's does not; and once the flow restarts ([resetForLogin]).
     */
    private var identifying: String? = null

    init {
        viewModelScope.launch {
            sessionManager.serverUrl.collect { url ->
                _uiState.value = _uiState.value.copy(serverUrl = url)
            }
        }
        viewModelScope.launch {
            sessionManager.oauthReturn.collect { (code, error) ->
                if (error != null) {
                    sessionManager.clearOAuthReturn()
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = oauthRefusal(error, oauthProvider)
                    )
                } else if (code != null) {
                    sessionManager.clearOAuthReturn()
                    completeOAuth(code)
                }
            }
        }
    }

    fun updateServerUrl(url: String) {
        _uiState.value = _uiState.value.copy(serverUrl = url, error = null)
    }

    fun updateEmail(email: String) {
        _uiState.value = _uiState.value.copy(email = email, error = null)
    }

    fun updateCode(code: String) {
        _uiState.value = _uiState.value.copy(code = code, error = null)
    }

    fun updateTotpCode(code: String) {
        _uiState.value = _uiState.value.copy(totpCode = code, error = null)
    }

    fun updateMfaEmailCode(code: String) {
        _uiState.value = _uiState.value.copy(mfaEmailCode = code, error = null)
    }

    fun updateMfaTotpCode(code: String) {
        _uiState.value = _uiState.value.copy(mfaTotpCode = code, error = null)
    }

    fun updateIdentityName(name: String) {
        _uiState.value = _uiState.value.copy(identityName = name, error = null)
    }

    fun updateIdentityPrivacy(privacy: String) {
        if (privacy != "public" && privacy != "private") return
        _uiState.value = _uiState.value.copy(identityPrivacy = privacy)
    }

    /**
     * Abandon the in-progress identity creation and drop the user back to the
     * email entry step, as the web's "Use a different account" link does. The
     * session the step was shown for ([identifying]) is signed out with it:
     * kept, the account the user turned away from would stay signed in on
     * the phone. Only that session: another put in its place since is
     * another account's, which keeps it, its row and its synced contacts and
     * calendars, and whatever put it there takes it up. The email step comes
     * back either way. The server and its sign-in methods stay, so it can be
     * shown at once.
     */
    fun abandonIdentity() {
        val session = identifying
        // A sign-out the user made: the network sign-in it began goes at the
        // tap, before the sign-out waits on anything ([NetworkStore]).
        if (session != null) NetworkStore.forget(AppContext.get())
        viewModelScope.launch {
            if (session != null) sessionManager.signOut(session)
            resetForLogin()
        }
    }

    fun updateRecoveryCode(code: String) {
        _uiState.value = _uiState.value.copy(recoveryCode = code, error = null)
    }

    /**
     * Clear per-user login input so the flow restarts at the email step; the
     * activity-scoped ViewModel still holds the previous user's state after a
     * logout. Server config is deliberately kept.
     */
    fun resetForLogin() {
        identifying = null
        networkToken = null
        networkProof = null
        held(null)
        networkScheme = null
        _uiState.value = _uiState.value.copy(
            networkPrompt = null,
            networkValue = "",
            networkPending = null,
            networkHeld = null,
            email = "",
            beginResult = null,
            codeSent = false,
            code = "",
            totpCode = "",
            mfaPartial = null,
            mfaRemaining = emptyList(),
            mfaUnsent = null,
            mfaEmailCode = "",
            mfaTotpCode = "",
            identityName = "",
            identityPrivacy = "public",
            recoveryCode = "",
            needsIdentity = false,
            isLoading = false,
            busyMethod = null,
            error = null
        )
    }

    // The app's entry into the flow this view model last entered ([enter]).
    private var entered: Long? = null

    /**
     * The flow shown for the app's [entry] into it ([AuthNavigation]): for an
     * entry not yet entered, back to the email step as [resetForLogin] puts
     * it, keeping a pending network sign-in that came back with the process
     * ([restored]), as one the system ended while the user fetched the
     * emailed code. One held from earlier in this process was left behind by
     * a flow since left, and goes. The flow shown again for the same entry,
     * as the activity recreated shows it, keeps where it is.
     */
    fun enter(entry: Long) {
        if (entered == entry) return
        entered = entry
        val token = networkToken
        val proof = networkProof
        val network = _uiState.value.networkHeld
        val keep = restored
        restored = false
        resetForLogin()
        if (keep && token != null && proof != null && network != null) {
            networkToken = token
            networkProof = proof
            held(network)
            _uiState.value = _uiState.value.copy(networkHeld = network)
        }
    }

    /**
     * The app left the sign-in flow for a stage of its own (an account to
     * choose, an identity to make, the app itself): a pending network
     * sign-in goes with it, so a later login, perhaps another user's, does
     * not carry it.
     */
    fun leave() {
        networkToken = null
        networkProof = null
        held(null)
        _uiState.value = _uiState.value.copy(networkHeld = null)
    }

    /**
     * Back to the email step after a sign-in the app's start-up refused once
     * it was made, saying why: [failure]. The account's session is already
     * dropped.
     */
    fun refuse(failure: MochiError) {
        resetForLogin()
        _uiState.value = _uiState.value.copy(error = failure)
    }

    /** Stop the spinner a finished sign-in left running, once the app has stopped
     *  starting up without reaching its content. */
    fun stopLoading() {
        _uiState.value = _uiState.value.copy(isLoading = false, busyMethod = null)
    }

    /** Return from the per-account method step to email entry, keeping the
     *  typed email and the server method config but clearing any in-progress
     *  code/recovery input. Mirrors the mockup's "Back" affordance. */
    fun backToEmailEntry() {
        _uiState.value = _uiState.value.copy(
            beginResult = null,
            codeSent = false,
            code = "",
            totpCode = "",
            recoveryCode = "",
            error = null
        )
    }

    /** Clear the recovery-code input when leaving the recovery step. */
    fun clearRecovery() {
        _uiState.value = _uiState.value.copy(recoveryCode = "", error = null)
    }

    fun validateServer() {
        val url = _uiState.value.serverUrl.trim()
        if (url.isBlank()) {
            _uiState.value = _uiState.value.copy(
                error = MochiError.Unknown(AppContext.get().getString(R.string.error_enter_server_url))
            )
            return
        }

        // Parse before persisting: setServerUrl stores whatever it is given and
        // the request is retargeted from it, so an unparseable entry would
        // validate against the previously pinned server. An http:// server the
        // platform's cleartext policy refuses is refused here rather than at
        // the first request, which surfaces as an opaque connection failure.
        val parsed = url.toHttpUrlOrNull()
        if (parsed != null && !permitted(parsed)) {
            _uiState.value = _uiState.value.copy(
                error = MochiError.Local(R.string.error_server_https)
            )
            return
        }
        // A user name or password in the address is refused: the server is
        // stored as its origin alone (SessionManager.setServerUrl).
        if (parsed == null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            _uiState.value = _uiState.value.copy(
                error = MochiError.Unknown(AppContext.get().getString(R.string.error_enter_server_url))
            )
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                sessionManager.setServerUrl(url)
                val methods = authRepository.getAvailableMethods()
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    serverValidated = true,
                    methods = methods
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun beginLogin() {
        val email = _uiState.value.email.trim()
        if (email.isBlank()) {
            _uiState.value = _uiState.value.copy(
                error = MochiError.Unknown(AppContext.get().getString(R.string.error_enter_email))
            )
            return
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                val result = authRepository.beginLogin(email)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    beginResult = result
                )
                // When email code is the only allowed factor there's no choice
                // to make, so send the code immediately and drop the user
                // straight onto the code input.
                if (result.allowed.singleOrNull() == "email") {
                    requestEmailCode()
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun requestEmailCode() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                busyMethod = "email",
                error = null
            )
            try {
                authRepository.requestCode(_uiState.value.email.trim())
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    codeSent = true
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun verifyCode() {
        val code = _uiState.value.code.trim()
        if (code.isBlank()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                handleAuthResult(authRepository.verifyCode(code, networkToken, networkProof))
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun verifyTotp() {
        val code = _uiState.value.totpCode.trim()
        if (code.isBlank()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                handleAuthResult(
                    authRepository.verifyTotp(_uiState.value.email.trim(), code, networkToken, networkProof)
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun completeMfa() {
        val partial = _uiState.value.mfaPartial ?: return
        val emailCode = _uiState.value.mfaEmailCode.trim().ifBlank { null }
        val totpCode = _uiState.value.mfaTotpCode.trim().ifBlank { null }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                handleAuthResult(authRepository.completeMfa(partial, emailCode, totpCode, networkToken, networkProof))
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun beginPasskeyAuth() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                busyMethod = "passkey",
                error = null
            )
            try {
                // Judged by the server that answered the options, and
                // finished there or nowhere.
                val challenge = authRepository.beginPasskey()
                val credential = passkeyManager.authenticate(challenge.options, challenge.origin)
                handleAuthResult(
                    authRepository.finishPasskey(
                        origin = challenge.origin,
                        ceremony = challenge.ceremony,
                        id = credential.id,
                        rawId = credential.rawId,
                        type = credential.type,
                        clientDataJSON = credential.clientDataJSON,
                        authenticatorData = credential.authenticatorData,
                        signature = credential.signature,
                        network = networkToken,
                        proof = networkProof
                    )
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun verifyRecoveryCode() {
        val code = _uiState.value.recoveryCode.trim()
        if (code.isBlank()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                handleAuthResult(
                    authRepository.verifyRecoveryCode(_uiState.value.email.trim(), code, networkToken, networkProof)
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun createIdentity() {
        val name = _uiState.value.identityName.trim()
        if (name.isBlank()) {
            _uiState.value = _uiState.value.copy(
                error = MochiError.Unknown(AppContext.get().getString(R.string.error_enter_name))
            )
            return
        }

        val privacy = _uiState.value.identityPrivacy
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, busyMethod = null, error = null)
            try {
                authRepository.createIdentity(name, privacy)
                _uiState.value = _uiState.value.copy(authComplete = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    /**
     * Begin signing in with [provider]. A Mastodon or Bluesky account first
     * asks for its server or handle ([networkAsks]), offering the one its
     * last sign-in on this server began with ([NetworkStore]), and begins
     * once that is given ([confirmNetworkPrompt]).
     */
    fun startOAuth(provider: String, scheme: String) {
        if (networkAsks(provider) != null) {
            networkScheme = scheme
            val remembered = NetworkStore.get(AppContext.get(), sessionManager.server.value, provider)
            _uiState.value = _uiState.value.copy(networkPrompt = provider, networkValue = remembered, error = null)
            return
        }
        beginOAuth(provider, scheme)
    }

    fun updateNetworkValue(value: String) {
        _uiState.value = _uiState.value.copy(networkValue = value, error = null)
    }

    fun dismissNetworkPrompt() {
        networkScheme = null
        _uiState.value = _uiState.value.copy(networkPrompt = null, networkValue = "")
    }

    /** Begin the sign-in the network prompt asked for, with what was typed. */
    fun confirmNetworkPrompt() {
        val provider = _uiState.value.networkPrompt ?: return
        val scheme = networkScheme ?: return
        val value = _uiState.value.networkValue.trim()
        if (value.isEmpty()) return
        dismissNetworkPrompt()
        when (networkAsks(provider)) {
            NetworkAsks.SERVER -> beginOAuth(provider, scheme, server = value)
            NetworkAsks.HANDLE -> beginOAuth(provider, scheme, handle = value)
            null -> Unit
        }
    }

    private fun beginOAuth(provider: String, scheme: String, server: String? = null, handle: String? = null) {
        // The Mochi server the sign-in begins on, which keeps what it began with.
        val origin = sessionManager.server.value
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                busyMethod = provider,
                error = null
            )
            try {
                val verifier = OAuthPkce.generateVerifier()
                val challenge = OAuthPkce.challengeFor(verifier)
                val begun = authRepository.beginOAuth(provider, scheme, challenge, server, handle, join = networkToken != null)
                // Record verifier and nonce only once the server answers: a
                // verifier left by a failed /begin satisfies the ceremony check
                // with no nonce to disagree.
                sessionManager.saveOAuthVerifier(verifier, begun.nonce)
                // The provider a return names in its refusal is the one this
                // ceremony began with, recorded with it: a begin that fails
                // leaves the earlier ceremony, and its provider, in place.
                oauthProvider = provider
                // Offered again the next time, once the server has begun with it.
                (server ?: handle)?.let { NetworkStore.set(AppContext.get(), origin, provider, it) }
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    oauthLaunchUrl = begun.url
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun consumeOAuthLaunchUrl() {
        _uiState.value = _uiState.value.copy(oauthLaunchUrl = null)
    }

    /**
     * Clear the one-shot auth signals before AuthNavigation re-mounts. The
     * activity-scoped ViewModel outlives it, so a stale `authComplete` would
     * immediately re-authenticate the session the user just left.
     */
    fun consumeAuthComplete() {
        _uiState.value = _uiState.value.copy(authComplete = false)
    }

    /** Clear the one-shot [AuthUiState.networkPending] once the flow is at the email step. */
    fun consumeNetworkPending() {
        _uiState.value = _uiState.value.copy(networkPending = null)
    }

    private fun completeOAuth(code: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                busyMethod = oauthProvider,
                error = null
            )
            try {
                val verifier = sessionManager.consumeOAuthVerifier()
                if (verifier == null) {
                    _uiState.value = _uiState.value.copy(
                        isLoading = false,
                        error = MochiError.Local(R.string.stepup_error_oauth)
                    )
                    return@launch
                }
                handleAuthResult(authRepository.exchangeOAuth(code, verifier, networkToken, networkProof))
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    /**
     * Tell the user, as a login is made, that the Mastodon or Bluesky account
     * whose pending identity it carried ([AuthUiState.networkHeld]) was not
     * added: [joined] false, the identity having expired or been spent, or
     * being another user's. A toast, which outlasts the sign-in screen the
     * login closes; signing in with the account again adds it.
     */
    private fun reportNotAdded(joined: Boolean?) {
        val network = _uiState.value.networkHeld ?: return
        if (joined != false) return
        val context = AppContext.get()
        Toast.makeText(
            context,
            context.getString(R.string.auth_network_not_added, providerName(network)),
            Toast.LENGTH_LONG
        ).show()
    }

    private suspend fun handleAuthResult(result: AuthResult) {
        when (result) {
            is AuthResult.Success -> {
                // The login spent the pending identity it carried.
                reportNotAdded(result.joined)
                networkToken = null
                networkProof = null
                held(null)
                _uiState.value = _uiState.value.copy(authComplete = true, networkHeld = null)
            }
            is AuthResult.NeedsIdentity -> {
                reportNotAdded(result.joined)
                networkToken = null
                networkProof = null
                held(null)
                // Read before the step opens, so a session put in place while
                // it is open is never taken for the one it is shown for.
                val occupant = sessionManager.occupant()
                identifying = occupant.session?.takeIf { occupant.identity == null }
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    needsIdentity = true,
                    networkHeld = null
                )
            }
            is AuthResult.NeedsMfa -> {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    mfaPartial = result.partial,
                    mfaRemaining = result.remaining,
                    mfaUnsent = result.unsent
                )
            }
            is AuthResult.Pending -> {
                // Nobody is signed in: the account waits on the login the
                // email step makes, which carries the token to join it.
                networkToken = result.token
                networkProof = result.proof
                held(result.network)
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    busyMethod = null,
                    networkPending = result.network,
                    networkHeld = result.network
                )
            }
        }
    }
}

/** What a network provider asks for before its sign-in can begin. */
enum class NetworkAsks { SERVER, HANDLE }

/** Mastodon asks for the account's server, Bluesky for its handle; the other providers ask nothing. */
fun networkAsks(provider: String): NetworkAsks? = when (provider) {
    "mastodon" -> NetworkAsks.SERVER
    "bluesky" -> NetworkAsks.HANDLE
    else -> null
}

/**
 * Why a sign-in through a provider was refused, from the code core's return
 * carries, as the web's login page says it. [provider] is the one the sign-in
 * began with, named where the message names one; where the app no longer
 * knows it, the message has a sentence of its own that names none. A code
 * with no message of its own, as `provider_error` and `server_error`, gets the
 * general one.
 */
fun oauthRefusal(code: String, provider: String?): MochiError {
    val name = provider?.let(::providerName)
    return when (code) {
        "access_denied" -> MochiError.Local(R.string.auth_oauth_cancelled)
        "signup_disabled" -> MochiError.Local(R.string.auth_oauth_signup_disabled)
        "email_exists" ->
            if (name != null) MochiError.Local(R.string.auth_oauth_email_exists, listOf(name))
            else MochiError.Local(R.string.auth_oauth_email_exists_unnamed)
        "email_unverified" ->
            if (name != null) MochiError.Local(R.string.auth_oauth_email_unverified, listOf(name))
            else MochiError.Local(R.string.auth_oauth_email_unverified_unnamed)
        "oauth_disallowed" -> MochiError.Local(R.string.auth_oauth_disallowed)
        "already_linked" ->
            if (name != null) MochiError.Local(R.string.auth_oauth_already_linked, listOf(name))
            else MochiError.Local(R.string.auth_oauth_already_linked_unnamed)
        "state_invalid" -> MochiError.Local(R.string.auth_oauth_expired)
        "suspended" -> MochiError.Local(R.string.auth_oauth_suspended)
        "unknown_provider" -> MochiError.Local(R.string.auth_oauth_unknown_provider)
        else -> MochiError.Local(R.string.auth_oauth_failed)
    }
}

/**
 * Whether the app may connect to [url]: always over HTTPS, and over plain HTTP
 * only where the platform's network security policy allows it - nowhere in a
 * release build, this machine in a debug build.
 */
private fun permitted(url: HttpUrl): Boolean =
    url.isHttps || NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(url.host)

/** The saved-state keys of a pending network sign-in ([AuthViewModel]). */
private const val NETWORK_TOKEN = "network.token"
private const val NETWORK_PROOF = "network.proof"
private const val NETWORK_HELD = "network.held"
