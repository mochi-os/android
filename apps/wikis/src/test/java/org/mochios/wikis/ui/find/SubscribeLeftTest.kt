// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.find

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.wikis.model.Recommendation
import org.mochios.wikis.ui.TestWiki
import org.mochios.wikis.ui.ok
import org.mochios.wikis.ui.settle
import org.mochios.wikis.ui.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A subscribe left while the server is asked: the repository mapped its
 * cancellation to an error, which the screen took for the subscribe failing,
 * so it said a failure and cleared the subscribe in flight once gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubscribeLeftTest {

    /** Counted down as the subscribe reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the subscribe's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    private val wiki = TestWiki { method, path ->
        when ("$method $path") {
            "POST /wikis/-/subscribe" -> {
                reached.countDown()
                gate.await(5, TimeUnit.SECONDS)
                ok("""{"id": "w1", "fingerprint": "w1"}""")
            }
            else -> null
        }
    }

    @Before
    fun begin() {
        wiki.start()
    }

    @After
    fun end() {
        gate.countDown()
        wiki.stop()
    }

    /** Clears [model], as leaving its screen does: its scope is cancelled, with whatever it waits on. */
    private fun clear(model: ViewModel) {
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
    }

    @Test
    fun `a subscribe left while the server is asked says no failure`() {
        val model = FindWikisViewModel(wiki.repository)
        val events = wiki.collect(model.events)
        settle()
        model.subscribeRecommendation(Recommendation(id = "w1", name = "Wiki", fingerprint = "w1", server = ""))
        until { reached.count == 0L }
        clear(model)
        gate.countDown()
        settle()
        assertEquals("THE POINT: no failure said once left", emptyList<FindEvent>(), events.toList())
        assertEquals("nothing written over the subscribe in flight", "w1", model.uiState.value.pendingId)
    }
}
