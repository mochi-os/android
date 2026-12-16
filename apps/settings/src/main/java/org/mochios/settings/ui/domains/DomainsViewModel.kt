// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.domains

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.mochios.android.api.MochiError
import org.mochios.android.api.messageOrFallback
import org.mochios.android.api.toMochiError
import org.mochios.android.api.unwrapEmpty
import org.mochios.android.api.unwrapRaw
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.NaturalCompare
import org.mochios.android.util.SEARCH_DEBOUNCE
import org.mochios.settings.R
import org.mochios.settings.api.Domain
import org.mochios.settings.api.DomainDetailsData
import org.mochios.settings.api.DomainsApi
import org.mochios.settings.api.RouteApp
import org.mochios.settings.api.RouteEntity
import org.mochios.settings.api.UserSearchResult
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.StepUpController
import javax.inject.Inject

data class DomainsUiState(
    val isLoading: Boolean = true,
    val isAdmin: Boolean = false,
    val domains: List<Domain> = emptyList(),
    val details: Map<String, DomainDetailsData> = emptyMap(),
    val loadingDetails: Set<String> = emptySet(),
    /** Why a domain's details could not be read, by domain. */
    val detailsErrors: Map<String, MochiError> = emptyMap(),
    /** The domains whose verification record is being looked up. */
    val verifying: Set<String> = emptySet(),
    /** The domains a delegation is being made on. */
    val delegating: Set<String> = emptySet(),
    /** A failed read of the list; an action's failure is a message instead. */
    val error: MochiError? = null,
    // Route-target pickers: installed apps and the user's own entities. Loaded
    // lazily the first time a route dialog opens. Mirror the web useApps /
    // useEntities hooks; sorted by name (naturalCompare equivalent) here so the
    // pickers render alphabetically.
    val apps: List<RouteApp> = emptyList(),
    val entities: List<RouteEntity> = emptyList(),
    /** Why the pickers' lists could not be read, said in the route dialog. */
    val routeTargetsError: String? = null,
    // Delegation user-search autocomplete results, keyed off the latest query.
    val userResults: List<UserSearchResult> = emptyList(),
    /** Why the latest user search failed, said on the delegation dialog's user field. */
    val userSearchError: String? = null,
)

