// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.reviews

import androidx.lifecycle.SavedStateHandle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.staff.StaffServer
import org.mochios.staff.StaffServer.Companion.ok
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Removing a review is confirmed once: while the removal is under way a second
 * tap of Remove sends nothing more, and the confirmation cannot be dismissed,
 * since each removal the Comptroller takes writes an audit row of its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReviewRemoveTest {

    /** Holds the removal's answer until released. */
    private val held = CountDownLatch(1)

    private val server = StaffServer { request ->
        val path = request.requestUrl!!.encodedPath
        when {
            path.endsWith("-/reviews/list") -> ok(
                """{"reviews": [{"id": "v1", "reviewer": "u1", "reviewer_name": "Ann", "subject": "u2", "subject_name": "Bob",
                   "listing_title": "Teapot", "status": "published"}], "total": 1, "next": ""}""",
            )
            path.endsWith("-/reviews/action") -> {
                held.await(5, TimeUnit.SECONDS)
                ok("""{"id": "v1", "reviewer": "u1", "reviewer_name": "Ann", "subject": "u2", "subject_name": "Bob",
                      "listing_title": "Teapot", "status": "removed"}""")
            }
            else -> null
        }
    }

    @Before
    fun begin() {
        server.start()
    }

    @After
    fun end() {
        held.countDown()
        server.stop()
    }

    @Test
    fun `a second Remove while the first is under way sends nothing more`() {
        val model = ReviewsViewModel(server.repository, SavedStateHandle())
        server.until { !model.state.value.isLoading }
        model.askRemove(model.state.value.reviews.single())
        model.confirmRemove()
        server.until { server.made("-/reviews/action").size == 1 }
        assertTrue(model.state.value.submitting)
        model.confirmRemove()
        model.cancelRemove()
        server.idle()
        assertNotNull("the confirmation stays while the server has not answered", model.state.value.pendingRemove)
        held.countDown()
        server.until { model.state.value.pendingRemove == null }
        assertEquals("THE POINT: one removal", 1, server.made("-/reviews/action").size)
        assertFalse(model.state.value.submitting)
        assertNull(model.state.value.pendingRemove)
        assertEquals("removed", model.state.value.reviews.single().status)
    }
}
