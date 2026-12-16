// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.listing

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.api.userMessage
import org.mochios.android.auth.SessionManager
import org.mochios.android.util.AttachmentOpener
import org.mochios.android.i18n.Format
import org.mochios.android.share.Shared
import org.mochios.market.ui.components.listingShare
import org.mochios.market.R
import org.mochios.market.lib.RecentlyViewedStore
import org.mochios.market.lib.ReportedStore
import org.mochios.market.model.AssetDownload
import org.mochios.market.model.AuctionStatus
import org.mochios.market.model.ListingStatus
import org.mochios.market.model.PricingModel
import org.mochios.market.model.AuditEvent
import org.mochios.market.model.Category
import org.mochios.market.model.Currency
import org.mochios.market.model.ListingDetailResponse
import org.mochios.market.model.Photo
import org.mochios.market.model.RemovalCheck
import org.mochios.market.model.Review
import org.mochios.market.repository.MarketRepository
import org.mochios.market.repository.SavedRepository
import javax.inject.Inject

data class ListingDetailUiState(
    val isLoading: Boolean = true,
    val listing: ListingDetailResponse? = null,
    val photos: List<Photo> = emptyList(),
    val audit: List<AuditEvent> = emptyList(),
    val categories: List<Category> = emptyList(),
    val sellerReviews: List<Review> = emptyList(),
    val error: MochiError? = null,
    /** True while a digital asset is being fetched. */
    val downloadingAsset: Boolean = false,
    /** True while the caller's reservation on this listing is being released. */
    val cancellingReservation: Boolean = false,
    /**
     * The server's clock less the phone's, in seconds, as the listing was
     * read: an auction's time left is the server's, not a phone set wrong.
     */
    val offset: Long = 0,
)

/** What the listing page offers its viewer to do, apart from the owner's own actions. */
sealed interface Offer {
    /** Buy now; [resume] when the viewer's own checkout is already under way. */
    data class Buy(val resume: Boolean) : Offer
    data object Subscribe : Offer
    /** Already subscribed: manage it from Subscriptions. */
    data object Subscribed : Offer
    data object Bid : Offer
    /** Won the auction and not yet paid. */
    data object Pay : Offer
    /**
     * Won the auction and did not pay in time: the Comptroller has let the
     * sale lapse and takes no payment for it.
     */
    data object Lapsed : Offer
    /**
     * A running auction past its close by the server's clock as estimated
     * here, which the Comptroller has not yet answered closed: its outcome
     * is being asked for. Decided by the page, which counts the time.
     */
    data object Closing : Offer
    /** The viewer's order on a listing no longer on sale. */
    data class Order(val id: String) : Offer
    /** An auction not yet open, opening at [opens] (epoch seconds). */
    data class Opens(val opens: Long) : Offer
    /** An auction over, not won by the viewer. */
    data object Ended : Offer
    /** Nothing: the viewer's own listing, or one not on sale, whose status badge says so. */
    data object None : Offer
}

/**
 * What [viewer] can do with this listing, from its status, its auction's,
 * and the order, checkout and subscription the viewer already holds; as the
 * web's listing page decides.
 */
internal fun ListingDetailResponse.offer(viewer: String?): Offer {
    if (viewer != null && viewer == listing.seller) return Offer.None
    val order = myOrder?.id?.takeIf { it.isNotEmpty() }
    if (listing.pricing == PricingModel.AUCTION) {
        val auction = auction ?: return Offer.None
        return when (auction.status) {
            AuctionStatus.SCHEDULED -> Offer.Opens(auction.opens)
            AuctionStatus.ACTIVE -> if (listing.status == ListingStatus.ACTIVE) Offer.Bid else Offer.Ended
            // The Comptroller takes the winner's payment only while the
            // auction has ended with a sale; once the payment window passed
            // (payment_overdue) the listing is expired and the sale lapsed.
            AuctionStatus.ENDED_SOLD ->
                if (auction.mine == true) order?.let { Offer.Order(it) } ?: Offer.Pay else Offer.Ended
            AuctionStatus.PAYMENT_OVERDUE ->
                if (auction.mine == true) order?.let { Offer.Order(it) } ?: Offer.Lapsed else Offer.Ended
            else -> Offer.Ended
        }
    }
    val reserved = myReservation != null
    if (listing.status != ListingStatus.ACTIVE && !reserved) {
        return order?.let { Offer.Order(it) } ?: Offer.None
    }
    if (listing.pricing == PricingModel.SUBSCRIPTION) {
        return if (mySubscription != null) Offer.Subscribed else Offer.Subscribe
    }
    return Offer.Buy(resume = reserved)
}