@HiltViewModel
class DomainsViewModel @Inject constructor(
    private val api: DomainsApi,
    private val stepUpClient: SettingsStepUpClient,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DomainsUiState())
    val uiState: StateFlow<DomainsUiState> = _uiState.asStateFlow()

    /** What an action found or why it failed, for the screen's snackbar. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /**
     * Step-up gate for what decides which account a hostname serves, or
     * whether it serves at all: a domain's creation, settings and deletion,
     * a delegation's creation and removal, and an administrator's route
     * changes outside a path delegated to them. Each reports its own failure
     * in its own words; this reports only a failure to start one. Each holds
     * its proof to the server that issued it ([SettingsStepUpClient.pin]).
     */
    val stepUp = StepUpController(
        client = stepUpClient,
        scope = viewModelScope,
        onError = { e -> _messages.tryEmit(e.toMochiError().userMessage()) },
    )

    /** In-flight user search, cancelled by the next keystroke. */
    private var userSearchJob: Job? = null

    init { refresh() }

    /**
     * Read the list. A [quiet] read, after an action, leaves the list on
     * screen while it is read again rather than blanking it to a spinner.
     */
    fun refresh(quiet: Boolean = false) {
        viewModelScope.launch {
            if (!quiet) _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val data = api.getDomains().unwrapRaw()
                // A domain the list no longer holds (deleted) takes its details
                // with it: read again, they would only be refused.
                val held = data.domains.mapTo(HashSet()) { domain -> domain.domain }
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    domains = data.domains,
                    isAdmin = data.admin,
                    error = null,
                    details = _uiState.value.details.filterKeys { domain -> domain in held },
                    detailsErrors = _uiState.value.detailsErrors.filterKeys { domain -> domain in held },
                    loadingDetails = _uiState.value.loadingDetails.filterTo(HashSet()) { domain -> domain in held },
                )
                // The details shown, read again with the list: an action's
                // own changes among them.
                _uiState.value.details.keys.forEach { loadDetails(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = e.toMochiError())
            }
        }
    }

    /** Dismiss a surfaced error once the screen has shown it. */
    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    fun loadDetails(domain: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                loadingDetails = _uiState.value.loadingDetails + domain,
                detailsErrors = _uiState.value.detailsErrors - domain,
            )
            try {
                val data = api.getDomain(domain).unwrapRaw()
                _uiState.value = _uiState.value.copy(
                    details = _uiState.value.details + (domain to data),
                    loadingDetails = _uiState.value.loadingDetails - domain,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    detailsErrors = _uiState.value.detailsErrors + (domain to e.toMochiError()),
                    loadingDetails = _uiState.value.loadingDetails - domain,
                )
            }
        }
    }

    /** Register a domain, behind a step-up whose proof the registration spends. */
    fun createDomain(name: String) = stepUp.request { token ->
        mutate(R.string.domain_create_failed) { api.createDomain(name, token, stepUpClient.pin(token)).unwrapEmpty() }
    }

    /** Delete a domain once confirmed, behind a step-up whose proof the deletion spends. */
    fun deleteDomain(name: String) = stepUp.request { token ->
        mutate(R.string.domain_delete_failed) { api.deleteDomain(name, token, stepUpClient.pin(token)).unwrapEmpty() }
    }

    /** Look the verification record up, and say what was found, as the web does. */
    fun verifyDomain(name: String) {
        if (name in _uiState.value.verifying) return
        _uiState.value = _uiState.value.copy(verifying = _uiState.value.verifying + name)
        viewModelScope.launch {
            try {
                val verified = api.verifyDomain(name).unwrapRaw().verified
                _messages.emit(string(if (verified) R.string.domain_verified else R.string.domain_verify_missing))
                if (verified) refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.emit(failure(e, R.string.domain_verify_failed))
            } finally {
                _uiState.value = _uiState.value.copy(verifying = _uiState.value.verifying - name)
            }
        }
    }

    /**
     * The TLS switch: it moves on the tap, and goes back if the step-up its
     * change takes is backed out of or the server refuses, unless a later
     * tap has moved it since, as the RSS feeds' do.
     */
    fun setTls(name: String, enabled: Boolean) {
        val value = if (enabled) 1 else 0
        val before = _uiState.value.domains.firstOrNull { it.domain == name }?.tls ?: return
        setTlsShown(name, value)
        val back = { if (_uiState.value.domains.any { it.domain == name && it.tls == value }) setTlsShown(name, before) }
        stepUp.request(onCancel = back) { token ->
            try {
                api.updateDomain(name, tls = enabled.toString(), token = token, pinned = stepUpClient.pin(token)).unwrapEmpty()
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                back()
                _messages.emit(failure(e, R.string.domain_update_failed))
            }
        }
    }

    private fun setTlsShown(name: String, tls: Int) {
        _uiState.value = _uiState.value.copy(
            domains = _uiState.value.domains.map { if (it.domain == name) it.copy(tls = tls) else it },
            details = _uiState.value.details.mapValues { (key, value) ->
                if (key == name) value.copy(domain = value.domain.copy(tls = tls)) else value
            },
        )
    }

    /**
     * Open a domain the server set up automatically to everyone's handles,
     * or set it back. Shown on the tap, as the TLS switch is, and put back if
     * the step-up is backed out of or the server refuses, unless a later tap
     * has moved it since.
     */
    fun setAutomatic(name: String, automatic: Boolean) {
        val before = _uiState.value.domains.firstOrNull { it.domain == name }?.automatic ?: return
        setAutomaticShown(name, automatic)
        val back = { if (_uiState.value.domains.any { it.domain == name && it.automatic == automatic }) setAutomaticShown(name, before) }
        stepUp.request(onCancel = back) { token ->
            try {
                api.updateDomain(name, automatic = automatic.toString(), token = token, pinned = stepUpClient.pin(token)).unwrapEmpty()
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                back()
                _messages.emit(failure(e, R.string.domain_update_failed))
            }
        }
    }

    private fun setAutomaticShown(name: String, automatic: Boolean) {
        _uiState.value = _uiState.value.copy(
            domains = _uiState.value.domains.map { if (it.domain == name) it.copy(automatic = automatic) else it },
            details = _uiState.value.details.mapValues { (key, value) ->
                if (key == name) value.copy(domain = value.domain.copy(automatic = automatic)) else value
            },
        )
    }

    fun createRoute(
        domain: String,
        path: String,
        method: String,
        target: String,
        priority: Int,
    ) = routeChange { token ->
        // The refresh after it reads the domain's details again.
        mutate(R.string.route_create_failed) {
            api.createRoute(domain, path, method, target, priority, token, token?.let(stepUpClient::pin)).unwrapEmpty()
        }
    }

    fun updateRoute(
        domain: String,
        path: String,
        method: String,
        target: String,
        priority: Int,
        enabled: Boolean,
    ) = routeChange { token ->
        mutate(R.string.route_update_failed) {
            api.updateRoute(domain, path, method, target, priority, enabled.toString(), token, token?.let(stepUpClient::pin)).unwrapEmpty()
        }
    }

    fun deleteRoute(domain: String, path: String) = routeChange { token ->
        mutate(R.string.route_delete_failed) {
            api.deleteRoute(domain, path, token, token?.let(stepUpClient::pin)).unwrapEmpty()
        }
    }

    /**
     * Make a route change: an administrator's behind a step-up whose proof
     * [change] sends, as a route decides what a hostname serves; a
     * delegate's, to their own routes under their own paths, at once with
     * none.
     */
    private fun routeChange(change: (String?) -> Unit) {
        if (_uiState.value.isAdmin) stepUp.request { token -> change(token) } else change(null)
    }

    /**
     * Hand [path] of [domain] to [owner], behind a step-up whose proof the
     * delegation spends. [onDone] hears null once the server has made it, or
     * why it refused, which the dialog still open says; a step-up backed out
     * of leaves the dialog as it was.
     */
    fun createDelegation(domain: String, path: String, owner: String, onDone: (String?) -> Unit) = stepUp.request { token ->
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(delegating = _uiState.value.delegating + domain)
            try {
                api.createDelegation(domain, path, owner, token, stepUpClient.pin(token)).unwrapEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onDone(failure(e, R.string.domain_delegation_create_failed))
                return@launch
            } finally {
                _uiState.value = _uiState.value.copy(delegating = _uiState.value.delegating - domain)
            }
            onDone(null)
            // Reads the domain's details again with the list.
            refresh(quiet = true)
        }
    }

    /** Take [path] of [domain] from [owner], behind a step-up whose proof the removal spends. */
    fun deleteDelegation(domain: String, path: String, owner: String) = stepUp.request { token ->
        mutate(R.string.domain_delegation_delete_failed) {
            api.deleteDelegation(domain, path, owner, token, stepUpClient.pin(token)).unwrapEmpty()
        }
    }

    /** Load the route-target pickers (installed apps and the user's entities)
     *  the first time a route dialog opens. Idempotent: skips the round-trips
     *  once both lists are populated. */
    fun loadRouteTargets() {
        if (_uiState.value.apps.isNotEmpty() && _uiState.value.entities.isNotEmpty()) return
        // Read as the route dialog opens, so a failure is said in it.
        _uiState.value = _uiState.value.copy(routeTargetsError = null)
        viewModelScope.launch {
            try {
                val apps = api.listApps().unwrapRaw().apps
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(apps = apps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(routeTargetsError = e.toMochiError().userMessage())
            }
            try {
                val entities = api.listEntities().unwrapRaw().entities
                    .sortedWith(compareBy(NaturalCompare) { it.name })
                _uiState.value = _uiState.value.copy(entities = entities)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(routeTargetsError = e.toMochiError().userMessage())
            }
        }
    }

    /** Autocomplete users for the delegation dialog (admin only). The server
     *  returns at most 10 matches; empty query yields no results. */
    fun searchUsers(query: String) {
        // Each keystroke replaces the last: without this a typed name is one
        // request per letter, and a slow early response can land after a later
        // one and overwrite the newer results.
        userSearchJob?.cancel()
        val q = query.trim()
        _uiState.value = _uiState.value.copy(userSearchError = null)
        if (q.length < 2) {
            _uiState.value = _uiState.value.copy(userResults = emptyList())
            return
        }
        userSearchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE)
            try {
                val users = api.searchUsers(q).unwrapRaw().users
                _uiState.value = _uiState.value.copy(userResults = users)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Said on the user field of the dialog it was typed in, not
                // read as there being no such user.
                _uiState.value = _uiState.value.copy(userResults = emptyList(), userSearchError = e.toMochiError().userMessage())
            }
        }
    }

    fun clearUserResults() {
        userSearchJob?.cancel()
        _uiState.value = _uiState.value.copy(userResults = emptyList(), userSearchError = null)
    }

    /** Run an action, then read the list again quietly; a failure is said with [fallback] as its words. */
    private fun mutate(fallback: Int, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
                refresh(quiet = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.emit(failure(e, fallback))
            }
        }
    }

    /** The server's reason for a refusal, else the action's own words for its failure. */
    private fun failure(e: Throwable, fallback: Int): String = e.toMochiError().messageOrFallback(string(fallback))

    private fun string(id: Int): String = AppContext.get().getString(id)
}
