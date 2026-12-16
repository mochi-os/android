// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.reviews

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.market.FlowServer
import org.mochios.market.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A response to a received review is shown on the review as the list had it:
 * the reviewer's name and the listing's title stay, whatever the response's
 * answer carries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewsRespondTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: FlowServer

    @Before
    fun begin() {
        AppContext.set(context)
        server = FlowServer()
        server.data(
            "-/reviews/inbox",
            """{"reviews": [{"id": "r1", "order": "o1", "reviewer": "b1", "rating": 5, "text": "Lovely",
                "reviewer_name": "Ana", "reviewer_fingerprint": "abc123def", "listing_title": "Lamp"}], "total": 1}""",
        )
        // A Comptroller from before #361 answers the bare row.
        server.data("-/reviews/respond", """{"id": "r1", "order": "o1", "reviewer": "b1", "rating": 5, "text": "Lovely", "response": "Thank you"}""")
    }

    @After
    fun end() = server.stop()

    @Test
    fun `a response keeps the reviewer and listing the list named`() {
        val model = ReviewsViewModel(server.repository(context))
        until("the reviews") { model.state.value.received.reviews.isNotEmpty() }
        model.setResponseDraft("r1", "Thank you")
        model.submitResponse("r1")
        until("the response") { model.state.value.received.reviews.single().response.isNotEmpty() }
        val review = model.state.value.received.reviews.single()
        assertEquals("Thank you", review.response)
        assertEquals("THE POINT (#361): not Unknown", "Ana", review.reviewerName)
        assertEquals("Lamp", review.listingTitle)
        assertEquals("abc123def", review.reviewerFingerprint)
    }
}
