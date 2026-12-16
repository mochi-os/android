// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.router

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.LastViewedStore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The router marks the forum it opens as reopened, so its screen gives way to
 * the drawer should it be gone; a link opened over the router as the app
 * started is not that forum's reopening, and a missing linked forum says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForumsRouterTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun begin() {
        LastViewedStore.forget(context)
        LastViewedStore.set(context, FORUMS_FEATURE, "f1")
    }

    /** Whether the router left the forum kept marked reopened, once its navigation answered [opened]. */
    private fun reopened(opened: Boolean): Boolean {
        val resolved = mutableListOf<String>()
        rule.setContent { ForumsRouter(onResolve = { forum -> resolved += forum; opened }) }
        rule.waitForIdle()
        assertEquals(listOf("f1"), resolved)
        return LastViewedStore.reopened(FORUMS_FEATURE, "f1")
    }

    @Test
    fun `a forum kept is not marked reopened when a link opened in the router's place`() {
        assertFalse("THE POINT: the mark is consumed", reopened(opened = false))
    }

    @Test
    fun `a forum the router opened is marked reopened`() {
        assertTrue("CONTROL", reopened(opened = true))
    }
}
