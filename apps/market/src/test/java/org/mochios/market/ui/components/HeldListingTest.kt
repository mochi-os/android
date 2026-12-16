// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.mochios.market.ui.listing.OwnerActions
import org.mochios.market.ui.selling.ListingRow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.market.R
import org.mochios.market.model.Listing
import org.mochios.market.model.ListingStatus
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A live listing moderation holds is shown to its seller as held, not active,
 * with the reason staff gave; a rejected one as rejected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeldListingTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun `a held listing reads as held`() {
        assertEquals(ListingStatus.HELD, Listing(status = ListingStatus.ACTIVE, moderation = "hold").shownStatus())
        assertEquals(ListingStatus.ACTIVE, Listing(status = ListingStatus.ACTIVE).shownStatus())
        assertEquals(ListingStatus.REJECTED, Listing(status = ListingStatus.REMOVED, moderation = "rejected").shownStatus())
    }

    @Test
    fun `the seller is told it is held, with staff's reason`() {
        rule.setContent {
            ModerationNotice(Listing(status = ListingStatus.ACTIVE, moderation = "hold", notes = "Photos needed"))
        }
        assertEquals(1, rule.onAllNodesWithText(context.getString(R.string.market_listing_held_title)).fetchSemanticsNodes().size)
        assertEquals(1, rule.onAllNodesWithText("Photos needed").fetchSemanticsNodes().size)
    }

    @Test
    fun `a listing on sale has no notice`() {
        rule.setContent { ModerationNotice(Listing(status = ListingStatus.ACTIVE, notes = "Approved")) }
        assertEquals(0, rule.onAllNodesWithText("Approved").fetchSemanticsNodes().size)
    }

    private fun appeals() = rule.onAllNodesWithText(context.getString(R.string.market_listings_appeal)).fetchSemanticsNodes().size

    private val held = Listing(id = "l1", status = ListingStatus.ACTIVE, moderation = "hold")
    private val rejected = Listing(id = "l1", title = "Lamp", status = ListingStatus.REMOVED, moderation = "rejected")

    @Composable
    private fun Owner(listing: Listing, pending: Boolean) = Column {
        OwnerActions(listing, appealPending = pending, onEdit = {}, onDelete = {}, onRelist = {}, onClear = {}, onAppeal = {}, onShare = {})
    }

    @Test
    fun `a held or rejected listing's page offers Appeal only while no appeal is undecided`() {
        var shown by mutableStateOf(held to false)
        rule.setContent { Owner(shown.first, shown.second) }
        assertEquals(1, appeals())
        shown = held to true
        rule.waitForIdle()
        assertEquals("THE POINT (#357): no second appeal the Comptroller refuses", 0, appeals())
        shown = rejected to false
        rule.waitForIdle()
        assertEquals(1, appeals())
        shown = rejected to true
        rule.waitForIdle()
        assertEquals(0, appeals())
    }

    @Test
    fun `My listings offers a rejected listing Appeal only while no appeal is undecided`() {
        var shown by mutableStateOf(rejected)
        rule.setContent {
            ListingRow(shown, onClick = {}, onEdit = {}, onDelete = {}, onRelist = {}, onClear = {}, onAppeal = {}, onShare = {})
        }
        assertEquals(1, appeals())
        shown = rejected.copy(appealPending = true)
        rule.waitForIdle()
        assertEquals("THE POINT (#357): the row reads listings/mine's appeal_pending", 0, appeals())
    }

    @Test
    fun `appeal_pending is read from listings mine`() {
        val row = com.google.gson.Gson().fromJson("""{"id": "l1", "appeal_pending": true}""", Listing::class.java)
        assertEquals(true, row.appealPending)
    }
}
