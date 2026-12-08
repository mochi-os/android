// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.document

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapRaw
import org.mochios.settings.api.DocumentApi
import javax.inject.Inject

data class DocumentUiState(
    val kind: String = "",
    val isLoading: Boolean = true,
    val body: String = "",
    val error: MochiError? = null,
)

@HiltViewModel
class DocumentViewModel @Inject constructor(
    private val api: DocumentApi,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val kind: String = savedStateHandle.get<String>("kind").orEmpty()

    private val _uiState = MutableStateFlow(DocumentUiState(kind = kind))
    val uiState: StateFlow<DocumentUiState> = _uiState.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                // `body` is the markdown source; HtmlContent renders it. (The
                // response also carries server-rendered `html` if ever needed.)
                val data = api.getDocument(kind).unwrapRaw()
                _uiState.value = _uiState.value.copy(isLoading = false, body = data.body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }
}
