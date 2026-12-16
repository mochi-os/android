// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.listing

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R as MochiR
import org.mochios.android.api.owned
import org.mochios.android.format.formatPrice
import org.mochios.android.i18n.Format
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.NumberFormat
import org.mochios.android.i18n.UserPreferences
import org.mochios.android.i18n.formatTimestamp
import org.mochios.staff.R
import org.mochios.staff.StaffServer
import org.mochios.staff.StaffServer.Companion.ok
import org.mochios.staff.StaffServer.Companion.refused
import org.mochios.staff.model.listingPhotoAddress
import org.mochios.staff.model.parseFactors
import org.mochios.staff.ui.components.listingTypeRes
import org.mochios.staff.ui.components.pricingRes
import org.mochios.staff.ui.listings.ListingActionType
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A listing under review shows in the console whatever its status: its
 * description, condition, price, the factors behind its score, its seller by
 * name and fingerprint, its photos from the staff app's own route and its
 * moderation history, which opens the log for the listing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ListingViewTest {

    @get:Rule
    val rule = createComposeRule()

    private val view = """{"listing": {"id": "l1", "title": "Teapot", "description": "A brown teapot", "condition": "used",
        "type": "digital", "pricing": "auction", "created": 1700000000,
        "price": 1250, "currency": "gbp", "status": "active", "moderation": "hold", "score": 72,
        "factors": "[{\"name\": \"price\", \"score\": 80, \"reason\": \"Price far below similar items\"},
            {\"name\": \"ai_unavailable\", \"score\": 0, \"reason\": \"AI permission not granted, defaulting to soft approval\"},
            {\"name\": \"parse_error\", \"score\": 0, \"reason\": \"\"},
            {\"name\": \"novelty\", \"score\": 10, \"reason\": \"\"}]"},
        "seller": {"id": "s1", "name": "Ann", "fingerprint": "abc123defXYZ"},
        "photos": [{"id": "p1", "position": 0}],
        "history": [{"id": "m1", "listing": "l1", "action": "hold", "actor": "system", "reason": "Held for review", "created": 100},
            {"id": "m0", "listing": "l1", "action": "warning", "actor": "u1", "reason": "counterfeit", "created": 90}]}"""

    /** What staff/listings/approve answers: the listing row as the approval left it. */
    private val approved = """{"id": "l1", "title": "Teapot", "description": "A brown teapot", "condition": "used",
        "type": "digital", "pricing": "auction", "price": 1250, "currency": "gbp", "status": "active",
        "moderation": "manual", "score": 72, "created": 1700000000}"""

    /** Whether a read of the listing after the first is refused. */
    @Volatile private var rereadRefused = false

    /** Whether every read of the listing is refused. */
    @Volatile private var unreadable = false

    /** The listing's title, as the server holds it. */
    @Volatile private var title = "Teapot"

    private val reads = AtomicInteger()

    private val server = StaffServer { request ->
        val path = request.requestUrl!!.encodedPath
        when {
            path.endsWith("-/listings/get") ->
                if (unreadable || (reads.incrementAndGet() > 1 && rereadRefused)) {
                    refused("Listing is not available")
                } else {
                    ok(view.replace("\"title\": \"Teapot\"", "\"title\": \"$title\""))
                }
            path.endsWith("-/listings/approve") -> ok(approved)
            else -> null
        }
    }

    private val format = Format(UserPreferences(numberFormat = NumberFormat.EUROPEAN_DOT_COMMA))

    @Before
    fun begin() {
        server.start()
    }

    @After
    fun end() = server.stop()

    private fun model(): ListingViewModel {
        val model = ListingViewModel(server.repository, SavedStateHandle(mapOf("id" to "l1")))
        server.until { model.state.value.view != null }
        return model
    }

    @Test
    fun `the view reads the listing by its id`() {
        model()
        assertEquals("l1", server.made("-/listings/get").single().requestUrl!!.queryParameter("id"))
    }

    @Test
    fun `the view shows the listing as staff see it`() {
        val model = model()
        var history: String? = null
        rule.setContent {
            CompositionLocalProvider(LocalFormat provides format) {
                ListingScreen(onBack = {}, onOpenHistory = { listing, _ -> history = listing }, onDecided = {}, viewModel = model)
            }
        }
        rule.onNodeWithText("Teapot").assertExists()
        rule.onNodeWithText("A brown teapot").assertExists()
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_condition_used)).assertExists()
        rule.onNodeWithText(formatPrice(1250, "gbp", format)).assertExists()
        rule.onNodeWithText("Price far below similar items").assertExists()
        rule.onNodeWithText("Ann").assertExists()
        rule.onNodeWithText("abc-123-def").assertExists()
        rule.onNodeWithText("Held for review").performScrollTo().performClick()
        assertEquals("l1", history)
    }

    @Test
    fun `a held listing offers its moderator actions`() {
        val model = model()
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model) }
        for (action in listOf(R.string.staff_listings_approve, R.string.staff_listings_reject, R.string.staff_listings_remove)) {
            rule.onNode(hasText(server.context.getString(action)) and hasClickAction()).performScrollTo().assertExists()
        }
    }

    @Test
    fun `the view shows the pricing model, the type and when the listing was created`() {
        val model = model()
        var created = ""
        rule.setContent {
            CompositionLocalProvider(LocalFormat provides format) {
                created = format.formatTimestamp(1700000000)
                ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model)
            }
        }
        for (label in listOf(
            R.string.staff_listing_pricing, R.string.staff_listing_pricing_auction,
            R.string.staff_listing_type, R.string.staff_categories_type_digital,
            R.string.staff_listing_created,
        )) {
            rule.onNodeWithText(server.context.getString(label)).performScrollTo().assertExists()
        }
        rule.onNodeWithText(created).performScrollTo().assertExists()
    }

    @Test
    fun `a pricing model or type this client does not know reads as unknown`() {
        assertEquals(R.string.staff_listing_pricing_pwyw, pricingRes("pwyw"))
        assertEquals(R.string.staff_listing_pricing_subscription, pricingRes("subscription"))
        assertEquals(R.string.staff_listing_pricing_fixed, pricingRes("fixed"))
        assertEquals(R.string.staff_categories_type_physical, listingTypeRes("physical"))
        assertNull(pricingRes("barter"))
        assertNull(listingTypeRes("service"))
    }

    @Test
    fun `the Comptroller's own factors are named in the reader's language, not by its stored English`() {
        val model = model()
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model) }
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_factor_ai_unavailable)).performScrollTo().assertExists()
        rule.onNodeWithText("AI permission not granted, defaulting to soft approval").assertDoesNotExist()
        // Stored with no reason, as newer rows are: still named.
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_factor_parse_error)).performScrollTo().assertExists()
        rule.onNodeWithText("Price far below similar items").performScrollTo().assertExists()
        // The scorer's own factor with no words is still left out.
        assertEquals(
            listOf("price", "ai_unavailable", "parse_error"),
            parseFactors(model.state.value.view!!.listing.factors).map { factor -> factor.name },
        )
    }

    @Test
    fun `a listing that cannot be read is headed as a listing, not as an untitled one`() {
        unreadable = true
        val model = ListingViewModel(server.repository, SavedStateHandle(mapOf("id" to "l1")))
        server.until { model.state.value.error != null }
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model) }
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_heading)).assertExists()
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_untitled)).assertDoesNotExist()
    }

    @Test
    fun `a listing read with no title is headed as an untitled one`() {
        title = ""
        val model = model()
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model) }
        rule.onNodeWithText(server.context.getString(R.string.staff_listing_untitled)).assertExists()
    }

    @Test
    fun `a stored report reason code in the history is shown by its label, other text as stored`() {
        val model = model()
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = {}, viewModel = model) }
        rule.onNodeWithText(server.context.getString(R.string.staff_reports_reason_counterfeit)).performScrollTo().assertExists()
        rule.onNodeWithText("counterfeit").assertDoesNotExist()
        rule.onNodeWithText("Held for review").performScrollTo().assertExists()
    }

    @Test
    fun `an approval shows the listing as the answer has it, and a failed read after it says so with a retry`() {
        rereadRefused = true
        val model = model()
        val seen = CopyOnWriteArrayList<ListingEvent>()
        model.viewModelScope.launch { model.events.collect { event -> seen += event } }
        var decided: String? = null
        rule.setContent { ListingScreen(onBack = {}, onOpenHistory = { _, _ -> }, onDecided = { listing -> decided = listing }, viewModel = model) }
        model.openAction(ListingActionType.APPROVE)
        model.submitAction("", "")
        server.until { seen.any { event -> event is ListingEvent.Stale } }
        assertEquals("manual", model.state.value.view!!.listing.moderation)
        assertEquals("l1", decided)
        assertEquals(ListingEvent.Decided("l1"), seen.single { event -> event is ListingEvent.Decided })
        rule.waitForIdle()
        rule.onNode(hasText(server.context.getString(R.string.staff_listings_approve)) and hasClickAction()).assertDoesNotExist()
        // After the approval's own message, which the host shows first.
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Listing is not available").fetchSemanticsNodes().isNotEmpty() }

        rereadRefused = false
        val before = server.made("-/listings/get").size
        rule.onNode(hasText(server.context.getString(MochiR.string.common_retry)) and hasClickAction()).performClick()
        server.until { server.made("-/listings/get").size == before + 1 && !model.state.value.isLoading }
        assertNull(model.state.value.error)
    }

    @Test
    fun `a photo comes from the staff app's own route, fetched with its credential`() {
        val thumbnail = listingPhotoAddress("l1", "p1", thumbnail = true)!!
        assertEquals("/staff/-/listings/photo?listing=l1&photo=p1&size=thumbnail", thumbnail.address)
        assertEquals(true, owned(thumbnail.address))
        assertEquals("/staff/-/listings/photo?listing=l1&photo=p1", listingPhotoAddress("l1", "p1")!!.address)
        assertEquals("/staff/-/listings/photo?listing=l1&photo=..%2Fp1", listingPhotoAddress("l1", "../p1")!!.address)
        assertNull(listingPhotoAddress("l1", ".."))
    }
}
