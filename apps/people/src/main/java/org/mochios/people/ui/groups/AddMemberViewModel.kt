// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.groups

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.android.util.catching
import org.mochios.people.model.Group
import org.mochios.people.model.GroupMemberType
import org.mochios.people.model.LocalUser
import org.mochios.people.repository.PeopleRepository
import java.text.Normalizer
import javax.inject.Inject

/** The marks NFD splits off a letter: "é" as "e" and its accent. */
private val Combining = Regex("[\\u0300-\\u036f]")

private fun fold(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD).replace(Combining, "").lowercase()

/**
 * Whether [haystack] holds [needle], either case and accent, as the web's
 * searchMatches: "jose" finds "José". The spaces around a search are not
 * part of it, and a blank one matches everything.
 */
internal fun searchMatches(haystack: String, needle: String): Boolean {
    val query = needle.trim()
    if (query.isEmpty()) return true
    return fold(haystack).contains(fold(query))
}

/**
 * Add-member search over local users, the user's friends and groups,
 * interleaved in one list where web uses tabs.
 */
@HiltViewModel
class AddMemberViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: PeopleRepository,
) : ViewModel() {

    /** The group the new member joins. */
    val groupId: String = savedStateHandle.get<String>("id").orEmpty()

    data class SearchResult(
        val id: String,
        val name: String,
        val type: GroupMemberType,
    )

    data class UiState(
        val searchQuery: String = "",
        val searchLoading: Boolean = false,
        val searchError: MochiError? = null,
        val searchResults: List<SearchResult> = emptyList(),
        val isSaving: Boolean = false,
        val error: MochiError? = null,
        val added: Boolean = false,
    ) {
        /**
         * The state once [query] is typed: searching from the first keystroke,
         * since until the pause ends there is no search for what is typed and
         * nothing may read as "no people found".
         */
        fun typed(query: String): UiState =
            copy(searchQuery = query, searchLoading = query.isNotBlank(), searchError = null)
    }

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Ids the results must not offer: the members the group already has, and
     * the group itself, which cannot be its own member.
     */
    private var excluded: Set<String> = setOf(groupId)

    private var searchJob: Job? = null

    init {
        loadExisting()
    }

    /**
     * Loads the members to exclude from results; on failure search still works
     * and the server rejects duplicates.
     */
    private fun loadExisting() {
        if (groupId.isBlank()) return
        viewModelScope.launch {
            val detail = catching { repository.getGroup(groupId) }.getOrNull() ?: return@launch
            excluded = detail.members.map { member -> member.member }.toSet() + groupId
        }
    }

    fun search(query: String) {
        _state.update { state -> state.typed(query) }
        searchJob?.cancel()
        if (query.isBlank()) {
            _state.update { state ->
                state.copy(
                    searchResults = emptyList(),
                    searchLoading = false,
                    searchError = null,
                )
            }
            return
        }
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            try {
                // The people search is the primary fetch: a failure reaches the
                // catch below and the screen's error state. The groups merge
                // stays best-effort.
                val users = repository.searchLocalUsers(query)
                    .filter { user -> user.id !in excluded }
                    .map { user -> SearchResult(user.id, user.name, GroupMemberType.USER) }

                // The user's friends beside the directory's people: a friend
                // whose profile is private is in no directory, and the server
                // takes them as members all the same. Matched as the web's
                // contacts list matches, on the user's label and the
                // directory's name, either case and accent; best-effort, as
                // the groups are.
                val found = users.map { user -> user.id }.toSet()
                val friends = catching { repository.listContacts() }
                    .getOrNull()?.contacts.orEmpty()
                    .filter { contact ->
                        contact.friend && contact.person.isNotBlank() &&
                            contact.person !in excluded && contact.person !in found &&
                            (searchMatches(contact.name, query) || searchMatches(contact.directory, query))
                    }
                    .distinctBy { contact -> contact.person }
                    .map { contact ->
                        SearchResult(contact.person, contact.name.ifBlank { contact.directory }, GroupMemberType.USER)
                    }

                val groups = catching { repository.listGroups() }
                    .getOrDefault(emptyList<Group>())
                    .filter { group -> group.id !in excluded && searchMatches(group.name, query) }
                    .map { group -> SearchResult(group.id, group.name, GroupMemberType.GROUP) }

                val merged = (users + friends + groups)
                    .sortedWith(compareBy(NaturalCompare) { result -> result.name })

                _state.update { state ->
                    state.copy(searchLoading = false, searchResults = merged)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(searchLoading = false, searchError = e.toMochiError())
                }
            }
        }
    }

    /** Adds [result] to the group and reports it back through [UiState.added]. */
    fun addMember(result: SearchResult) {
        if (_state.value.isSaving) return
        viewModelScope.launch {
            _state.update { state -> state.copy(isSaving = true, error = null) }
            try {
                repository.addGroupMember(groupId, result.id, result.type)
                _state.update { state -> state.copy(isSaving = false, added = true) }
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(isSaving = false, error = e.toMochiError())
                }
            }
        }
    }
}
