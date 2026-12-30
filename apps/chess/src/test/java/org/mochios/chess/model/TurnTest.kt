// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnTest {

    private val game = Game(id = "g", identity = "a", opponent = "b", white = "b", fen = "8/8/8/8/8/8/8/K1k5 w - - 0 1")

    @Test
    fun `a live game waits on the side to move`() {
        assertTrue(game.isTurnOf("b"))
        assertFalse(game.isTurnOf("a"))
        assertTrue(game.copy(fen = "8/8/8/8/8/8/8/K1k5 b - - 0 1").isTurnOf("a"))
    }

    @Test
    fun `an ended game waits on nobody`() {
        assertFalse(game.copy(status = "resigned").isTurnOf("b"))
        assertFalse(game.copy(fen = "").isTurnOf("b"))
    }
}
