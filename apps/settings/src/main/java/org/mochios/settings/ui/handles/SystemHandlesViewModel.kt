// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.handles

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapEmpty
import org.mochios.android.api.unwrapRaw
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.settings.R
import org.mochios.settings.api.Availability
import org.mochios.settings.api.NetworksApi
import org.mochios.settings.api.RegistryAccount
import org.mochios.settings.api.RegistryHandle
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.StepUpController
import org.mochios.settings.ui.networks.failureText
import javax.inject.Inject

/** Why a gift was refused, and whether it is the user named who was not found. */
data class GiveRefusal(val message: String, val user: Boolean = false)

data class SystemHandlesUiState(
    val isLoading: Boolean = true,
    /** A page of the search, in the server's order: by domain, then each handle with the names under it. */
    val handles: List<RegistryHandle> = emptyList(),
    /** How many handles the search matches. */
    val count: Int = 0,
    val search: String = "",
    val limit: Int = 25,
    val offset: Int = 0,
    val domains: List<String> = emptyList(),
    /** Whether the server's core can give a handle to another user. */
    val give: Boolean = false,
    val error: MochiError? = null,
    val busy: Set<String> = emptySet(),
) {
    /** Whether the screen offers a gift: the core gives, and there is a domain to give on. */
    val offering: Boolean get() = give && domains.isNotEmpty()
}

/**
 * The owner's list of every handle with its holder (the federation plan,
 * phase 10), where the owner releases handles, takes names, the protected
 * ones included, gives handles to users, and takes a hosted Bluesky account
 * down or restores it.
 */
@HiltViewModel
class SystemHandlesViewModel @Inject constructor(
    private val api: NetworksApi,
    private val stepUpClient: SettingsStepUpClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SystemHandlesUiState())
    val uiState: StateFlow<SystemHandlesUiState> = _uiState.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /**
     * Step-up gate for a release, which removes a user's accounts on the
     * handle with all they published, as the administrator's other
     * destructive actions are gated. The release itself reports its own
     * failure; this reports only a failure to start one. The release holds
     * its proof to the server that issued it ([SettingsStepUpClient.pin]).
     */
    val stepUp = StepUpController(
        client = stepUpClient,
        scope = viewModelScope,
        onError = { e -> viewModelScope.launch { _messages.emit(failureText(e, R.string.networks_release_failed)) } },
    )

    private var refreshJob: Job? = null
    private var searchJob: Job? = null

    init { refresh() }

    /** Load the page the current search and offset ask for, dropping any older load. */
    fun refresh(quiet: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            if (!quiet) _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            val s = _uiState.value
            try {
                val answer = api.registry(search = s.search, limit = s.limit, offset = s.offset).unwrapRaw()
                // Releasing the last handle of a page leaves the offset past
                // the end: step back to the last page that still has handles.
                if (s.offset > 0 && s.offset >= answer.count) {
                    _uiState.value = _uiState.value.copy(offset = maxOf(0, (answer.count - 1) / s.limit * s.limit))
                    refresh(quiet)
                    return@launch
                }
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    handles = answer.handles,
                    count = answer.count,
                    domains = answer.domains,
                    give = answer.give,
                    error = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    /** A new search starts at the first page, once typing pauses. */
    fun setSearch(value: String) {
        _uiState.value = _uiState.value.copy(search = value, offset = 0)
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            refresh()
        }
    }

    fun setLimit(limit: Int) {
        _uiState.value = _uiState.value.copy(limit = limit, offset = 0)
        refresh()
    }

    fun nextPage() {
        val s = _uiState.value
        if (s.offset + s.limit >= s.count) return
        _uiState.value = s.copy(offset = s.offset + s.limit)
        refresh()
    }

    fun previousPage() {
        val s = _uiState.value
        if (s.offset == 0) return
        _uiState.value = s.copy(offset = maxOf(0, s.offset - s.limit))
        refresh()
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /** Whether a name may be taken, or why the server could not say. */
    suspend fun available(name: String, domain: String): Result<Availability> = try {
        Result.success(api.available(name, domain).unwrapRaw())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /** Take a name, through the same reservation the user's own Networks screen makes. */
    fun reserve(name: String, domain: String, onReserved: () -> Unit) =
        change("reserve", R.string.networks_reserve_failed) {
            api.reserve(name, domain).unwrapEmpty()
            say(R.string.networks_reserved)
            onReserved()
        }

    /**
     * Give a handle to the user [username] names, as if they had reserved it.
     * [onDone] hears null once the server has it, to close the dialog, or why
     * it refused, for the dialog still open to say.
     */
    fun give(username: String, name: String, domain: String, onDone: (GiveRefusal?) -> Unit) =
        change("give", R.string.handles_give_failed, onFailure = { e ->
            // The server names only an unknown user by its status; every
            // other refusal comes as its words alone.
            val error = e.toMochiError()
            onDone(GiveRefusal(failureText(e, R.string.handles_give_failed), user = error is MochiError.NotFoundError))
        }) {
            api.give(username, name, domain).unwrapEmpty()
            say(R.string.handles_given)
            onDone(null)
        }

    /** Release any user's handle once confirmed, behind a step-up whose proof the release spends. */
    fun release(handle: RegistryHandle) = stepUp.request { token ->
        // Pinned as the proof is handed over: the release may wait its turn,
        // and another step-up proven meanwhile replaces the proof the client
        // knows ([SettingsStepUpClient.pin]).
        val pinned = stepUpClient.pin(token)
        change("${handle.domain}/${handle.name}", R.string.networks_release_failed) {
            api.releaseAny(handle.name, handle.domain, token, pinned).unwrapEmpty()
            say(R.string.networks_released)
        }
    }

    /**
     * Taking a Bluesky account down keeps it and its records but serves
     * nothing of it and tells the relays; restoring undoes that.
     */
    fun takedown(account: RegistryAccount, down: Boolean) = change(account.id, R.string.networks_change_failed) {
        api.takedown(account.did, down).unwrapEmpty()
        say(if (down) R.string.handles_taken_down_done else R.string.handles_restored)
    }

    // Actions run one at a time, in the order tapped: one tapped while another
    // runs waits here instead of being dropped, and shows as busy meanwhile.
    private val queue = Mutex()

    /**
     * Run [block] in its turn. A failure is said in the snackbar, or handed
     * to [onFailure] where a dialog still open asked for the change.
     */
    private fun change(key: String, fallback: Int, onFailure: ((Exception) -> Unit)? = null, block: suspend () -> Unit) {
        // The same action tapped again while it waits or runs is the one tap.
        if (key in _uiState.value.busy) return
        _uiState.update { it.copy(busy = it.busy + key) }
        viewModelScope.launch {
            queue.withLock {
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (onFailure != null) onFailure(e) else _messages.emit(failureText(e, fallback))
                } finally {
                    _uiState.update { it.copy(busy = it.busy - key) }
                }
                refresh(quiet = true)
            }
        }
    }

    private suspend fun say(id: Int) {
        _messages.emit(AppContext.get().getString(id))
    }
}
