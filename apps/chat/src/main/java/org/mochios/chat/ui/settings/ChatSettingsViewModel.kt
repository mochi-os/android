// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chat.ui.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.NaturalCompare
import org.mochios.chat.model.ChatDetail
import org.mochios.chat.model.ChatMember
import org.mochios.chat.model.Friend
import org.mochios.chat.repository.ChatRepository
import javax.inject.Inject

data class ChatSettingsUiState(
    val chat: ChatDetail = ChatDetail(),
    val identity: String = "",
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val error: MochiError? = null,
    val leftOrDeleted: Boolean = false,
    val friends: List<Friend> = emptyList(),
    val isLoadingFriends: Boolean = false,
    val notice: MochiError? = null,
) {
    /**
     * A chat between two people, as the server holds one: its name is each
     * side's own label for the other, and it takes no third member. The
     * server says which it is; one whose chat app predates that is read by
     * its roster, two members, no one relayed, on no account.
     */
    val pair: Boolean
        get() = chat.pair?.let { it == 1 }
            ?: (chat.account.isEmpty() && chat.members.size == 2 && chat.members.none { it.relay.isNotEmpty() })
}

@HiltViewModel
class ChatSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ChatRepository,
) : ViewModel() {

    private val chatId: String = savedStateHandle["chatId"] ?: ""

    private val _uiState = MutableStateFlow(ChatSettingsUiState())
    val uiState: StateFlow<ChatSettingsUiState> = _uiState.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val view = repository.viewChat(chatId)
                _uiState.value = _uiState.value.copy(
                    chat = view.chat,
                    identity = view.identity,
                    isLoading = false
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    /** Rename the chat; [onSaved] runs once the server has taken the name. */
    fun rename(newName: String, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true)
            try {
                repository.renameChat(chatId, newName)
                _uiState.value = _uiState.value.copy(
                    chat = _uiState.value.chat.copy(name = newName),
                    isSaving = false
                )
                onSaved()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSaving = false, notice = e.toMochiError())
            }
        }
    }

    /**
     * Start a group of this chat's other member and [joining], named [name]:
     * a chat between two takes no third member, its name being each side's
     * own label for the other. [onCreated] runs with the new chat's id.
     */
    fun startGroup(name: String, joining: String, onCreated: (String) -> Unit) {
        val state = _uiState.value
        val other = state.chat.members.firstOrNull { it.id != state.identity }?.id ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true)
            try {
                val created = repository.createChat(name, listOf(other, joining))
                _uiState.value = _uiState.value.copy(isSaving = false)
                if (created.id.isNotEmpty()) onCreated(created.id)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isSaving = false, notice = e.toMochiError())
            }
        }
    }

    /** Add a member; [onAdded] runs once the server has added them. */
    fun addMember(memberId: String, onAdded: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.addMember(chatId, memberId)
                onAdded()
                load()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(notice = e.toMochiError())
            }
        }
    }

    fun loadFriends() {
        _uiState.value = _uiState.value.copy(isLoadingFriends = true)
        viewModelScope.launch {
            try {
                val data = repository.getNewChatData()
                _uiState.value = _uiState.value.copy(
                    friends = data.friends.sortedWith(compareBy(NaturalCompare) { it.name }),
                    isLoadingFriends = false,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoadingFriends = false,
                    notice = e.toMochiError(),
                )
            }
        }
    }

    fun clearNotice() {
        _uiState.value = _uiState.value.copy(notice = null)
    }

    fun removeMember(member: ChatMember) {
        viewModelScope.launch {
            try {
                repository.removeMember(chatId, member.id)
                _uiState.value = _uiState.value.copy(
                    chat = _uiState.value.chat.copy(
                        members = _uiState.value.chat.members.filterNot { it.id == member.id }
                    )
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(notice = e.toMochiError())
            }
        }
    }

    fun deleteLocally() {
        viewModelScope.launch {
            try {
                repository.deleteChat(chatId)
                _uiState.value = _uiState.value.copy(leftOrDeleted = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(notice = e.toMochiError())
            }
        }
    }
}