/**
 * Whether [viewer] may download this listing's files: its seller, a buyer with
 * a paid order, or a subscriber the Comptroller says is entitled. The
 * subscription's status alone is not the rule: an active one whose paid period
 * has lapsed is refused, and a past-due one inside it is not.
 */
internal fun ListingDetailResponse.downloadable(viewer: String?): Boolean {
    if (viewer != null && viewer == listing.seller) return true
    if (myOrder?.status in PAID) return true
    return mySubscription?.entitled == true
}

/** Order statuses the server lets a buyer download in. */
private val PAID = setOf("paid", "shipped", "delivered", "completed")

/**
 * How long after an answer that still has an auction past its time the page
 * asks again, in milliseconds, doubling each time, and how many times.
 */
internal const val AUCTION_DUE_WAIT = 1_000L
internal const val AUCTION_DUE_TRIES = 5

/**
 * A message for the screen's snackbar; with [amount] and [currency], the
 * message names that price, written in the user's number format as it is
 * shown.
 */
data class ListingDetailSnackbar(
    val messageRes: Int,
    val amount: Long? = null,
    val currency: Currency? = null,
)

/** One-shot outcomes of a digital-asset download. */
sealed interface ListingDetailEvent {
    data class Toast(val message: String) : ListingDetailEvent
    /** Hosted elsewhere: the screen opens this externally. */
    data class OpenUrl(val url: String) : ListingDetailEvent
    /** Bytes cached and ready; the screen hands them to a viewer. */
    data class OpenFile(val file: File, val mime: String) : ListingDetailEvent
}

