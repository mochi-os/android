// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1000dp-h1000dp-mdpi")
class GameBoardFrameTest {

    @get:Rule
    val rule = createComposeRule()

    private var under by mutableStateOf(0.dp)

    private fun show(width: Dp, height: Dp, room: Dp = 0.dp) = rule.setContent {
        Box(Modifier.requiredSize(width, height).testTag("pane")) {
            GameBoardFrame(
                opponent = { Box(Modifier.fillMaxWidth().height(44.dp)) },
                viewer = { Box(Modifier.fillMaxWidth().height(44.dp)) },
                room = room,
                below = { if (under > 0.dp) Box(Modifier.fillMaxWidth().height(under).testTag("below")) },
            ) { Box(Modifier.fillMaxWidth().aspectRatio(1f).testTag("board")) }
        }
    }

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    @Test
    fun `on a tablet the board gives way to the buttons under it`() {
        show(680.dp, 700.dp)
        assertEquals(560f, bounds("board").width.value, 1f)
        under = 110.dp
        rule.waitForIdle()
        assertTrue(bounds("board").width < 560.dp)
        assertTrue(bounds("board").width > 400.dp)
        assertTrue(bounds("below").bottom <= bounds("pane").bottom)
    }

    @Test
    fun `on a phone the board keeps the width of the screen`() {
        show(360.dp, 500.dp)
        assertEquals(360f, bounds("board").width.value, 1f)
        under = 110.dp
        rule.waitForIdle()
        assertEquals(360f, bounds("board").width.value, 1f)
        assertEquals(110f, bounds("below").height.value, 1f)
    }

    @Test
    fun `a button that comes and goes does not resize the board`() {
        show(680.dp, 700.dp, room = 48.dp)
        val before = bounds("board").width
        assertTrue(before < 560.dp)
        under = 48.dp
        rule.waitForIdle()
        assertEquals(before.value, bounds("board").width.value, 1f)
        assertTrue(bounds("below").bottom <= bounds("pane").bottom)
    }
}
