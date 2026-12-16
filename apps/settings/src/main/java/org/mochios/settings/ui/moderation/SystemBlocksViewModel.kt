// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.moderation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapRaw
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.NaturalCompare
import org.mochios.settings.R
import org.mochios.settings.api.ModerationApi
import org.mochios.settings.api.SystemBlocks
import javax.inject.Inject

/**
 * One block: what it names, as the server keeps it, whether a person, since
 * when, and how it is shown: a person by their name with their address
 * beneath, by their address alone, or by their id only where their network
 * gave neither, an XMPP address without its scheme.
 */
data class BlockRow(
    val key: String,
    val person: Boolean,
    val created: Long,
    val label: String = key.removePrefix("xmpp:"),
    val address: String = "",
)

/** Servers and people together, by how they are shown. */
internal fun blockRows(blocks: SystemBlocks): List<BlockRow> =
    (
        blocks.domains.map { BlockRow(it.domain, false, it.created) } +
            blocks.people.map {
                BlockRow(
                    key = it.actor,
                    person = true,
                    created = it.created,
                    label = it.name.ifEmpty { it.address.ifEmpty { it.actor.removePrefix("xmpp:") } },
                    address = if (it.name.isNotEmpty()) it.address else "",
                )
            }
        ).sortedWith(compareBy(NaturalCompare) { it.label })

data class SystemBlocksUiState(
    val isLoading: Boolean = true,
    val rows: List<BlockRow> = emptyList(),
    val error: MochiError? = null,
    val busy: Set<String> = emptySet(),
)

/**
 * The owner's blocks for the whole server (the federation plan, phase 40):
 * domains, and people by their address on their network.
 */
@HiltViewModel
class SystemBlocksViewModel @Inject constructor(
    private val api: ModerationApi,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SystemBlocksUiState())
    val uiState: StateFlow<SystemBlocksUiState> = _uiState.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val answer = api.blocks().unwrapRaw()
                _uiState.value = _uiState.value.copy(isLoading = false, rows = blockRows(answer), error = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /** Block what was typed; [onDone] runs once it is blocked, to clear the field. */
    fun block(target: String, onDone: () -> Unit = {}) {
        val value = target.trim()
        if (value.isEmpty()) return
        change("add", R.string.networks_blocked, onDone) { api.block(value).unwrapRaw() }
    }

    fun unblock(row: BlockRow) = change(row.key, R.string.networks_unblocked) { api.unblock(row.key).unwrapRaw() }

    // Actions run one at a time, in the order tapped: one tapped while another
    // runs waits here instead of being dropped, and shows as busy meanwhile.
    private val queue = Mutex()

    private fun change(key: String, done: Int, after: () -> Unit = {}, block: suspend () -> SystemBlocks) {
        // The same action tapped again while it waits or runs is the one tap.
        if (key in _uiState.value.busy) return
        _uiState.update { it.copy(busy = it.busy + key) }
        viewModelScope.launch {
            queue.withLock {
                try {
                    val answer = block()
                    _uiState.update { it.copy(rows = blockRows(answer)) }
                    _messages.emit(AppContext.get().getString(done))
                    after()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val error = e.toMochiError()
                    _messages.emit(
                        if (error is MochiError.Unknown) error.message ?: AppContext.get().getString(R.string.networks_block_failed) else error.userMessage(),
                    )
                } finally {
                    _uiState.update { it.copy(busy = it.busy - key) }
                }
            }
        }
    }
}
