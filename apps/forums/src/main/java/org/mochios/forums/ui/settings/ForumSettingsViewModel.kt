// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.settings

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
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.model.AccessRule
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.forums.R
import org.mochios.forums.api.ForumPermissions
import org.mochios.forums.model.AiPrompts
import org.mochios.forums.model.AiSettings
import org.mochios.forums.model.Forum
import org.mochios.forums.model.ForumMember
import org.mochios.forums.repository.ForumsRepository
import javax.inject.Inject

data class ForumSettingsUiState(
    val forum: Forum = Forum(),
    /** The viewer's permissions; `manage` gates every editing surface. */
    val permissions: ForumPermissions = ForumPermissions(),
    val isLoading: Boolean = false,
    val error: MochiError? = null,
    val actionMessage: Int? = null,
    val deleted: Boolean = false,
    val unsubscribed: Boolean = false,
    val accessRules: List<AccessRule> = emptyList(),
    /** Levels this forum offers, highest first; empty until access loads. */
    val accessLevels: List<String> = emptyList(),
    val members: List<ForumMember> = emptyList(),
    val aiPrompts: AiPrompts? = null,
    /**
     * The forum's AI mode and account as `ai/prompts/get` answers them to the
     * owner; the forum row leaves the account out. Null until that answer.
     */
    val aiSettings: AiSettings? = null,
    /** Why the AI tab's answer could not be read; the tab offers a retry. */
    val aiError: MochiError? = null,
    val aiAccounts: List<org.mochios.android.model.Account> = emptyList(),
    val userSearchResults: List<org.mochios.forums.model.User> = emptyList(),
    val groups: List<org.mochios.forums.model.Group> = emptyList(),
    val isLoadingGroups: Boolean = false,
    val groupsError: MochiError? = null,
)

