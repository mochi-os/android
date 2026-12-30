// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameClockTest {

    private fun moves(vararg times: Pair<String, Long>) =
        times.map { (member, created) -> GameMoveStamp(member, created) }

    @Test
    fun `each gap is the time of the player who then moved`() {
        val times = gameTimes(moves("a" to 110, "b" to 140, "a" to 145), start = 100, toMove = "b", live = false)
        assertEquals(mapOf("a" to 15L, "b" to 30L), times.used)
        assertNull(times.running)
    }

    @Test
    fun `a live game's wait runs on for the player to move`() {
        val times = gameTimes(moves("a" to 110), start = 100, toMove = "b", live = true)
        assertEquals("b", times.running)
        assertEquals(25L, times.at("b", 135))
        assertEquals("the other player's time stands", 10L, times.at("a", 135))
        assertEquals("a clock behind the last move", 0L, times.at("b", 90))
    }

    @Test
    fun `a game that stopped between moves counts the wait up to its end`() {
        val times = gameTimes(moves("a" to 110), start = 100, toMove = "b", live = false, ended = 170)
        assertEquals(60L, times.at("b", 1_000))
    }

    @Test
    fun `a move stamped before the last one adds nothing and takes nothing back`() {
        val times = gameTimes(moves("a" to 130, "b" to 120, "a" to 150), start = 100, toMove = "b", live = false)
        assertEquals(mapOf("a" to 50L, "b" to 0L), times.used)
    }

    @Test
    fun `only a resignation or an agreed draw ends a game between moves`() {
        assertEquals(9L, endedBetweenMoves("resigned", 9, agreed = false))
        assertEquals(9L, endedBetweenMoves("draw", 9, agreed = true))
        assertNull(endedBetweenMoves("draw", 9, agreed = false))
        assertNull(endedBetweenMoves("checkmate", 9, agreed = true))
    }

    @Test
    fun `times are written as a clock's`() {
        assertEquals("0:42", formatTimeUsed(42))
        assertEquals("12:05", formatTimeUsed(725))
        assertEquals("1:02:05", formatTimeUsed(3725))
        assertEquals("0:00", formatTimeUsed(-5))
    }
}
