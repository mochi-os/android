// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.i18n.AppContext
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapEmpty
import org.mochios.android.api.unwrapRaw
import org.mochios.settings.R
import org.mochios.settings.api.ConnectedAccount
import org.mochios.settings.api.ConnectedAccountsApi
import org.mochios.settings.api.Device
import org.mochios.settings.api.Provider
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.StepUpController
import javax.inject.Inject

data class ConnectedAccountsUiState(
    val isLoading: Boolean = true,
    val accounts: List<ConnectedAccount> = emptyList(),
    val providers: List<Provider> = emptyList(),
    val devices: List<Device> = emptyList(),
    val error: MochiError? = null,
)

@HiltViewModel
class ConnectedAccountsViewModel @Inject constructor(
    private val api: ConnectedAccountsApi,
    private val stepUpClient: SettingsStepUpClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ConnectedAccountsUiState())
    val uiState: StateFlow<ConnectedAccountsUiState> = _uiState.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    /**
     * Step-up gate for a hosted network account's removal, which takes it
     * off its network with everything it published, as the Networks screen's
     * does. The removal reports its own failure; this reports only a failure
     * to start one. Its proof is held to the server that issued it
     * ([SettingsStepUpClient.pin]).
     */
    val stepUp = StepUpController(
        client = stepUpClient,
        scope = viewModelScope,
        onError = { e -> _uiState.value = _uiState.value.copy(error = e.toMochiError()) },
    )

    init { refresh() }

    /**
     * Read the accounts. A [quiet] read, after an action, leaves the list on
     * screen while it is read again rather than blanking it to a spinner.
     */
    fun refresh(quiet: Boolean = false) {
        viewModelScope.launch {
            if (!quiet) _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val provs = api.providers().unwrapRaw()
                val accs = api.list().unwrapRaw()
                val devs = api.devices().unwrapRaw()
                _uiState.value = ConnectedAccountsUiState(
                    isLoading = false,
                    providers = provs,
                    accounts = accs,
                    devices = devs,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    fun addAccount(type: String, fields: Map<String, String>) = mutate {
        val payload = HashMap<String, String>(fields.size + 1)
        payload["type"] = type
        for ((k, v) in fields) if (v.isNotBlank()) payload[k] = v
        api.add(payload).unwrapRaw()
    }

    /**
     * Remove [account]: a hosted network account behind a step-up whose
     * proof the removal spends, any other at once.
     */
    fun remove(account: ConnectedAccount) {
        if (account.hosted == true) {
            stepUp.request { token -> mutate { api.remove(account.id, token, stepUpClient.pin(token)).unwrapEmpty() } }
        } else {
            mutate { api.remove(account.id).unwrapEmpty() }
        }
    }

    /** Forget a device: the server drops its push account with it. */
    fun forgetDevice(id: String) = mutate { api.forgetDevice(id).unwrapEmpty() }

    fun update(id: String, fields: Map<String, String>) = mutate {
        val payload = HashMap<String, String>(fields.size + 1)
        payload["id"] = id
        payload.putAll(fields)
        api.update(payload).unwrapEmpty()
    }

    /**
     * The notify switch: it moves on the tap, and goes back if the server
     * refuses, unless a later tap has moved it since, as the RSS feeds' do.
     */
    fun toggleNotifyDefault(id: String, enabled: Boolean) {
        val value = if (enabled) 1 else 0
        val before = _uiState.value.accounts.firstOrNull { it.id == id }?.enabled ?: return
        setNotifyShown(id, value)
        viewModelScope.launch {
            try {
                api.update(mapOf("id" to id, "enabled" to if (enabled) "1" else "0")).unwrapEmpty()
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_uiState.value.accounts.any { it.id == id && it.enabled == value }) setNotifyShown(id, before)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    private fun setNotifyShown(id: String, enabled: Int) {
        _uiState.value = _uiState.value.copy(
            accounts = _uiState.value.accounts.map { if (it.id == id) it.copy(enabled = enabled) else it },
        )
    }

    fun setAiDefault(id: String) = mutate {
        api.setDefault(account = id, type = "ai").unwrapEmpty()
    }

    fun verify(id: String, code: String) {
        viewModelScope.launch {
            try {
                val ok = api.verify(id = id, code = code).unwrapRaw()
                _toasts.emit(
                    string(if (ok) R.string.accounts_verified else R.string.accounts_verify_invalid)
                )
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun resend(id: String) {
        viewModelScope.launch {
            try {
                api.verify(id = id, code = null).unwrapRaw()
                _toasts.emit(string(R.string.accounts_verify_sent))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun test(id: String) {
        viewModelScope.launch {
            try {
                val result = api.test(id).unwrapRaw()
                _toasts.emit(
                    result.message.ifBlank {
                        string(if (result.success) R.string.accounts_test_sent else R.string.accounts_test_failed)
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    private fun mutate(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** Dismiss a surfaced error once the screen has shown it. */
    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /** Resource lookup from the view model, as AuthViewModel does. */
    private fun string(id: Int): String = AppContext.get().getString(id)
}
