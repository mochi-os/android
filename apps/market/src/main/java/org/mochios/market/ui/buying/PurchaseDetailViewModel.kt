// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.buying

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.userMessage
import org.mochios.android.util.AttachmentOpener
import org.mochios.android.util.catching
import org.mochios.market.model.Asset
import org.mochios.market.model.AssetDownload
import org.mochios.market.R
import org.mochios.market.model.AuditEvent
import org.mochios.market.model.Dispute
import org.mochios.market.model.OrderDetailResponse
import org.mochios.market.repository.MarketRepository
import javax.inject.Inject

/**
 * Whether the buyer may withdraw [dispute]: one they opened, while it is open
 * or answered. A chargeback is the bank's, and the Comptroller refuses a
 * decided dispute.
 */
internal fun withdrawable(dispute: Dispute): Boolean =
    dispute.opener != "stripe" && (dispute.status == "open" || dispute.status == "responded")

data class PurchaseDetailUiState(
    val isLoading: Boolean = true,
    val detail: OrderDetailResponse? = null,
    val audit: List<AuditEvent> = emptyList(),
    val error: MochiError? = null,
    val submitting: Boolean = false,
    /** True while an asset is being fetched, so the row can show progress. */
    val downloading: Boolean = false,
)

sealed interface PurchaseDetailEvent {
    data class Toast(val message: String) : PurchaseDetailEvent
    data class OpenUrl(val url: String) : PurchaseDetailEvent
    /** Bytes are cached and ready; the screen hands them to a viewer. */
    data class OpenFile(val file: File, val mime: String) : PurchaseDetailEvent
}

@HiltViewModel
class PurchaseDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: MarketRepository,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    val orderId: String = savedStateHandle.get<String>("orderId").orEmpty()

    private val _uiState = MutableStateFlow(PurchaseDetailUiState())
    val uiState: StateFlow<PurchaseDetailUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<PurchaseDetailEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<PurchaseDetailEvent> = _events.asSharedFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null)
            try {
                val detail = repository.getOrder(orderId)
                val audit = catching {
                    repository.auditObject(kind = "order", objectId = orderId).audit
                }.getOrDefault(emptyList())
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    detail = detail,
                    audit = audit,
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.toMochiError(),
                )
            }
        }
    }

    fun confirmDelivery() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(submitting = true)
            try {
                val updated = repository.confirmOrder(orderId)
                val current = _uiState.value.detail
                _uiState.value = _uiState.value.copy(
                    submitting = false,
                    detail = current?.copy(order = updated),
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(submitting = false)
                _events.tryEmit(PurchaseDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    fun requestRefund(reason: String, description: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(submitting = true)
            try {
                // Buyer-initiated dispute → server treats as refund request.
                repository.disputeOrder(orderId, reason = reason, description = description)
                // Reload so the dispute card appears. load() runs its own
                // coroutine and never touches `submitting`, so release it here
                // or every other action on the order stays disabled.
                load()
                _uiState.value = _uiState.value.copy(submitting = false)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(submitting = false)
                _events.tryEmit(PurchaseDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    /**
     * Withdraw the buyer's own dispute: it is resolved in the seller's favour
     * and the order goes back where the dispute found it, so the order is read
     * again.
     */
    fun withdrawDispute() {
        val dispute = _uiState.value.detail?.dispute ?: return
        if (!withdrawable(dispute)) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(submitting = true)
            try {
                repository.withdrawDispute(dispute.id)
                load()
                _uiState.value = _uiState.value.copy(submitting = false)
                _events.tryEmit(PurchaseDetailEvent.Toast(context.getString(R.string.market_purchase_dispute_withdrawn)))
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(submitting = false)
                _events.tryEmit(PurchaseDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    fun submitReview(rating: Int, body: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(submitting = true)
            try {
                val review = repository.createReview(orderId, rating, body)
                val current = _uiState.value.detail
                _uiState.value = _uiState.value.copy(
                    submitting = false,
                    detail = current?.copy(review = review, canReview = false),
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(submitting = false)
                _events.tryEmit(PurchaseDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    /**
     * Fetches through the authenticated client: the asset action is not public,
     * so a Custom Tab (which carries no credentials) cannot download it. Saving
     * needs a Context, so the bytes land here and the screen only launches the
     * viewer.
     */
    fun requestDownload(asset: Asset) {
        if (_uiState.value.downloading) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(downloading = true)
            try {
                when (val outcome = repository.downloadAsset(asset)) {
                    is AssetDownload.External ->
                        _events.tryEmit(PurchaseDetailEvent.OpenUrl(outcome.url))
                    is AssetDownload.Bytes -> {
                        val saved = withContext(Dispatchers.IO) {
                            AttachmentOpener.cacheBytes(
                                context = context,
                                fileName = outcome.fileName,
                                body = outcome.body,
                            )
                        }
                        _events.tryEmit(
                            PurchaseDetailEvent.OpenFile(saved, outcome.mime),
                        )
                    }
                }
            } catch (e: Exception) {
                _events.tryEmit(PurchaseDetailEvent.Toast(e.toMochiError().userMessage()))
            } finally {
                _uiState.value = _uiState.value.copy(downloading = false)
            }
        }
    }
}
