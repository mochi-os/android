// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The item a list app opens on: kept until the user picks another, and
 * forgotten once it has gone from the user's items, under whichever of its
 * names it was kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LastViewedStoreTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun begin() {
        AppContext.set(context)
        LastViewedStore.forget(context)
    }

    @Test
    fun `a router with nothing kept opens what the app opens on by default`() {
        assertEquals(LastViewedStore.ALL, LastViewedStore.restore(context, "forums"))
        assertEquals("", LastViewedStore.restore(context, "forums", none = ""))
        LastViewedStore.set(context, "forums", "f1")
        assertEquals("f1", LastViewedStore.restore(context, "forums", none = ""))
        assertTrue(LastViewedStore.reopened("forums", "f1"))
    }

    @Test
    fun `an item is forgotten under whichever of its names it was kept`() {
        LastViewedStore.set(context, "forums", "fp")
        LastViewedStore.drop(context, "forums", listOf("opened", null, "", "id", "fp"))
        assertNull(LastViewedStore.get(context, "forums"))
        LastViewedStore.set(context, "forums", "other")
        LastViewedStore.drop(context, "forums", listOf("opened", "id", "fp"))
        assertEquals("another item's is kept", "other", LastViewedStore.get(context, "forums"))
    }

    @Test
    fun `an item is gone once the server has no such item, or the user's items are read without it`() {
        assertTrue(LastViewedStore.gone("fp", notFound = true, held = null))
        assertTrue(LastViewedStore.gone("fp", notFound = false, held = listOf("other")))
        assertTrue(LastViewedStore.gone("fp", notFound = false, held = emptyList()))
    }

    @Test
    fun `an item is not gone while the user's items are unread, or when they hold it`() {
        assertFalse(LastViewedStore.gone("fp", notFound = false, held = null))
        assertFalse(LastViewedStore.gone("fp", notFound = false, held = listOf("id", "fp")))
        assertFalse(LastViewedStore.gone(LastViewedStore.ALL, notFound = true, held = emptyList()))
        assertFalse(LastViewedStore.gone("", notFound = true, held = emptyList()))
    }

    @Test
    fun `a reopened item that has gone is forgotten and gives way to every item`() {
        LastViewedStore.set(context, "projects", "fp")
        LastViewedStore.restore(context, "projects")
        var all = 0
        var missing by mutableStateOf(false)
        rule.setContent {
            ForgetGone(feature = "projects", id = "fp", missing = missing, onAll = { all += 1 })
        }
        rule.waitForIdle()
        assertEquals("fp", LastViewedStore.get(context, "projects"))
        missing = true
        rule.waitForIdle()
        assertNull("THE POINT: no launch lands on it again", LastViewedStore.get(context, "projects"))
        assertEquals(1, all)
    }

    @Test
    fun `a linked item that has gone is forgotten, and the screen stays`() {
        LastViewedStore.set(context, "crm", "id")
        var all = 0
        rule.setContent {
            ForgetGone(feature = "crm", id = "fp", missing = true, names = { listOf("id", "fp") }, onAll = { all += 1 })
        }
        rule.waitForIdle()
        assertNull("kept under its id, opened by its fingerprint", LastViewedStore.get(context, "crm"))
        assertEquals(0, all)
    }

    @Test
    fun `an item deleted while on screen is forgotten, and keeps saying so`() {
        LastViewedStore.set(context, "forums", "fp")
        LastViewedStore.restore(context, "forums")
        var all = 0
        rule.setContent {
            ForgetGone(feature = "forums", id = "fp", missing = true, deleted = true, onAll = { all += 1 })
        }
        rule.waitForIdle()
        assertNull(LastViewedStore.get(context, "forums"))
        assertEquals(0, all)
    }

    @Test
    fun `an item still the user's is kept`() {
        LastViewedStore.set(context, "forums", "fp")
        LastViewedStore.restore(context, "forums")
        var all = 0
        rule.setContent {
            ForgetGone(feature = "forums", id = "fp", missing = false, onAll = { all += 1 })
        }
        rule.waitForIdle()
        assertEquals("fp", LastViewedStore.get(context, "forums"))
        assertEquals(0, all)
    }
}
