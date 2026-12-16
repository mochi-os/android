// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.preferences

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
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.PreferencesManager
import org.mochios.android.util.catching
import org.mochios.settings.api.LanguagesApi
import javax.inject.Inject

data class UserSettingsUiState(
    val isLoading: Boolean = true,
    /** Raw key → value map mirroring what the server stores. Blank == use default. */
    val values: Map<String, String> = emptyMap(),
    val error: MochiError? = null,
    val isSaving: Boolean = false,
    /** A reset in flight; its confirmation stays open until it answers. */
    val isResetting: Boolean = false,
    /**
     * Language tags this server has catalogues for, from GET /_/languages.
     * Empty until it answers; the picker then shows only the current value.
     */
    val languages: List<String> = emptyList(),
)

@HiltViewModel
class UserSettingsViewModel @Inject constructor(
    private val preferences: PreferencesManager,
    private val languagesApi: LanguagesApi,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UserSettingsUiState())
    val uiState: StateFlow<UserSettingsUiState> = _uiState.asStateFlow()

    init {
        refresh()
        loadLanguages()
    }

    /**
     * Installed catalogues come from the server; a shipped list drifts as
     * locales are added.
     */
    private fun loadLanguages() {
        viewModelScope.launch {
            val installed = catching { languagesApi.list().unwrapRaw().languages }
                .getOrDefault(emptyList())
            _uiState.value = _uiState.value.copy(languages = installed)
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                preferences.refresh()
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    values = preferences.rawPreferences(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    /**
     * The pick shows at once and goes back, with the error, if the server
     * refuses: what shows after either answer is the server's, with any pick
     * still waiting over it.
     */
    fun set(key: String, value: String) {
        _uiState.value = _uiState.value.copy(
            values = _uiState.value.values + (key to value),
            isSaving = true,
            error = null,
        )
        viewModelScope.launch {
            try {
                preferences.setPreference(key, value)
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    values = preferences.rawPreferences(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isSaving = false,
                    values = preferences.rawPreferences(),
                    error = e.toMochiError(),
                )
            }
        }
    }

    /** Reset the supplied keys to their server defaults. */
    /**
     * Reset [keys] to their server defaults from the dialog that asked:
     * [onDone] hears null once reset, or why not, for the dialog, still
     * open, to say.
     */
    fun reset(keys: List<String>, onDone: (String?) -> Unit) {
        if (_uiState.value.isResetting) return
        _uiState.value = _uiState.value.copy(isResetting = true, error = null)
        viewModelScope.launch {
            try {
                preferences.resetKeys(keys)
                _uiState.value = _uiState.value.copy(
                    isResetting = false,
                    values = preferences.rawPreferences(),
                )
                onDone(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isResetting = false)
                onDone(e.toMochiError().userMessage())
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}
