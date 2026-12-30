// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GameReplayTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `the replay opens on the last move, steps, and follows the move picked`() {
        lateinit var replay: GameReplay
        rule.setContent {
            replay = rememberGameReplay(4)
            Column {
                GameReplayControls(replay)
                GameMoveList(listOf("e4", "e5", "Nf3"), replay.index, onSelect = replay::show)
            }
        }
        rule.onNodeWithText("3 / 3").assertExists()
        rule.onNodeWithText("Nf3").assertIsSelected()
        rule.onNodeWithContentDescription("Next move").assertIsNotEnabled()

        rule.onNodeWithContentDescription("Previous move").performClick()
        rule.onNodeWithText("e5").assertIsSelected()
        rule.onNodeWithText("Nf3").assertIsNotSelected()

        rule.onNodeWithContentDescription("First move").performClick()
        rule.onNodeWithText("0 / 3").assertExists()
        rule.onNodeWithContentDescription("Previous move").assertIsNotEnabled()

        rule.onNodeWithText("e4").performClick()
        assertEquals(1, replay.index)
        rule.onNodeWithContentDescription("Last move").assertIsEnabled().performClick()
        assertTrue(replay.atEnd)
    }

    @Test
    fun `a new count goes back to the end`() {
        val count = mutableIntStateOf(0)
        lateinit var replay: GameReplay
        rule.setContent { replay = rememberGameReplay(count.intValue) }
        rule.waitForIdle()
        assertTrue("nothing to step through is the end", replay.atEnd)
        count.intValue = 3
        rule.waitForIdle()
        assertEquals(2, replay.index)
        replay.show(9)
        assertEquals("held to the range", 2, replay.index)
    }

    @Test
    fun `a live game's moves are listed and not picked`() {
        rule.setContent { GameMoveList(listOf("D4", "Pass"), current = 2) }
        rule.onNodeWithText("D4").assertHasNoClickAction()
        rule.onNodeWithText("Pass").assertIsSelected()
    }

    @Test
    fun `in a low pane the move list leaves room and still shows the last move`() {
        val moves = (1..12).map { "m$it" }
        rule.setContent {
            Column(Modifier.requiredHeight(300.dp)) {
                GameMoveList(moves, moves.size, onSelect = {})
                Box(Modifier.weight(1f).fillMaxWidth().testTag("chat"))
            }
        }
        rule.onNodeWithText("m12").assertIsDisplayed()
        assertTrue(rule.onNodeWithTag("chat").getUnclippedBoundsInRoot().height >= 175.dp)
        val row = rule.onNodeWithText("m12").getUnclippedBoundsInRoot()
        val chat = rule.onNodeWithTag("chat").getUnclippedBoundsInRoot()
        assertTrue(row.bottom <= chat.top)
    }
}
