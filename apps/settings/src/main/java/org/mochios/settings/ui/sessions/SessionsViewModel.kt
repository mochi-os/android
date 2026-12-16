// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.sessions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapRaw
import org.mochios.android.api.userMessage
import org.mochios.android.util.NaturalCompare
import org.mochios.settings.api.AppToken
import org.mochios.settings.api.OtherToken
import org.mochios.settings.api.SessionsApi
import org.mochios.settings.api.Session
import org.mochios.settings.api.TokenApp
import javax.inject.Inject

data class SessionsUiState(
    val isLoading: Boolean = true,
    val error: MochiError? = null,
    /** Sorted accessed-desc; the server flags the caller's own session. */
    val sessions: List<Session> = emptyList(),
    /** Sign-ins by other networks' apps and minted passwords, most recently used first. */
    val signins: List<OtherToken> = emptyList(),
    val passwords: List<OtherToken> = emptyList(),
    /** The tokens apps minted for the user, by app; empty where the server lists none. */
    val tokens: List<TokenGroup> = emptyList(),
    /** The session or token being revoked; its confirmation stays open until the server answers. */
    val revoking: String? = null,
)

/** An app's tokens, most recently used first. */
data class TokenGroup(val app: TokenApp, val tokens: List<AppToken>)

/** Tokens most recently used first, then most recently made. */
internal fun recentFirst(tokens: List<OtherToken>): List<OtherToken> =
    tokens.sortedWith(compareByDescending<OtherToken> { it.used }.thenByDescending { it.created })

/** The apps' tokens, one group per app by its name, each app's most recently used first. */
internal fun tokenGroups(tokens: List<AppToken>): List<TokenGroup> =
    tokens.groupBy { it.app.id }.values
        .map { group ->
            TokenGroup(
                group.first().app,
                group.sortedWith(compareByDescending<AppToken> { it.used }.thenByDescending { it.created }),
            )
        }
        .sortedWith(compareBy(NaturalCompare) { it.app.name })

@HiltViewModel
class SessionsViewModel @Inject constructor(
    private val api: SessionsApi,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SessionsUiState())
    val uiState: StateFlow<SessionsUiState> = _uiState.asStateFlow()

    init { refresh() }

    /**
     * Read the sessions. A [quiet] read, after a revocation, leaves the list
     * on screen while it is read again rather than blanking it to a spinner.
     */
    fun refresh(quiet: Boolean = false) {
        viewModelScope.launch {
            if (!quiet) _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val answer = api.listSessions().unwrapRaw()
                _uiState.value = SessionsUiState(
                    isLoading = false,
                    sessions = answer.sessions.sortedByDescending { it.accessed },
                    signins = recentFirst(answer.signins),
                    passwords = recentFirst(answer.passwords),
                    tokens = tokenGroups(answer.tokens.orEmpty()),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    /**
     * Revoke a session. [onDone] hears null once it is revoked, or why it was
     * refused, which the confirmation still open says.
     */
    fun revoke(id: String, onDone: (String?) -> Unit) =
        revoking(id, onDone) { api.revokeSession(id).unwrapRaw() }

    /** Revoke a sign-in by another app, a minted password or an app's token, as [revoke]. */
    fun revokeToken(hash: String, onDone: (String?) -> Unit) =
        revoking(hash, onDone) { api.revokeToken(hash).unwrapRaw() }

    private fun revoking(key: String, onDone: (String?) -> Unit, call: suspend () -> Unit) {
        if (_uiState.value.revoking != null) return
        _uiState.value = _uiState.value.copy(revoking = key)
        viewModelScope.launch {
            try {
                call()
                _uiState.value = _uiState.value.copy(revoking = null)
                onDone(null)
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(revoking = null)
                onDone(e.toMochiError().userMessage())
            }
        }
    }

    /** Dismiss a surfaced error once the screen has shown it. */
    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}
