// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.crmlist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.NaturalCompare
import org.mochios.crm.model.Crm
import org.mochios.crm.repository.CrmsRepository
import javax.inject.Inject

data class CrmListUiState(
    val crm: List<Crm> = emptyList(),
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val error: MochiError? = null,
    val searchQuery: String = "",
    val showSearch: Boolean = false,
    /** Whether [crm] has been read, so a CRM missing from it is not the user's. */
    val loaded: Boolean = false,
)

@HiltViewModel
class CrmListViewModel @Inject constructor(
    private val repository: CrmsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(CrmListUiState())
    val uiState: StateFlow<CrmListUiState> = _uiState.asStateFlow()

    // A failure once the list is showing: uiState.error is drawn only while
    // the list is empty, so these are toasted by the screen.
    private val _actionFailed = MutableSharedFlow<MochiError>(extraBufferCapacity = 4)
    val actionFailed: SharedFlow<MochiError> = _actionFailed.asSharedFlow()

    init {
        loadCrms()
    }

    fun loadCrms() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val crm = repository.listCrms()
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(
                    crm = crm,
                    loaded = true,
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
            _uiState.value = _uiState.value.copy(isRefreshing = true)
            try {
                val crm = repository.listCrms()
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(
                    crm = crm,
                    loaded = true,
                    isRefreshing = false,
                    error = null
                )
            } catch (e: Exception) {
                if (_uiState.value.crm.isEmpty()) {
                    _uiState.value = _uiState.value.copy(
                        isRefreshing = false,
                        error = e.toMochiError()
                    )
                } else {
                    _uiState.value = _uiState.value.copy(isRefreshing = false)
                    _actionFailed.tryEmit(e.toMochiError())
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
    }

    fun toggleSearch() {
        val current = _uiState.value
        _uiState.value = current.copy(
            showSearch = !current.showSearch,
            searchQuery = if (current.showSearch) "" else current.searchQuery
        )
    }

    fun filteredCrm(): List<Crm> {
        val query = _uiState.value.searchQuery.lowercase()
        if (query.isBlank()) return _uiState.value.crm
        return _uiState.value.crm.filter {
            it.name.lowercase().contains(query) ||
                it.description.lowercase().contains(query)
        }
    }

    fun unsubscribe(crmId: String) {
        viewModelScope.launch {
            try {
                repository.unsubscribe(crmId)
                _uiState.value = _uiState.value.copy(
                    crm = _uiState.value.crm.filterNot { it.id == crmId }
                )
            } catch (e: Exception) {
                _actionFailed.tryEmit(e.toMochiError())
            }
        }
    }

}
