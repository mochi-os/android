// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.saved

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.mochios.feeds.model.SavedItem
import org.mochios.feeds.repository.SavedRepository
import javax.inject.Inject

@HiltViewModel
class SavedViewModel @Inject constructor(
    private val savedRepository: SavedRepository,
) : ViewModel() {

    val saved: StateFlow<List<SavedItem>> = savedRepository.saved

    private val _clearFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val clearFailed: SharedFlow<Unit> = _clearFailed.asSharedFlow()

    init {
        viewModelScope.launch { savedRepository.load() }
    }

    fun clearAll() {
        viewModelScope.launch {
            try {
                savedRepository.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _clearFailed.tryEmit(Unit)
            }
        }
    }

    /** Remove one saved post, of its feed (the bookmark toggle on its card). */
    fun remove(item: SavedItem) {
        viewModelScope.launch {
            try {
                savedRepository.remove(item.key.feed, item.key.post)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _clearFailed.tryEmit(Unit)
            }
        }
    }
}
