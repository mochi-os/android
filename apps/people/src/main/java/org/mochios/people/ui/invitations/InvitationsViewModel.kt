// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.invitations

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.attemptAll
import org.mochios.people.model.FriendInvite
import org.mochios.people.repository.PeopleRepository
import org.mochios.people.util.searchMatches
import javax.inject.Inject

/** One-shot snackbar event emitted after an invite mutation. The screen
 *  collects [events] and shows a Snackbar with the matching string. */
sealed class InvitationsEvent {
    data class Accepted(val name: String) : InvitationsEvent()
    data class Declined(val name: String) : InvitationsEvent()
    data class Cancelled(val name: String) : InvitationsEvent()
    data class PolicyUpdated(val policy: String) : InvitationsEvent()
    // Batch results. `allSucceeded` distinguishes the success toast from the
    // partial-failure one, mirroring web's Promise.allSettled handling.
    data class BatchAccepted(val allSucceeded: Boolean) : InvitationsEvent()
    data class BatchDeclined(val allSucceeded: Boolean) : InvitationsEvent()
    data class BatchCancelled(val allSucceeded: Boolean) : InvitationsEvent()

    /**
     * An action on a list already showing failed, or reading the lists again
     * after one did: the list stays, and the snackbar says why.
     */
    data class Failed(val error: MochiError) : InvitationsEvent()
}

data class InvitationsUiState(
    val isLoading: Boolean = false,
    val received: List<FriendInvite> = emptyList(),
    val sent: List<FriendInvite> = emptyList(),
    val searchQuery: String = "",
    val policy: String = "notify",
    val policyError: MochiError? = null,
    /** Why the policy chosen in the dialog could not be saved, shown in the dialog. */
    val policyFailure: MochiError? = null,
    val settingsDialogOpen: Boolean = false,
    val savingPolicy: Boolean = false,
    val batchInProgress: Boolean = false,
    /** Why the lists could not be read, with none showing. */
    val error: MochiError? = null,
)

