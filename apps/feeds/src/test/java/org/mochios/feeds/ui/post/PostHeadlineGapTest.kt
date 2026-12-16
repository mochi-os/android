// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.feeds.model.Permissions
import org.mochios.feeds.model.Post
import org.mochios.feeds.model.PostData
import org.mochios.feeds.model.PostPerson
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The post screen's headline names no author: a post from a person on another
 * network with no boost and no badge draws no headline, and leaves no gap where
 * one would be.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostHeadlineGapTest {

    @get:Rule
    val rule = createComposeRule()

    private val plain = Post(id = "p1", feed = "f1", warning = "Spoilers")

    /** Where the warning starts on the screen for each post in turn. */
    private fun tops(vararg posts: Post): List<Dp> {
        var shown by mutableStateOf(posts.first())
        rule.setContent {
            PostContent(
                post = shown,
                tags = emptyList(),
                permissions = Permissions(),
                feedId = "f1",
                onReact = {},
                onAddTag = {},
                onAdjustInterest = { _, _ -> },
            )
        }
        return posts.map { post ->
            shown = post
            rule.waitForIdle()
            rule.onNodeWithText("Spoilers").getUnclippedBoundsInRoot().top
        }
    }

    @Test
    fun `a post from another network's person with no boost or badge leaves no gap`() {
        val person = PostPerson(name = "Ann", address = "ann@example.org")
        val (bare, authored) = tops(plain, plain.copy(data = PostData(person = person)))
        assertEquals("THE POINT: the person adds no space above the warning", bare, authored)
    }

    @Test
    fun `a boosted post draws its headline above the warning`() {
        val booster = PostPerson(name = "Bea")
        val (bare, boosted) = tops(plain, plain.copy(data = PostData(boost = booster)))
        assertTrue("CONTROL: a boost's headline moves the warning down ($bare, $boosted)", boosted > bare)
        rule.onNodeWithText("Boosted by Bea").assertExists()
    }
}
