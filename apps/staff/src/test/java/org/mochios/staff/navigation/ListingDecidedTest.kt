// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.navigation

import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.staff.ui.moderation.ModerationLogViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A decision taken on the listing view reaches the list below it, which reads
 * itself again (no staff event tells of a moderator's own decision); and the
 * view opens the listing's moderation log with the listing's title, for the
 * chip that names it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ListingDecidedTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `a decision told to the list below reads it again, once for each decision`() {
        val handle = SavedStateHandle()
        var reads = 0
        rule.setContent { ListingDecidedEffect(handle) { reads++ } }
        rule.waitForIdle()
        assertEquals(0, reads)

        tellListingDecided(handle, "l1")
        rule.waitForIdle()
        assertEquals(1, reads)
        assertNull("told once, so a return to the list does not read it again", handle.get<String>(LISTING_DECIDED))

        // The same listing decided again (a removal after an approval).
        tellListingDecided(handle, "l1")
        rule.waitForIdle()
        assertEquals(2, reads)
    }

    @Test
    fun `the moderation log is opened with the listing's title`() {
        val route = Uri.parse("app://x/" + StaffApp.moderation("l 1", "Tea & pot?"))
        assertEquals("l 1", route.getQueryParameter(ModerationLogViewModel.KEY_LISTING))
        assertEquals("Tea & pot?", route.getQueryParameter(ModerationLogViewModel.KEY_TITLE))
    }
}