@HiltViewModel
class InvitationsViewModel @Inject constructor(
    private val repository: PeopleRepository,
) : ViewModel() {

    private val _events = Channel<InvitationsEvent>(Channel.BUFFERED)
    val events: Flow<InvitationsEvent> = _events.receiveAsFlow()

    private val _uiState = MutableStateFlow(InvitationsUiState())
    val uiState: StateFlow<InvitationsUiState> = _uiState.asStateFlow()

    init {
        refresh()
        loadPolicy()
    }

    /**
     * The lists again. A failure with none showing takes their place; over
     * lists already showing they stay, and the snackbar says why.
     */
    fun refresh() {
        viewModelScope.launch {
            _uiState.update { state -> state.copy(isLoading = true, error = null) }
            try {
                // Preserve server-order on invites (most-recent first) to
                // match the web. Alphabetical sort would scramble the
                // recency cue users expect on an invitations list.
                val response = repository.listContacts()
                _uiState.update { state ->
                    state.copy(isLoading = false, received = response.received, sent = response.sent)
                }
            } catch (e: Exception) {
                val failure = e.toMochiError()
                val state = _uiState.value
                if (state.received.isEmpty() && state.sent.isEmpty()) {
                    _uiState.update { current -> current.copy(isLoading = false, error = failure) }
                } else {
                    _uiState.update { current -> current.copy(isLoading = false) }
                    _events.trySend(InvitationsEvent.Failed(failure))
                }
            }
        }
    }

    private fun loadPolicy() {
        viewModelScope.launch {
            try {
                val prefs = repository.getPreferences()
                _uiState.value = _uiState.value.copy(policy = prefs.invitePolicy, policyError = null)
            } catch (e: Exception) {
                // The dialog shows this and keeps Save disabled: the "notify"
                // default would otherwise read as the saved setting, and
                // saving it would overwrite whatever the user actually chose.
                _uiState.value = _uiState.value.copy(policyError = e.toMochiError())
            }
        }
    }

    fun setSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
    }

    /** The invitations received the search finds by name, either case and accent, as the web's. */
    fun filteredReceived(): List<FriendInvite> =
        _uiState.value.received.filter { searchMatches(it.name, _uiState.value.searchQuery) }

    /** The invitations sent the search finds by name, either case and accent, as the web's. */
    fun filteredSent(): List<FriendInvite> =
        _uiState.value.sent.filter { searchMatches(it.name, _uiState.value.searchQuery) }

    // An action is taken on a list that is showing, so its failure is said in
    // the snackbar and the list stays.
    fun accept(invite: FriendInvite) {
        viewModelScope.launch {
            try {
                repository.acceptInvite(invite.id)
                _events.trySend(InvitationsEvent.Accepted(invite.name))
                refresh()
            } catch (e: Exception) {
                _events.trySend(InvitationsEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun decline(invite: FriendInvite) {
        viewModelScope.launch {
            try {
                repository.ignoreInvite(invite.id)
                _events.trySend(InvitationsEvent.Declined(invite.name))
                refresh()
            } catch (e: Exception) {
                _events.trySend(InvitationsEvent.Failed(e.toMochiError()))
            }
        }
    }

    fun cancel(invite: FriendInvite) {
        viewModelScope.launch {
            try {
                // Cancelling an invitation we sent is the same call that ends a
                // friendship: the contact stays, the invite goes.
                repository.removeFriend(invite.id)
                _events.trySend(InvitationsEvent.Cancelled(invite.name))
                refresh()
            } catch (e: Exception) {
                _events.trySend(InvitationsEvent.Failed(e.toMochiError()))
            }
        }
    }

    // Batch actions act on the full unfiltered list, as web does, one invite at
    // a time. attemptAll rather than `all { }`: `all` stops at the first
    // failure, so one rejected invite would block every one after it.
    fun acceptAll() {
        val list = _uiState.value.received
        if (list.isEmpty() || _uiState.value.batchInProgress) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(batchInProgress = true)
            val allOk = attemptAll(list) { repository.acceptInvite(it.id) }
            _events.trySend(InvitationsEvent.BatchAccepted(allOk))
            _uiState.value = _uiState.value.copy(batchInProgress = false)
            refresh()
        }
    }

    fun declineAll() {
        val list = _uiState.value.received
        if (list.isEmpty() || _uiState.value.batchInProgress) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(batchInProgress = true)
            val allOk = attemptAll(list) { repository.ignoreInvite(it.id) }
            _events.trySend(InvitationsEvent.BatchDeclined(allOk))
            _uiState.value = _uiState.value.copy(batchInProgress = false)
            refresh()
        }
    }

    fun cancelAll() {
        val list = _uiState.value.sent
        if (list.isEmpty() || _uiState.value.batchInProgress) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(batchInProgress = true)
            val allOk = attemptAll(list) { repository.removeFriend(it.id) }
            _events.trySend(InvitationsEvent.BatchCancelled(allOk))
            _uiState.value = _uiState.value.copy(batchInProgress = false)
            refresh()
        }
    }

    fun openSettings() {
        _uiState.update { state -> state.copy(settingsDialogOpen = true, policyFailure = null) }
        // Refresh the policy in case it was changed elsewhere.
        loadPolicy()
    }

    fun closeSettings() {
        _uiState.update { state -> state.copy(settingsDialogOpen = false, policyFailure = null) }
    }

    /** Saves the policy; a refusal stays in the dialog, saying why, so it can be tried again. */
    fun setPolicy(policy: String) {
        viewModelScope.launch {
            _uiState.update { state -> state.copy(savingPolicy = true, policyFailure = null) }
            try {
                repository.setInvitePolicy(policy)
                _uiState.update { state ->
                    state.copy(policy = policy, savingPolicy = false, settingsDialogOpen = false)
                }
                _events.trySend(InvitationsEvent.PolicyUpdated(policy))
            } catch (e: Exception) {
                _uiState.update { state -> state.copy(savingPolicy = false, policyFailure = e.toMochiError()) }
            }
        }
    }
}
