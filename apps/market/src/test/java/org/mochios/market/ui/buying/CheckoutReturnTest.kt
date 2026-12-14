// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.buying

import androidx.lifecycle.SavedStateHandle
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.market.FlowServer
import org.mochios.market.settle
import org.mochios.market.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A return from Stripe Checkout is not taken as proof of the payment: the
 * purchases and the subscriptions opened with its session ask the Comptroller
 * once what became of it, say so, and read the list again when it was paid.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CheckoutReturnTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: FlowServer

    @Before
    fun begin() {
        AppContext.set(context)
        server = FlowServer()
        server.data("-/orders/purchases", """{"orders": [], "total": 0}""")
        server.data("-/bids/mine", """{"bids": [], "total": 0}""")
        server.data("-/subscriptions/mine", """{"subscriptions": [], "total": 0}""")
    }

    @After
    fun end() = server.stop()

    private fun confirming(status: String) =
        server.data("-/checkout/confirm", """{"status": "$status", "order": "o1", "subscription": ""}""")

    private fun purchases(session: String?) = MyPurchasesViewModel(
        SavedStateHandle(if (session == null) emptyMap() else mapOf("session" to session)),
        server.repository(context),
    )

    @Test
    fun `a paid return is asked about once, said, and the purchases read again`() {
        confirming("paid")
        val model = purchases("cs_test_a1")
        until("the answer") { model.checkout.notice.value != null }
        assertEquals("THE POINT: the Comptroller is asked about the session", listOf("cs_test_a1"), server.of("-/checkout/confirm").map { it.fields["session"] })
        assertEquals(CheckoutNotice.Paid, model.checkout.notice.value)
        until("the second read") { server.of("-/orders/purchases").size == 2 }
        model.checkout.shown()
        assertNull(model.checkout.notice.value)
    }

    @Test
    fun `a payment still processing is said, and the list not read again`() {
        confirming("processing")
        val model = purchases("cs_test_a1")
        until("the answer") { model.checkout.notice.value != null }
        assertEquals(CheckoutNotice.Processing, model.checkout.notice.value)
        settle()
        assertEquals(1, server.of("-/orders/purchases").size)
    }

    @Test
    fun `an unpaid session is said as not completed`() {
        confirming("expired")
        val model = purchases("cs_test_a1")
        until("the answer") { model.checkout.notice.value != null }
        assertEquals(CheckoutNotice.Unpaid, model.checkout.notice.value)
    }

    @Test
    fun `a refused question is said in the server's words`() {
        server.on("-/checkout/confirm") { MockResponse().setResponseCode(403).setBody("""{"error": "Not your session"}""") }
        val model = purchases("cs_test_a1")
        until("the answer") { model.checkout.notice.value != null }
        assertEquals(true, model.checkout.notice.value is CheckoutNotice.Failed)
    }

    @Test
    fun `purchases opened without a session, or with one of another shape, ask nothing`() {
        confirming("paid")
        purchases(null)
        purchases("x&listing=1")
        settle()
        assertEquals(0, server.of("-/checkout/confirm").size)
    }

    @Test
    fun `a paid subscription return reads the subscriptions again`() {
        confirming("paid")
        val model = MySubscriptionsViewModel(SavedStateHandle(mapOf("session" to "cs_test_b2")), server.repository(context))
        until("the answer") { model.checkout.notice.value != null }
        assertEquals(CheckoutNotice.Paid, model.checkout.notice.value)
        until("the second read") { server.of("-/subscriptions/mine").size == 2 }
    }
}
