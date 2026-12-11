// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.find

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.android.util.catching
import org.mochios.wikis.model.DirectoryEntry
import org.mochios.wikis.model.Recommendation
import org.mochios.wikis.repository.WikisRepository
import org.mochios.wikis.ui.list.isShareLink
import javax.inject.Inject

data class FindWikisUiState(
    val searchQuery: String = "",
    val results: List<DirectoryEntry> = emptyList(),
    val recommendations: List<Recommendation> = emptyList(),
    /** Entity ids/fingerprints/sources the user is already subscribed to. */
    val subscribedIds: Set<String> = emptySet(),
    val isSearching: Boolean = false,
    val isLoadingRecommendations: Boolean = false,
    /** Wiki id currently being subscribed to (disables that row's button). */
    val pendingId: String? = null,

    /**
     * Directory-search failure only; subscribe failures travel as
     * [FindEvent.SubscribeFailed].
     */
    val error: MochiError? = null,
)

/**
 * Single-shot events surfaced to the composable so re-composition can't
 * replay them — snackbar feedback and navigation on successful subscribe.
 */
sealed interface FindEvent {
    data class SubscribeSuccess(val wikiId: String) : FindEvent
    data class SubscribeRetried(val wikiId: String) : FindEvent
    data class SubscribeFailed(val error: MochiError) : FindEvent
}

@HiltViewModel
class FindWikisViewModel @Inject constructor(
    private val repository: WikisRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(FindWikisUiState())
    val uiState: StateFlow<FindWikisUiState> = _uiState.asStateFlow()

    private val _events = Channel<FindEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var searchJob: Job? = null

    init {
        loadRecommendations()
        loadSubscribed()
    }

    private fun loadRecommendations() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoadingRecommendations = true)
            try {
                val r = repository.recommendations()
                _uiState.value = _uiState.value.copy(
                    recommendations = r.wikis,
                    isLoadingRecommendations = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-fatal: recommendations are optional discovery sugar.
                _uiState.value = _uiState.value.copy(isLoadingRecommendations = false)
            }
        }
    }

    private fun loadSubscribed() {
        viewModelScope.launch {
            try {
                val info = repository.getClassInfo()
                val ids = (info.wikis ?: emptyList()).flatMap { wiki ->
                    listOfNotNull(wiki.id, wiki.fingerprint, wiki.source)
                        .filter { handle -> handle.isNotEmpty() }
                }
                // Merged, not replaced: a subscribe that lands while this call
                // is in flight would otherwise be dropped from the set.
                _uiState.value = _uiState.value.copy(
                    subscribedIds = _uiState.value.subscribedIds + ids
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Non-critical: the rows just fall back to offering Subscribe.
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        searchJob?.cancel()
        if (query.isBlank()) {
            _uiState.value = _uiState.value.copy(
                results = emptyList(),
                isSearching = false,
            )
            return
        }
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            performSearch(query.trim())
        }
    }

    private suspend fun performSearch(query: String) {
        if (query.isBlank()) return
        _uiState.value = _uiState.value.copy(isSearching = true, error = null)
        try {
            // A pasted share link names a wiki on a server this instance may
            // never have heard of, so the directory cannot answer it. Probe
            // the peer the link names instead, as web's find page does.
            val results = if (isShareLink(query)) {
                listOf(repository.probeUrl(query))
            } else {
                repository.directorySearch(query).results
            }
            _uiState.value = _uiState.value.copy(
                results = results,
                isSearching = false,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _uiState.value = _uiState.value.copy(
                isSearching = false,
                error = e.toMochiError(),
            )
        }
    }

    fun subscribeDirectoryEntry(entry: DirectoryEntry) {
        subscribe(
            target = entry.id.ifEmpty { entry.fingerprint },
            server = entry.location.takeUnless { location -> location.isNullOrBlank() },
            // A probed share link resolves to a peer the directory does not
            // list; without it the join has no route to the wiki's server.
            peer = entry.peer,
        )
    }

    /**
     * Subscribe to a recommendation. Same retry semantics as
     * [subscribeDirectoryEntry] — `server` is the recommendation's hint.
     */
    fun subscribeRecommendation(rec: Recommendation) {
        subscribe(
            target = rec.id.ifEmpty { rec.fingerprint },
            server = rec.server.takeIf { server -> server.isNotBlank() },
        )
    }

    private fun subscribe(target: String, server: String?, peer: String? = null) {
        if (target.isBlank()) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(pendingId = target)
            val first = catching { repository.joinWiki(target, server, peer) }
            val result = first.fold(
                onSuccess = { it },
                onFailure = { err ->
                    val mochiError = err.toMochiError()
                    // Retry without server hint on 502 (matches web).
                    if (server != null && mochiError is MochiError.ServerError && mochiError.code == 502) {
                        _events.send(FindEvent.SubscribeRetried(target))
                        catching { repository.joinWiki(target, null, peer) }.getOrElse { retryErr ->
                            // The event carries the message; keeping it in the
                            // state too would snackbar it twice.
                            _uiState.value = _uiState.value.copy(pendingId = null)
                            _events.send(FindEvent.SubscribeFailed(retryErr.toMochiError()))
                            return@launch
                        }
                    } else {
                        _uiState.value = _uiState.value.copy(pendingId = null)
                        _events.send(FindEvent.SubscribeFailed(mochiError))
                        return@launch
                    }
                },
            )
            val landingId = result.fingerprint.ifEmpty { result.id }
            _uiState.value = _uiState.value.copy(
                subscribedIds = _uiState.value.subscribedIds + setOfNotNull(
                    result.id.takeIf { it.isNotEmpty() },
                    result.fingerprint.takeIf { it.isNotEmpty() },
                ),
            )
            _events.send(FindEvent.SubscribeSuccess(landingId))
        }
    }

    /** Drop the search error once the screen has shown it, so it isn't re-shown. */
    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }
}
