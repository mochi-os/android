// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.listing

import android.os.Looper
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.market.FlowServer
import org.mochios.market.lib.RecentlyViewedStore
import org.mochios.market.lib.ReportedStore
import org.mochios.market.model.AuctionStatus
import org.mochios.market.repository.SavedRepository
import org.mochios.market.settle
import org.mochios.market.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * An auction's page asks for the outcome as the auction closes. The
 * Comptroller closes it by its own clock, which the page's estimate may run
 * ahead of, and answers it still running until it has: the page asks again
 * until the answer has it closed, rather than once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AuctionDueTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: FlowServer
    private val reads = AtomicInteger()

    /** How many reads answer the auction still running before it is closed. */
    @Volatile private var running = 0

    /** Seconds from the server's now to the close it answers while running. */
    @Volatile private var closes = -5L

    @Before
    fun begin() {
        AppContext.set(context)
        server = FlowServer()
        server.on("-/listings/viewer/get") {
            val now = System.currentTimeMillis() / 1000L
            val status = if (reads.getAndIncrement() < running) "active" else "ended_sold"
            MockResponse().setBody(
                """{"data": {"listing": {"id": "l1", "title": "Clock", "seller": "s1", "pricing": "auction", "status": "active"},
                   "seller": {"id": "s1"}, "now": $now,
                   "auction": {"id": "a1", "listing": "l1", "status": "$status", "closes": ${now + closes}, "bid": 500}}}""",
            )
        }
    }

    /**
     * Ends only once the last read has run to its end. A read records the visit
     * in the recently viewed store, whose DataStore every test shares, and its
     * change runs on the main looper the read came from: a test ending with it
     * still queued there has it dropped as the looper is reset, which leaves
     * that store locked and every later read waiting on it.
     */
    @After
    fun end() {
        until("the last read to finish") { finished() }
        server.stop()
    }

    /** Whether the last listing read has reached `saved/list`, which it asks after recording the visit. */
    private fun finished(): Boolean {
        val paths = server.asked.map { asked -> asked.path }
        val last = paths.lastIndexOf("-/listings/viewer/get")
        return last >= 0 && "-/saved/list" in paths.subList(last + 1, paths.size)
    }

    private fun open(): ListingDetailViewModel {
        val session = SessionManager(context)
        runBlocking { session.setBoundAccount("buyer") }
        val api = server.api()
        val model = ListingDetailViewModel(
            server.repository(context),
            SavedRepository(api, session),
            RecentlyViewedStore(context, session),
            ReportedStore(context, session),
            context,
            session,
        )
        model.load("l1")
        until("the listing") { model.state.value.listing != null && !model.state.value.isLoading }
        return model
    }

    /**
     * Wait for [model]'s auction to read closed, running the main looper the
     * waits between reads are counted on. By the wall clock rather than by
     * turns of the looper: each read waits on the network, which a loaded
     * machine slows while the looper's turns keep counting.
     */
    private fun closed(model: ListingDetailViewModel) {
        val deadline = System.currentTimeMillis() + 30_000
        while (model.state.value.listing?.auction?.status != AuctionStatus.ENDED_SOLD) {
            check(System.currentTimeMillis() < deadline) {
                val state = model.state.value
                "timed out waiting for the closed auction: ${reads.get()} reads, " +
                    "${state.listing?.auction?.status} loading=${state.isLoading} error=${state.error}"
            }
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    @Test
    fun `an auction still answered running past its close is asked again until it is closed`() {
        running = 3
        val model = open()
        assertEquals(AuctionStatus.ACTIVE, model.state.value.listing?.auction?.status)
        model.auctionDue("l1")
        closed(model)
        assertTrue(
            "THE POINT (#350): asked again while the answer lagged, not once: ${reads.get()}",
            reads.get() >= 4,
        )
    }

    @Test
    fun `a page opened on an auction past its close asks again by itself`() {
        running = 2
        val model = open()
        closed(model)
        assertEquals(3, reads.get())
    }

    @Test
    fun `an auction whose close moved on is not asked again`() {
        running = 100
        closes = 300
        val model = open()
        model.auctionDue("l1")
        settle(3_000)
        assertEquals("the load and the one read at its time", 2, reads.get())
        assertEquals(AuctionStatus.ACTIVE, model.state.value.listing?.auction?.status)
    }
}
