// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.account

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.market.R
import org.mochios.market.model.Account
import org.mochios.market.model.AccountFees
import org.mochios.market.model.StripeStatus
import org.mochios.market.repository.MarketRepository
import javax.inject.Inject

data class SellerSettingsUiState(
    val account: Account? = null,
    val fees: AccountFees? = null,
    val stripeStatus: StripeStatus? = null,
    val isLoading: Boolean = true,
    val activating: Boolean = false,
    val connecting: Boolean = false,
    val checking: Boolean = false,
    val error: MochiError? = null,
) {
    val isSeller: Boolean get() = account?.seller == 1
    val isOnboarded: Boolean get() = account?.onboarded == 1
    val isSellerReady: Boolean get() = isSeller && isOnboarded
    val stripeLinked: Boolean get() = account?.stripe?.isNotBlank() == true
}

/**
 * One-shot events for the seller-settings snackbar host. Errors resolve via
 * [MochiError.userMessage].
 */
sealed interface SellerSettingsEvent {
    data class Error(val error: MochiError) : SellerSettingsEvent
    /** A completed action, named by resource so it is translated. */
    data class Notice(@StringRes val message: Int) : SellerSettingsEvent
}

@HiltViewModel
class SellerSettingsViewModel @Inject constructor(
    private val repo: MarketRepository,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(SellerSettingsUiState())
    val state: StateFlow<SellerSettingsUiState> = _state.asStateFlow()

    private val _events = Channel<SellerSettingsEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    init {
        loadFees()
        // Stripe's OAuth return arrives as this route's arguments. Its state
        // is single-use, so it is taken out of the handle, which
        // outlives a rotation and the process, and completed here once; the
        // completion reads the account after it.
        val stripeReturn = StripeOauthReturn.from(savedStateHandle)
        if (stripeReturn != null) {
            StripeOauthReturn.KEYS.forEach { key -> savedStateHandle.remove<String>(key) }
            completeStripeOauth(stripeReturn)
        } else {
            load(initial = true)
        }
    }

    /**
     * Re-runs the initial load for the error state's retry button.
     */
    fun retry() {
        load(initial = true)
        loadFees()
    }

    private fun load(initial: Boolean) {
        viewModelScope.launch {
            if (initial) _state.value = _state.value.copy(isLoading = true, error = null)
            try {
                val account = repo.getAccount(fresh = !initial)
                _state.value = _state.value.copy(account = account, isLoading = false)
                if (account.onboarded == 1) {
                    refreshStripe()
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(isLoading = false, error = e.toMochiError())
                if (!initial) _events.send(SellerSettingsEvent.Error(e.toMochiError()))
            }
        }
    }

    private fun loadFees() {
        viewModelScope.launch {
            try {
                val fees = repo.getFees()
                _state.value = _state.value.copy(fees = fees)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fees are non-critical; the page falls back to the loading label.
            }
        }
    }

    private fun refreshStripe() {
        viewModelScope.launch {
            try {
                val status = repo.stripeStatus()
                _state.value = _state.value.copy(stripeStatus = status)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Leave the prior status in place; the summary degrades gracefully.
            }
        }
    }

    fun activate() {
        if (_state.value.activating) return
        viewModelScope.launch {
            _state.value = _state.value.copy(activating = true)
            try {
                val account = repo.activateAccount()
                _state.value = _state.value.copy(account = account, activating = false)
            } catch (e: Exception) {
                _state.value = _state.value.copy(activating = false)
                _events.send(SellerSettingsEvent.Error(e.toMochiError()))
            }
        }
    }

    fun connectStripe(returnUrl: String, onUrl: (String) -> Unit) {
        if (_state.value.connecting) return
        viewModelScope.launch {
            _state.value = _state.value.copy(connecting = true)
            try {
                val resp = repo.stripeOnboarding(returnUrl)
                _state.value = _state.value.copy(connecting = false)
                if (resp.url.isNotBlank()) {
                    onUrl(resp.url)
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(connecting = false)
                _events.send(SellerSettingsEvent.Error(e.toMochiError()))
            }
        }
    }

    /**
     * Finish the Stripe Connect ceremony the browser handed back through
     * `mochi://market/stripe/oauth`. The Comptroller answers "1" when the
     * account can take payments, "pending" when it is linked but Stripe wants
     * more from the seller, and no `connected` when the exchange failed; the
     * account is read again whatever the answer, since a refused exchange can
     * follow one that linked it.
     */
    private fun completeStripeOauth(oauth: StripeOauthReturn) {
        viewModelScope.launch {
            _state.value = _state.value.copy(connecting = true)
            try {
                val result = repo.completeStripeOauth(
                    state = oauth.state,
                    error = oauth.error,
                    errorDescription = oauth.errorDescription,
                )
                _events.send(
                    when (result.connected) {
                        "1" -> SellerSettingsEvent.Notice(R.string.market_account_stripe_connected)
                        "pending" -> SellerSettingsEvent.Notice(R.string.market_account_stripe_pending)
                        else -> SellerSettingsEvent.Error(MochiError.Local(R.string.market_account_stripe_connect_failed))
                    },
                )
            } catch (e: Exception) {
                _events.send(SellerSettingsEvent.Error(e.toMochiError()))
            } finally {
                _state.value = _state.value.copy(connecting = false)
            }
            load(initial = true)
        }
    }

    fun checkStatus() {
        if (_state.value.checking) return
        viewModelScope.launch {
            _state.value = _state.value.copy(checking = true)
            try {
                val status = repo.stripeStatus()
                val account = repo.getAccount(fresh = true)
                _state.value = _state.value.copy(
                    stripeStatus = status,
                    account = account,
                    checking = false,
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(checking = false)
                _events.send(SellerSettingsEvent.Error(e.toMochiError()))
            }
        }
    }
}

/**
 * A Stripe OAuth return, as MainActivity hands it over from
 * `mochi://market/stripe/oauth` in the seller settings route's arguments;
 * absent when the screen opened normally. The Comptroller keeps Stripe's code
 * and hands the ceremony back with its state alone.
 */
data class StripeOauthReturn(
    val state: String?,
    val error: String?,
    val errorDescription: String?,
) {
    companion object {
        /** The route arguments a return arrives in. */
        val KEYS = listOf("state", "error", "error_description")

        fun from(handle: SavedStateHandle): StripeOauthReturn? {
            val state = handle.get<String>("state")?.takeIf { it.isNotBlank() } ?: return null
            return StripeOauthReturn(
                state = state,
                error = handle.get<String>("error"),
                errorDescription = handle.get<String>("error_description"),
            )
        }
    }
}
