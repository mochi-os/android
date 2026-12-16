// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.design

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.reorderedTo
import org.mochios.android.R as MochiR
import org.mochios.android.files.FileStore
import org.mochios.android.files.PendingExport
import org.mochios.android.files.SavedExport
import org.mochios.projects.R
import org.mochios.projects.model.ProjectDetails
import org.mochios.projects.model.Template
import org.mochios.projects.repository.ProjectsRepository
import org.mochios.projects.util.hierarchyParameter
import javax.inject.Inject

data class DesignUiState(
    val projectDetails: ProjectDetails? = null,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: MochiError? = null,
    val isSaving: Boolean = false,
    // Design JSON fetched and waiting for the user to pick a destination.
    val pendingExport: PendingExport? = null,
    val savedExport: SavedExport? = null,
    val exportFailed: Boolean = false,
    val templates: List<Template> = emptyList(),
    val isLoadingTemplates: Boolean = false,
    // Design JSON read from a picked file, waiting on the replace confirmation.
    val pendingImport: PendingImport? = null,
    val importSuccess: Boolean = false,
    // What to say of a picked file that was not taken: unreadable or too large.
    val importFailed: Int? = null
)

data class PendingImport(val json: String, val label: String)

@HiltViewModel
class DesignViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: ProjectsRepository
) : ViewModel() {

    val projectId: String = savedStateHandle.get<String>("projectId") ?: ""

    private val _uiState = MutableStateFlow(DesignUiState())
    // Serialises reorders so a second request cannot overtake the first.
    private val reorderMutex = Mutex()
    val uiState: StateFlow<DesignUiState> = _uiState.asStateFlow()

    /** Whether the screen has had its first ON_RESUME, which init's load covers. */
    private var resumedBefore = false

    init {
        loadProject()
    }

    /**
     * The screen's ON_RESUME. The first arrives as the screen opens, while
     * init is already loading, so only a later one, back from a class or view
     * editor, loads again.
     */
    fun onScreenResumed() {
        if (!resumedBefore) {
            resumedBefore = true
            return
        }
        loadProject()
    }

    fun loadProject() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val details = repository.getProjectInfo(projectId)
                _uiState.value = _uiState.value.copy(
                    projectDetails = details,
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

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true, error = null)
            try {
                val details = repository.getProjectInfo(projectId)
                _uiState.value = _uiState.value.copy(
                    projectDetails = details,
                    isRefreshing = false
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    // ---- Views ----

    fun deleteView(viewId: String) {
        viewModelScope.launch {
            try {
                repository.deleteView(projectId, viewId)
                loadProject()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun reorderViews(order: String) {
        applyViewOrder(order.split(","))
        viewModelScope.launch {
            reorderMutex.withLock {
                try {
                    repository.reorderViews(projectId, order)
                } catch (e: Exception) {
                    loadProject()
                    _uiState.value = _uiState.value.copy(error = e.toMochiError())
                }
            }
        }
    }

    /** Rewrites the design's views to [ids] locally, renumbering their ranks. */
    private fun applyViewOrder(ids: List<String>) {
        val state = _uiState.value
        val details = state.projectDetails ?: return
        val reordered = details.views.reorderedTo(
            order = ids,
            id = { view -> view.id },
            withRank = { view, rank -> view.copy(rank = rank) }
        )
        _uiState.value = state.copy(projectDetails = details.copy(views = reordered))
    }

    // ---- Design Export / Import ----

    /**
     * Fetches the design JSON and parks it in [DesignUiState.pendingExport] so
     * the screen can open the save dialog for it.
     */
    fun exportDesign() {
        viewModelScope.launch {
            try {
                val json = repository.exportDesign(projectId)
                val name = _uiState.value.projectDetails?.project?.name
                _uiState.value = _uiState.value.copy(
                    pendingExport = PendingExport(
                        suggestedName = repository.exportFileName(name, "design"),
                        content = json.toString(),
                    )
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * Writes the pending export to the destination the user picked. A design
     * is built here rather than downloaded, so it always carries its content.
     */
    fun writeExportTo(uri: Uri) {
        val pending = _uiState.value.pendingExport ?: return
        val content = pending.content ?: return
        viewModelScope.launch {
            val ok = repository.saveTextFile(uri, content)
            _uiState.value = _uiState.value.copy(
                pendingExport = null,
                savedExport = if (ok) {
                    SavedExport(uri, pending.mimeType, pending.suggestedName)
                } else {
                    null
                },
                exportFailed = !ok
            )
        }
    }

    /** Drops the pending export when the user backs out of the save dialog. */
    fun cancelExport() {
        _uiState.value = _uiState.value.copy(pendingExport = null)
    }

    fun clearExportResult() {
        _uiState.value = _uiState.value.copy(savedExport = null, exportFailed = false)
    }

    fun loadTemplates() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoadingTemplates = true)
            try {
                val templates = repository.getTemplates()
                _uiState.value = _uiState.value.copy(
                    templates = templates,
                    isLoadingTemplates = false
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoadingTemplates = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    fun importFromTemplate(templateId: String, templateVersion: Int) {
        viewModelScope.launch {
            try {
                repository.importDesign(projectId, template = templateId, templateVersion = templateVersion)
                _uiState.value = _uiState.value.copy(importSuccess = true)
                loadProject()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    /**
     * Reads a picked design file and holds it in
     * [DesignUiState.pendingImport] until the user confirms the replacement.
     */
    fun readImportFile(uri: Uri) {
        viewModelScope.launch {
            // A design goes up in a form field, which core holds to its body cap.
            val read = repository.readTextFile(uri, FileStore.FORM_LIMIT)
            val json = (read as? FileStore.Reading.Text)?.text
            if (json.isNullOrBlank()) {
                _uiState.value = _uiState.value.copy(
                    importFailed = if (read == FileStore.Reading.Large) MochiR.string.file_too_large
                    else R.string.projects_design_import_failed
                )
                return@launch
            }
            val label = repository.fileName(uri)
            _uiState.value = _uiState.value.copy(
                pendingImport = PendingImport(json = json, label = label)
            )
        }
    }

    /** Applies the design the user confirmed, replacing the current one. */
    fun confirmPendingImport() {
        val pending = _uiState.value.pendingImport ?: return
        _uiState.value = _uiState.value.copy(pendingImport = null)
        importFromJson(pending.json)
    }

    /** Drops the pending import when the user backs out of the confirmation. */
    fun cancelPendingImport() {
        _uiState.value = _uiState.value.copy(pendingImport = null)
    }

    fun clearImportFailed() {
        _uiState.value = _uiState.value.copy(importFailed = null)
    }

    private fun importFromJson(jsonText: String) {
        viewModelScope.launch {
            try {
                repository.importDesign(projectId, data = jsonText)
                _uiState.value = _uiState.value.copy(importSuccess = true)
                loadProject()
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(error = e.toMochiError())
            }
        }
    }

    fun clearImportSuccess() {
        _uiState.value = _uiState.value.copy(importSuccess = false)
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}
