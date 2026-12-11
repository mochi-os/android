// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.feeds.model.Feed
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The feed Feeds opens on is the one the user last picked in the drawer, until
 * they unsubscribe from it or delete it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FeedPickTest {

    private val context = RuntimeEnvironment.getApplication()

    private val feed = Feed(id = "1EntityId", fingerprint = "fp")

    @Before
    fun begin() {
        LastViewedStore.forget(context)
    }

    @Test
    fun `a feed picked in the drawer is the one Feeds opens on`() {
        pickFeed(context, "fp")
        assertEquals("fp", LastViewedStore.get(context, FEEDS_FEATURE))
        pickFeed(context, LastViewedStore.ALL)
        assertEquals(LastViewedStore.ALL, LastViewedStore.get(context, FEEDS_FEATURE))
    }

    @Test
    fun `leaving the picked feed forgets it, whichever of its names the screen was opened by`() {
        pickFeed(context, "fp")
        // THE POINT: a link may name the feed by its id, the drawer by its fingerprint.
        forgetFeed(context, "1EntityId", feed)
        assertNull(LastViewedStore.get(context, FEEDS_FEATURE))

        pickFeed(context, "1EntityId")
        forgetFeed(context, "fp", null)
        assertEquals("1EntityId", LastViewedStore.get(context, FEEDS_FEATURE))
        forgetFeed(context, "fp", feed)
        assertNull(LastViewedStore.get(context, FEEDS_FEATURE))
    }

    @Test
    fun `leaving another feed keeps the pick`() {
        pickFeed(context, "other")
        forgetFeed(context, "1EntityId", feed)
        assertEquals("other", LastViewedStore.get(context, FEEDS_FEATURE))
    }

    @Test
    fun `a feed is gone once the server has no such feed, or the user's feeds are read without it`() {
        assertEquals(true, feedMissing("fp", notFound = true, feeds = null))
        assertEquals(true, feedMissing("fp", notFound = false, feeds = listOf(Feed(id = "other", fingerprint = "op"))))
        assertEquals(true, feedMissing("fp", notFound = false, feeds = emptyList()))
    }

    @Test
    fun `a feed is not gone while the user's feeds are unread, or when they hold it by either name`() {
        assertEquals(false, feedMissing("fp", notFound = false, feeds = null))
        assertEquals(false, feedMissing("fp", notFound = false, feeds = listOf(feed)))
        assertEquals(false, feedMissing("1EntityId", notFound = false, feeds = listOf(feed)))
        assertEquals(false, feedMissing(LastViewedStore.ALL, notFound = true, feeds = emptyList()))
    }
}