@HiltViewModel
class ListingDetailViewModel @Inject constructor(
    private val repository: MarketRepository,
    private val savedRepository: SavedRepository,
    private val recentStore: RecentlyViewedStore,
    private val reportedStore: ReportedStore,
    @param:ApplicationContext private val context: Context,
    private val session: SessionManager,
) : ViewModel() {

    private val _state = MutableStateFlow(ListingDetailUiState())
    val state: StateFlow<ListingDetailUiState> = _state.asStateFlow()

    private val _shares = MutableSharedFlow<Shared>(extraBufferCapacity = 1)

    /** The listing, readied for the system share sheet. */
    val shares: SharedFlow<Shared> = _shares.asSharedFlow()

    /** Share the listing shown, its price in [format]. */
    fun share(format: Format) {
        val listing = _state.value.listing?.listing ?: return
        _shares.tryEmit(listingShare(listing, session.getServerUrlBlocking(), format))
    }

    private val _events = MutableSharedFlow<ListingDetailEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<ListingDetailEvent> = _events.asSharedFlow()

    /**
     * Fetches through the authenticated client: the asset action is not public,
     * so a Custom Tab (no token or cookie) gets a 401.
     */
    fun downloadAsset(assetId: String) {
        if (_state.value.downloadingAsset) return
        viewModelScope.launch {
            _state.value = _state.value.copy(downloadingAsset = true)
            try {
                when (val outcome = repository.downloadAsset(_state.value.listing?.assets.orEmpty().first { asset -> asset.id == assetId })) {
                    is AssetDownload.External ->
                        _events.tryEmit(ListingDetailEvent.OpenUrl(outcome.url))
                    is AssetDownload.Bytes -> {
                        val saved = withContext(Dispatchers.IO) {
                            AttachmentOpener.cacheBytes(context, outcome.fileName, outcome.body)
                        }
                        _events.tryEmit(ListingDetailEvent.OpenFile(saved, outcome.mime))
                    }
                }
            } catch (e: Exception) {
                _events.tryEmit(ListingDetailEvent.Toast(e.toMochiError().userMessage()))
            } finally {
                _state.value = _state.value.copy(downloadingAsset = false)
            }
        }
    }

    private val _snackbar = MutableSharedFlow<ListingDetailSnackbar>(extraBufferCapacity = 4)
    val snackbar: SharedFlow<ListingDetailSnackbar> = _snackbar.asSharedFlow()

    /** Carries the new listing id after a successful relist so the screen can navigate to its editor. */
    private val _navigateToEdit = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val navigateToEdit: SharedFlow<String> = _navigateToEdit.asSharedFlow()

    private val _closed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Fires once the listing is deleted, so the screen leaves it. */
    val closed: SharedFlow<Unit> = _closed.asSharedFlow()

    private var currentId: String = ""

    init {
        loadCategories()
    }

    private fun loadCategories() {
        viewModelScope.launch {
            try {
                // Await the categories before reading the state to copy from —
                // inline, the receiver is captured before the suspend and a slow
                // response writes back a pre-load snapshot.
                val categories = repository.listCategories()
                _state.update { state -> state.copy(categories = categories) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Categories non-critical; category chip just hides itself.
            }
        }
    }

    fun load(id: String) {
        if (id.isBlank()) {
            _state.value = _state.value.copy(
                isLoading = false,
                error = MochiError.Local(R.string.market_listing_detail_not_found),
            )
            return
        }
        reread(id)
    }

    /** The read under way, with the re-reads while an auction's answer lags its time. */
    private var due: Job? = null

    /**
     * The listing's auction has reached its close, or its opening, by the
     * server's clock as estimated here, so the page reads it again for the
     * outcome.
     */
    fun auctionDue(id: String) {
        if (id.isBlank()) return
        reread(id)
    }

    /**
     * Read the listing, and again while the answer has its auction past its
     * time. The Comptroller judges by its own clock and answers an auction it
     * has not yet closed (or opened) as it was, so such an answer is read
     * again a second later, then backing off, a few times; a page opened on
     * one does the same. A close moved by a late bid is not past its time, so
     * the count simply goes on to it.
     */
    private fun reread(id: String) {
        currentId = id
        due?.cancel()
        due = viewModelScope.launch {
            if (!read(id)) return@launch
            var wait = AUCTION_DUE_WAIT
            repeat(AUCTION_DUE_TRIES) {
                if (!lagging()) return@launch
                delay(wait)
                wait *= 2
                if (!read(id)) return@launch
            }
        }
    }

    /**
     * Whether the auction shown is past its close (still running) or its
     * opening (still scheduled) by the server's clock as estimated here.
     */
    private fun lagging(): Boolean {
        val state = _state.value
        val auction = state.listing?.auction ?: return false
        val now = System.currentTimeMillis() / 1000L + state.offset
        return when (auction.status) {
            AuctionStatus.ACTIVE -> auction.closes in 1L..now
            AuctionStatus.SCHEDULED -> auction.opens in 1L..now
            else -> false
        }
    }

    /** Read the listing [id] and its parts onto the page; false when the read failed. */
    private suspend fun read(id: String): Boolean {
        _state.value = _state.value.copy(isLoading = true, error = null)
        return try {
                coroutineScope {
                    // The detail payload embeds only the primary photo, which
                    // shows until the full set, best-effort from
                    // `-/photos/list`, arrives; it needs only the id.
                    val photos = async {
                        quietly { repository.listPhotos(id).sortedBy { it.rank } }
                    }
                    val resp = repository.getListing(id)
                    // Whole seconds of the server's less the phone's, read so
                    // that the estimate is never ahead of the server's clock:
                    // the server's second began at or before the answer
                    // arrived, so the phone's time is taken rounded up. An
                    // estimate ahead would ask for an auction's outcome before
                    // the Comptroller has closed it.
                    val offset = if (resp.now > 0L) resp.now - (System.currentTimeMillis() + 999L) / 1000L else 0L
                    _state.update { state -> state.copy(isLoading = false, listing = resp, error = null, offset = offset) }
                    // Each part lands on the state as it is then: awaited first,
                    // so a later answer never puts back an earlier copy.
                    launch {
                        val list = photos.await().orEmpty()
                        _state.update { state -> state.copy(photos = list) }
                    }
                    // The comptroller shows the timeline to the seller, to a buyer
                    // with an order on the listing and to staff, and refuses
                    // anyone else; it is asked for only by a seller or buyer,
                    // as staff carry no sign of it here. Best-effort, as a
                    // refusal must not blow up the detail render.
                    launch {
                        val viewer = session.getBoundIdentity()
                        val party = viewer != null && (viewer == resp.listing.seller || resp.myOrder != null)
                        val audit = if (party) quietly { repository.auditTrail(kind = "listing", objectId = id) } else null
                        _state.update { state -> state.copy(audit = audit.orEmpty()) }
                    }
                    // Best-effort. `role` is the reviewer's perspective: reviews of
                    // this seller are those written by buyers.
                    launch {
                        val sellerId = resp.seller.id
                        val reviews = if (sellerId.isBlank()) null else quietly {
                            repository.accountReviews(id = sellerId, role = "buyer").reviews
                        }
                        _state.update { state -> state.copy(sellerReviews = reviews.orEmpty()) }
                    }
                    // Record the visit for the "recently viewed" rail. Best-effort —
                    // a write failure here must not surface as a load error.
                    try {
                        recentStore.push(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // ignore
                    }
                    savedRepository.refresh()
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { state -> state.copy(isLoading = false, error = e.toMochiError()) }
                false
            }
    }

    /** [block]'s answer, or null when it fails: for the parts of the page that
     *  may be missing without failing it. */
    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    fun toggleSave() {
        val listing = _state.value.listing?.listing ?: return
        if (listing.id.isEmpty()) return
        viewModelScope.launch {
            try {
                savedRepository.toggle(listing)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The bookmark is back as it was; say why.
                _events.emit(ListingDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    /**
     * [onSuccess] and [onFailure] have no defaults, so a caller cannot pass one
     * trailing lambda and have it land on the wrong outcome.
     */
    fun reportListing(
        reason: String,
        details: String,
        onSuccess: () -> Unit,
        onFailure: (MochiError) -> Unit,
    ) {
        val id = currentId
        if (id.isEmpty()) return
        viewModelScope.launch {
            try {
                repository.createReport(
                    target = id,
                    type = "listing",
                    reason = reason,
                    details = details.ifBlank { null },
                )
                reportedStore.markReported(id)
                _snackbar.emit(
                    ListingDetailSnackbar(
                        org.mochios.market.R.string.market_report_dialog_success,
                    )
                )
                onSuccess()
            } catch (e: Exception) {
                onFailure(e.toMochiError())
            }
        }
    }

    /**
     * [onSuccess] runs for every accepted bid, [onInstantWin] additionally
     * when it met the buy-now price. [onSuccess] and [onFailure] have no
     * defaults, so a caller passing one trailing lambda fails to compile
     * instead of binding it to [onInstantWin].
     */
    fun placeBid(
        amount: Long,
        ceiling: Long?,
        currency: Currency,
        onSuccess: () -> Unit,
        onFailure: (MochiError) -> Unit,
        onInstantWin: () -> Unit,
    ) {
        val auctionId = _state.value.listing?.auction?.id ?: return
        viewModelScope.launch {
            try {
                val result = repository.placeBid(auctionId, amount, ceiling)
                if (result.instant == true) onInstantWin()
                // Branch on the server's bid outcome (matches the web listing
                // page): an instant buy-it-now win, an immediate outbid by an
                // existing proxy ceiling, or an ordinary accepted bid.
                val snackbar = when {
                    result.instant == true -> ListingDetailSnackbar(
                        org.mochios.market.R.string.market_bid_dialog_instant_win,
                    )
                    result.outbid == true -> ListingDetailSnackbar(
                        org.mochios.market.R.string.market_bid_dialog_outbid,
                        amount = result.currentBid ?: amount,
                        currency = currency,
                    )
                    else -> ListingDetailSnackbar(
                        org.mochios.market.R.string.market_bid_dialog_success,
                    )
                }
                _snackbar.emit(snackbar)
                // Refresh so the new high bid and history surface immediately.
                load(currentId)
                onSuccess()
            } catch (e: Exception) {
                onFailure(e.toMochiError())
            }
        }
    }

    /**
     * Release the caller's in-progress checkout, so the listing offers Buy now
     * again. Reloads on success: the reservation is part of the detail payload,
     * so the button has to disappear with it.
     */
    fun cancelReservation() {
        val id = currentId
        if (id.isEmpty()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(cancellingReservation = true)
            try {
                repository.cancelReservation(id)
                _snackbar.emit(
                    ListingDetailSnackbar(
                        org.mochios.market.R.string.market_listing_checkout_cancelled,
                    )
                )
                load(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.emit(ListingDetailEvent.Toast(e.toMochiError().userMessage()))
            } finally {
                _state.value = _state.value.copy(cancellingReservation = false)
            }
        }
    }

    fun relistListing() {
        val id = currentId
        if (id.isEmpty()) return
        viewModelScope.launch {
            try {
                val resp = repository.relistListing(id)
                _navigateToEdit.emit(resp.listing.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _events.emit(ListingDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    /**
     * Deletes the listing: a draft outright, a live one removed from sale, a
     * rejected one cleared from the seller's list. [closed] fires once done.
     */
    fun deleteListing() {
        val id = currentId
        if (id.isEmpty()) return
        viewModelScope.launch {
            try {
                repository.deleteListing(id)
                _closed.emit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The server says why, such as orders still open on it.
                _events.emit(ListingDetailEvent.Toast(e.toMochiError().userMessage()))
            }
        }
    }

    /**
     * What removing the listing would cut off (live bidders, subscribers), or
     * null when the server can't say.
     */
    suspend fun removalCheck(): RemovalCheck? {
        val id = currentId
        if (id.isEmpty()) {
            return null
        }
        return try {
            repository.listingRemovalCheck(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    fun isSaved(): Flow<Boolean> =
        savedRepository.observeIds().map { set -> currentId in set }

    fun isReported(): Flow<Boolean> =
        reportedStore.observe().map { set -> currentId.toString() in set }
}
