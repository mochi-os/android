// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.settings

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
import org.mochios.projects.R
import org.mochios.projects.model.Group
import org.mochios.projects.model.Person
import org.mochios.projects.model.Project
import org.mochios.projects.repository.ProjectsRepository
import javax.inject.Inject

data class ProjectSettingsUiState(
    val project: Project? = null,
    val accessRules: List<AccessRule> = emptyList(),
    val people: List<Person> = emptyList(),
    val isLoading: Boolean = false,
    val error: MochiError? = null,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val name: String = "",
    val description: String = "",
    val prefix: String = "",
    val userSearchResults: List<Person> = emptyList(),
    val groups: List<Group> = emptyList(),
    val isLoadingGroups: Boolean = false,
    val groupsError: MochiError? = null,
    val actionMessage: Int? = null
)

@HiltViewModel
class ProjectSettingsViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ProjectsRepository
) : ViewModel() {

    val projectId: String = savedStateHandle.get<String>("projectId") ?: ""

    private val _uiState = MutableStateFlow(ProjectSettingsUiState())
    val uiState: StateFlow<ProjectSettingsUiState> = _uiState.asStateFlow()

    private var userSearchJob: Job? = null

    init {
        loadProject()
        loadAccess()
    }

    /**
     * Retry for the error state. Clears the error first, or the screen keeps
     * its error branch through a successful reload.
     */
    fun retry() {
        _uiState.value = _uiState.value.copy(error = null)
        loadProject()
        loadAccess()
    }

    private fun loadProject() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
            try {
                val details = repository.getProjectInfo(projectId)
                _uiState.value = _uiState.value.copy(
                    project = details.project,
                    name = details.project.name,
                    description = details.project.description,
                    prefix = details.project.prefix,
                    isLoading = false
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    private fun loadAccess() {
        viewModelScope.launch {
            try {
                val rules = repository.getAccess(projectId)
                    .sortedWith(compareBy(NaturalCompare) { it.name ?: it.subject })
                val people = repository.getPeople(projectId)
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(
                    accessRules = rules,
                    people = people
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }

    fun updateName(name: String) {
        _uiState.value = _uiState.value.copy(name = name)
    }

    fun updateDescription(description: String) {
        _uiState.value = _uiState.value.copy(description = description)
    }

    fun updatePrefix(prefix: String) {
        _uiState.value = _uiState.value.copy(prefix = prefix)
    }

    fun saveProject() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSaving = true)
            try {
                val state = _uiState.value
                repository.updateProject(
                    projectId,
                    name = state.name,
                    description = state.description,
                    prefix = state.prefix
                )
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    actionMessage = R.string.projects_settings_updated
                )
                loadProject()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    /**
     * Canonical entity id for endpoints that reject a fingerprint; [projectId]
     * is usually one.
     */
    private fun entityId(): String {
        val project = _uiState.value.project ?: return projectId
        return project.id.ifEmpty { project.fingerprint.ifEmpty { projectId } }
    }

    fun deleteProject(onSuccess: () -> Unit) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isDeleting = true)
            try {
                repository.deleteProject(entityId())
                _uiState.value = _uiState.value.copy(isDeleting = false)
                onSuccess()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isDeleting = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    /** [onDone] reports whether the grant succeeded, so the add dialog can close or stay. */
    fun setAccess(subject: String, level: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.setAccess(projectId, subject, level)
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.projects_settings_access_updated
                )
                loadAccess()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun searchUsers(query: String) {
        // Each keystroke replaces the last: cancel the in-flight request so a
        // slow early response can't land after a newer one and overwrite it.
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
                val groups = repository.getGroups()
                    .sortedWith(compareBy(NaturalCompare) { group -> group.name })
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

    fun unsubscribe(onSuccess: () -> Unit) {
        viewModelScope.launch {
            try {
                repository.unsubscribe(entityId())
                onSuccess()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /** [onDone] reports whether the revoke succeeded, so its confirmation can close or stay. */
    fun revokeAccess(subject: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                repository.revokeAccess(projectId, subject)
                onDone(true)
                _uiState.value = _uiState.value.copy(
                    actionMessage = R.string.projects_settings_access_revoked
                )
                loadAccess()
            } catch (e: Exception) {
                onDone(false)
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    fun clearActionMessage() {
        _uiState.value = _uiState.value.copy(actionMessage = null)
    }
}
