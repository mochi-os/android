// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.market.FlowServer
import org.mochios.market.settle
import org.mochios.market.ui.buying.MyPurchasesViewModel
import org.mochios.market.ui.checkout.CheckoutViewModel
import org.mochios.market.ui.editor.EditListingViewModel
import org.mochios.market.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A screen left while one of its best-effort reads waits on the server: the
 * read's cancellation was taken for a failed read, so the screen went on to
 * its next request and was shown loaded once gone, and, in the catch around
 * it, with an error.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreensLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: FlowServer

    /** Counted down as the held request reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the held request's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        AppContext.set(context)
        server = FlowServer()
        server.data(
            "-/listings/viewer/get",
            """{"listing": {"id": "l1", "title": "Lamp", "price": 1000, "currency": "gbp", "pricing": "fixed",
                "type": "physical", "status": "active", "shipping": 1, "pickup": 1}, "shipping": []}""",
        )
        server.data("-/shipping/regions", """{"countries": ["GB"], "groups": {"world": []}}""")
        server.data("-/accounts/get", """{"id": "b1"}""")
        server.data("-/categories/list", "[]")
        server.data("-/accounts/stripe/status", """{"charges_enabled": true, "payouts_enabled": true}""")
        server.data("-/accounts/fees", """{"platform": 5, "minimums": {"gbp": 30}}""")
    }

    @After
    fun end() {
        gate.countDown()
        server.stop()
    }

    /** Holds the answer to [path] until the test lets it go. */
    private fun hold(path: String, json: String) = server.on(path) {
        reached.countDown()
        gate.await(5, TimeUnit.SECONDS)
        MockResponse().setBody("""{"data": $json}""")
    }

    /** Clears [model], as leaving its screen does, once the held request has reached the server. */
    private fun leave(model: ViewModel) {
        until("the held request") { reached.count == 0L }
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        gate.countDown()
        settle()
    }

    @Test
    fun `a checkout left while the regions are read asks nothing more and shows nothing`() {
        hold("-/shipping/regions", """{"countries": ["GB"], "groups": {"world": []}}""")
        val model = CheckoutViewModel(SavedStateHandle(mapOf("listingId" to "l1")), server.repository(context))
        leave(model)
        assertEquals("THE POINT: no request once left", 0, server.of("-/accounts/get").size)
        assertTrue("nothing shown loaded", model.uiState.value.isLoading)
        assertNull("nor an error", model.uiState.value.error)
    }

    @Test
    fun `a checkout left while the buyer's account is read shows nothing`() {
        hold("-/accounts/get", """{"id": "b1"}""")
        val model = CheckoutViewModel(SavedStateHandle(mapOf("listingId" to "l1")), server.repository(context))
        leave(model)
        assertTrue("THE POINT: nothing shown loaded once left", model.uiState.value.isLoading)
        assertNull("nor an error", model.uiState.value.error)
        assertNull(model.uiState.value.listing)
    }

    // The repository mapped the read's cancellation to an error, which the
    // screen showed once gone.
    @Test
    fun `purchases left while they are read show no error`() {
        hold("-/orders/purchases", """{"orders": [], "total": 0}""")
        val model = MyPurchasesViewModel(SavedStateHandle(), server.repository(context))
        leave(model)
        assertNull("THE POINT: no error once left", model.uiState.value.error)
        assertTrue("nothing shown loaded", model.uiState.value.isInitialLoading)
    }

    @Test
    fun `a new listing's editor left while the regions are read shows nothing`() {
        hold("-/shipping/regions", """{"countries": ["GB"], "groups": {"world": []}}""")
        val model = EditListingViewModel(SavedStateHandle(mapOf("id" to "new")), server.repository(context))
        leave(model)
        assertTrue("THE POINT: nothing shown loaded once left", model.state.value.isLoading)
        assertNull("nor an error", model.state.value.error)
    }
}