@HiltViewModel
class ForumSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ForumsRepository,
    private val stepUpClient: ForumsStepUpClient,
) : ViewModel() {

    val forumId: String = savedStateHandle["forumId"] ?: ""

    private val _uiState = MutableStateFlow(ForumSettingsUiState())
    val uiState: StateFlow<ForumSettingsUiState> = _uiState.asStateFlow()

    /** In-flight searches, each cancelled by the next keystroke. */
    private var userSearchJob: Job? = null

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val info = repository.getForumInfo(forumId)
                // AI accounts are an account-wide list and only ever drive
                // manage-only UI, so skip the call for a viewer who can't manage.
                val accounts = if (info.permissions.manage) {
                    repository.listAiAccounts().sortedWith(compareBy(NaturalCompare) { it.label })
                } else {
                    emptyList()
                }
                _uiState.value = _uiState.value.copy(
                    forum = info.forum,
                    permissions = info.permissions,
                    aiAccounts = accounts,
                    isLoading = false,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    fun rename(newName: String) {
        viewModelScope.launch {
            try {
                repository.renameForum(forumId, newName)
                _uiState.value = _uiState.value.copy(
                    forum = _uiState.value.forum.copy(name = newName),
                    actionMessage = R.string.forums_settings_forum_renamed,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * Canonical entity id for endpoints that reject a fingerprint; [forumId] is
     * usually one.
     */
    private fun entityId(): String {
        val forum = _uiState.value.forum
        return forum.id.ifEmpty { forum.fingerprint.ifEmpty { forumId } }
    }

    /** The step-up deleting a forum published as a community asks for; [StepUpHost] renders it. */
    val stepUp = StepUpController(
        client = stepUpClient,
        scope = viewModelScope,
        onError = { e -> _uiState.value = _uiState.value.copy(error = e.toMochiError()) },
    )

    /**
     * Delete the forum. One published as a community takes the community
     * with it, with what it published and its followers, which signing in
     * again does not bring back, so the user first confirms it is them.
     */
    fun delete() {
        val id = entityId()
        if (_uiState.value.forum.hosted.isNotEmpty()) {
            stepUp.request { token ->
                repository.deleteForum(id, token, stepUpClient.pin(token))
                _uiState.value = _uiState.value.copy(deleted = true)
            }
            return
        }
        viewModelScope.launch {
            try {
                repository.deleteForum(id)
                _uiState.value = _uiState.value.copy(deleted = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** Unsubscribe the viewer from this forum, then leave the settings screen. */
    fun unsubscribe() {
        viewModelScope.launch {
            try {
                repository.unsubscribe(entityId())
                _uiState.value = _uiState.value.copy(unsubscribed = true)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun loadAccess() {
        viewModelScope.launch {
            try {
                val r = repository.getAccess(forumId)
                _uiState.value = _uiState.value.copy(
                    // The API keys each entry by `id`/`level`; the shared UI row
                    // speaks `subject`/`operation`. Entries are grants by
                    // definition — a revoked subject is simply absent.
                    accessRules = r.access
                        .map { entry ->
                            AccessRule(
                                subject = entry.id,
                                operation = entry.level,
                                grant = 1,
                                name = entry.name,
                                isOwner = entry.isOwner,
                            )
                        }
                        .sortedWith(compareBy(NaturalCompare) { rule ->
                            rule.name?.ifBlank { rule.subject } ?: rule.subject
                        }),
                    // The server decides which levels this forum offers; it
                    // lists them lowest-first, the UI shows highest-first.
                    accessLevels = r.levels.reversed(),
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** [onDone] reports whether the grant succeeded, so the add dialog can close or stay. */
    fun setAccess(target: String, level: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.setAccess(forumId, target, level)
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.forums_settings_access_updated,
                )
                loadAccess()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** [onDone] reports whether the revoke succeeded, so its confirmation can close or stay. */
    fun revokeAccess(target: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.revokeAccess(forumId, target)
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.forums_settings_access_revoked,
                )
                loadAccess()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun searchUsers(query: String) {
        // Each keystroke replaces the last: without this a typed name is one
        // request per letter, and a slow early response can land after a later
        // one and overwrite the newer results.
        userSearchJob?.cancel()
        if (query.trim().length < 2) {
            _uiState.value = _uiState.value.copy(userSearchResults = emptyList())
            return
        }
        userSearchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            try {
                val results = repository.searchUsers(query.trim())
                _uiState.value = _uiState.value.copy(userSearchResults = results)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.value = _uiState.value.copy(userSearchResults = emptyList())
            }
        }
    }

    fun loadGroups() {
        // Loading at once, so the dialog never says there are no groups
        // before the answer.
        _uiState.value = _uiState.value.copy(isLoadingGroups = true, groupsError = null)
        viewModelScope.launch {
            try {
                val groups = repository.listGroups()
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(groups = groups, isLoadingGroups = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    groups = emptyList(),
                    isLoadingGroups = false,
                    groupsError = e.toMochiError(),
                )
            }
        }
    }

    fun loadMembers() {
        viewModelScope.launch {
            try {
                val r = repository.getMembers(forumId)
                _uiState.value = _uiState.value.copy(
                    members = r.members.sortedWith(compareBy(NaturalCompare) { it.name })
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** [onDone] reports whether the removal succeeded, so its confirmation can close or stay. */
    fun removeMember(memberId: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.removeMember(forumId, memberId)
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.forums_settings_member_removed,
                )
                loadMembers()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * The "No access" level offered on the row: a deny on every level, and the
     * server drops the membership with it. [onDone] as [removeMember].
     */
    fun blockMember(memberId: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.setAccess(forumId, memberId, "none")
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.forums_settings_member_blocked,
                )
                loadMembers()
                loadAccess()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun saveBanner(banner: String) {
        viewModelScope.launch {
            try {
                repository.setBanner(forumId, banner)
                _uiState.value = _uiState.value.copy(
                    forum = _uiState.value.forum.copy(banner = banner),
                    actionMessage = R.string.forums_settings_banner_saved,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * Load the AI tab: the custom prompts and their defaults, and the forum's
     * AI mode and account, which come from here rather than the forum row - it
     * leaves the account out, and a mode change sends the account the tab
     * holds. A server that does not send them falls back to the row.
     */
    fun loadAiPrompts() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(aiError = null)
            try {
                val answer = repository.getAiPrompts(forumId)
                val forum = _uiState.value.forum
                _uiState.value = _uiState.value.copy(
                    aiPrompts = AiPrompts(prompts = answer.prompts, defaults = answer.defaults),
                    aiSettings = AiSettings(
                        mode = answer.mode ?: forum.aiMode,
                        account = answer.account ?: forum.aiAccount,
                    ),
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(aiError = e.toMochiError())
            }
        }
    }

    fun setAiSettings(mode: String, account: String) {
        viewModelScope.launch {
            try {
                repository.setAiSettings(forumId, mode, account)
                _uiState.value = _uiState.value.copy(
                    forum = _uiState.value.forum.copy(aiMode = mode, aiAccount = account),
                    aiSettings = AiSettings(mode = mode, account = account),
                    actionMessage = R.string.forums_settings_ai_updated,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun setAiPrompt(type: String, prompt: String) {
        viewModelScope.launch {
            try {
                repository.setAiPrompt(forumId, type, prompt)
                val current = _uiState.value.aiPrompts?.prompts.orEmpty()
                _uiState.value = _uiState.value.copy(
                    aiPrompts = _uiState.value.aiPrompts?.copy(prompts = current + (type to prompt))
                        ?: AiPrompts(prompts = mapOf(type to prompt)),
                    actionMessage = R.string.forums_settings_prompt_saved,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /** Post [messageRes] to the settings screen's snackbar. */
    fun setActionMessage(messageRes: Int) {
        _uiState.value = _uiState.value.copy(actionMessage = messageRes)
    }

    fun clearActionMessage() {
        _uiState.value = _uiState.value.copy(actionMessage = null)
    }
}
