// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.ui.detail.board

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.go.engine.GoGame
import org.mochios.go.engine.Stone
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A stone cannot be taken back, so a tap shows it and a second on the same point plays it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TwoTapTest {

    @get:Rule
    val rule = createComposeRule()

    private val placed = mutableListOf<Pair<Int, Int>>()

    /** White at (4,4), Black to play. */
    private val first = GoGame(9).pass().place(4, 4)
    private val fen = mutableStateOf(first.board)

    private fun show() = rule.setContent {
        GoBoard(
            fen = fen.value,
            previousFen = null,
            boardSize = 9,
            myColor = Stone.BLACK,
            isMyTurn = true,
            gameStatus = "active",
            onPlace = { row, col -> placed += row to col },
            lastMove = null,
            modifier = Modifier.size(300.dp),
        )
    }

    private fun board() = rule.onNodeWithContentDescription("9×9", substring = true)

    private fun tap(row: Int, col: Int) {
        board().performTouchInput {
            val cell = width / (8 + 2.2f)
            click(Offset((1.1f + col) * cell, (1.1f + row) * cell))
        }
        rule.waitForIdle()
    }

    private fun shown(): String? =
        board().fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

    @Test
    fun `the first tap shows the stone and the second plays it`() {
        show()
        tap(6, 3)
        assertEquals(emptyList<Pair<Int, Int>>(), placed)
        assertEquals("Stone shown at D3, tap again to place", shown())
        tap(6, 3)
        assertEquals(listOf(6 to 3), placed)
        assertNull(shown())
    }

    @Test
    fun `a tap elsewhere moves the stone, and one on a stone takes it away`() {
        show()
        tap(6, 3)
        tap(2, 2)
        assertEquals("Stone shown at C7, tap again to place", shown())
        tap(4, 4)
        assertNull(shown())
        assertEquals(emptyList<Pair<Int, Int>>(), placed)
    }

    @Test
    fun `a stone shown on an earlier position is forgotten`() {
        show()
        tap(6, 3)
        fen.value = first.place(0, 0).place(0, 1).board
        rule.waitForIdle()
        assertNull(shown())
        tap(6, 3)
        assertEquals(emptyList<Pair<Int, Int>>(), placed)
    }
}
