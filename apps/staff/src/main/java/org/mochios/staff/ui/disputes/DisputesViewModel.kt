// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.disputes

import androidx.lifecycle.SavedStateHandle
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
import org.mochios.android.api.toMochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.ui.components.LoadState
import org.mochios.android.util.Paging
import org.mochios.android.util.append
import org.mochios.android.api.userMessage
import org.mochios.android.util.REFRESH_DEBOUNCE
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.staff.model.Dispute
import org.mochios.staff.repository.StaffRepository
import org.mochios.staff.ws.STAFF_EVENTS
import org.mochios.staff.ws.StaffEvent
import org.mochios.staff.ws.staffEvent
import javax.inject.Inject

/**
 * UI state for [DisputesScreen]. `status` is one of
 * [org.mochios.staff.ui.components.disputeStatusLabels]' keys, or null for any.
 */
data class DisputesUiState(
    val status: String? = null,
    val isLoading: Boolean = true,
    /** The next page, for the list's foot. */
    val load: LoadState = LoadState.Idle,
    val disputes: List<Dispute> = emptyList(),
    val total: Long = 0,
    /** How far the list has been read. */
    val paging: Paging = Paging(),
    val error: MochiError? = null,
    val reviewDialog: Dispute? = null,
    val submitting: Boolean = false,
)

/** One-shot events emitted to the screen (toasts). */
sealed class DisputesEvent {
    /** Marker emitted on successful resolution — screen substitutes localised text. */
    object Resolved : DisputesEvent()

    /** Pre-localised error / validation message. */
    data class Toast(val message: String) : DisputesEvent()

    /** Validation: refund amount must be > 0. */
    object RefundMustBePositive : DisputesEvent()

    /** Validation: refund amount > remaining refundable amount (total minus
     *  any prior refunds against the order). */
    object RefundExceedsRemaining : DisputesEvent()
}

private const val PAGE_SIZE = 20

@HiltViewModel
class DisputesViewModel @Inject constructor(
    private val repository: StaffRepository,
    private val webSocket: MochiWebSocket,
    sessionManager: SessionManager,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(
        DisputesUiState(
            status = savedStateHandle.get<String>(KEY_STATUS),
        ),
    )
    val state: StateFlow<DisputesUiState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<DisputesEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<DisputesEvent> = _events.asSharedFlow()

    private var loadJob: Job? = null

    /** The pending [reloadLatest]; replaced by each newer staff event. */
    private var eventJob: Job? = null
    private var moreJob: Job? = null

    /** The staff-events subscription, held while this view model lives. */
    private val subscription: String

    init {
        reload()
        // Refresh whenever a new dispute / chargeback lands on the server, or
        // the socket was down and missed one.
        subscription = webSocket.subscribe(sessionManager.getServerUrlBlocking(), STAFF_EVENTS, app = "staff") { frame ->
            when (staffEvent(frame)) {
                StaffEvent.NewDispute, is StaffEvent.Unknown -> reloadLatest()
                else -> Unit
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        webSocket.unsubscribe(subscription)
    }

    fun setStatus(status: String?) {
        if (_state.value.status == status) return
        _state.value = _state.value.copy(status = status)
        savedStateHandle[KEY_STATUS] = status
        reload()
    }

    /**
     * [reload] after [REFRESH_DEBOUNCE] for a staff event, replacing the one
     * pending, so a burst of events makes one request.
     */
    private fun reloadLatest() {
        eventJob?.cancel()
        eventJob = viewModelScope.launch {
            delay(REFRESH_DEBOUNCE)
            reload()
        }
    }

    fun reload() {
        loadJob?.cancel()
        // A load-more still in flight belongs to the filter being replaced;
        // left running, it would splice that filter's rows into the new list.
        moreJob?.cancel()
        loadJob = viewModelScope.launch {
            val s = _state.value
            _state.value = s.copy(isLoading = true, load = LoadState.Idle, error = null)
            try {
                val r = repository.listDisputes(
                    status = s.status,
                    page = 1,
                    limit = PAGE_SIZE,
                )
                _state.value = _state.value.copy(
                    isLoading = false,
                    disputes = r.disputes,
                    total = r.total,
                    paging = Paging().advance(r.disputes.size, r.total, r.next),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isLoading = false,
                    error = e.toMochiError(),
                )
            }
        }
    }

    /** Reads the next page, from the list's foot or its retry. */
    fun loadMore() {
        val s = _state.value
        if (s.load == LoadState.Loading || s.isLoading || !s.paging.more) return
        moreJob = viewModelScope.launch {
            _state.value = s.copy(load = LoadState.Loading)
            try {
                val r = repository.listDisputes(
                    status = s.status,
                    page = s.paging.page,
                    limit = PAGE_SIZE,
                    after = s.paging.cursor,
                )
                _state.value = _state.value.copy(
                    load = LoadState.Idle,
                    disputes = _state.value.disputes.append(r.disputes) { dispute -> dispute.id },
                    total = r.total,
                    paging = s.paging.advance(r.disputes.size, r.total, r.next),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(load = LoadState.Failed(e.toMochiError()))
            }
        }
    }

    fun openReview(dispute: Dispute) {
        _state.value = _state.value.copy(reviewDialog = dispute)
    }

    fun dismissReview() {
        _state.value = _state.value.copy(reviewDialog = null, submitting = false)
    }

    /**
     * Review a dispute. A null [refundAmountMinor] means a full refund of the
     * dispute total.
     */
    fun reviewDispute(
        status: String,
        resolution: String,
        refundAmountMinor: Long?,
    ) {
        val current = _state.value.reviewDialog ?: return
        if (_state.value.submitting) return

        if (status == "resolved_buyer" && refundAmountMinor != null) {
            if (refundAmountMinor <= 0) {
                _events.tryEmit(DisputesEvent.RefundMustBePositive)
                return
            }
            val remaining = current.total - current.orderRefunded
            if (refundAmountMinor > remaining) {
                _events.tryEmit(DisputesEvent.RefundExceedsRemaining)
                return
            }
        }

        _state.value = _state.value.copy(submitting = true)
        viewModelScope.launch {
            try {
                repository.reviewDispute(
                    id = current.id,
                    status = status,
                    resolution = resolution.takeIf { it.isNotBlank() },
                    refundAmount = refundAmountMinor,
                )
                val before = _state.value.disputes
                val after = before.filter { it.id != current.id }
                val deltaTotal = if (before.size != after.size) 1L else 0L
                _state.value = _state.value.copy(
                    submitting = false,
                    reviewDialog = null,
                    disputes = after,
                    total = (_state.value.total - deltaTotal).coerceAtLeast(0L),
                )
                _events.tryEmit(DisputesEvent.Resolved)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.value = _state.value.copy(submitting = false)
                _events.tryEmit(DisputesEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    companion object {
        // SavedStateHandle keys for filter persistence across process death.
        private const val KEY_STATUS = "filter_status"
    }
}
