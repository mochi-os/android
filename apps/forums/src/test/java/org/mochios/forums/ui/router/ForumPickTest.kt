// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.forums.model.Forum
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The forum Forums opens on is the one last picked in the drawer: leaving or
 * deleting it forgets it, and so does finding it gone from the user's forums.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForumPickTest {

    private val context = RuntimeEnvironment.getApplication()
    private val forum = Forum(id = "1EntityId", fingerprint = "fp")

    @Before
    fun begin() {
        LastViewedStore.forget(context)
    }

    @Test
    fun `a router with no forum picked opens the drawer, not All forums`() {
        assertEquals("", LastViewedStore.restore(context, FORUMS_FEATURE, none = ""))
    }

    @Test
    fun `leaving the picked forum forgets it, whichever of its names was picked`() {
        LastViewedStore.set(context, FORUMS_FEATURE, "fp")
        forgetForum(context, "1EntityId", forum)
        assertNull(LastViewedStore.get(context, FORUMS_FEATURE))
        LastViewedStore.set(context, FORUMS_FEATURE, "1EntityId")
        forgetForum(context, "fp", forum)
        assertNull(LastViewedStore.get(context, FORUMS_FEATURE))
    }

    @Test
    fun `leaving another forum keeps the pick`() {
        LastViewedStore.set(context, FORUMS_FEATURE, "other")
        forgetForum(context, "fp", forum)
        assertEquals("other", LastViewedStore.get(context, FORUMS_FEATURE))
    }

    @Test
    fun `a forum is gone once the server has no such forum, or the user's forums are read without it`() {
        assertTrue(forumMissing("fp", notFound = true, forums = null))
        assertTrue(forumMissing("fp", notFound = false, forums = listOf(Forum(id = "other", fingerprint = "op"))))
    }

    @Test
    fun `a forum is not gone while the user's forums are unread, or when they hold it by either name`() {
        assertFalse(forumMissing("fp", notFound = false, forums = null))
        assertFalse(forumMissing("fp", notFound = false, forums = listOf(forum)))
        assertFalse(forumMissing("1EntityId", notFound = false, forums = listOf(forum)))
        assertFalse(forumMissing(LastViewedStore.ALL, notFound = true, forums = emptyList()))
    }
}
