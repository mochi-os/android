// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.ui.detail

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.DrawerItem
import org.mochios.go.model.Game
import org.mochios.go.ui.components.goDrawerItems
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A game being scored is live: listed with the active games, offered nothing
 * destructive, and the player who has accepted can resume play.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScoringMenuTest {

    @get:Rule
    val rule = createComposeRule()

    private fun actions(game: Game, isMyTurn: Boolean = false) {
        rule.setContent {
            GoActions(
                game = game,
                myIdentity = "a1",
                isMyTurn = isMyTurn,
                passing = false,
                resuming = false,
                rematching = false,
                onPass = {},
                onResume = {},
                onRematch = {},
                onDelete = {},
            )
        }
    }

    private val scoring = Game(id = "g1", identity = "a1", opponent = "b1", status = "scoring")

    private fun assertOnly(vararg shown: String) {
        for (label in listOf("Pass", "Resume play", "Rematch", "Delete game")) {
            val node = rule.onNodeWithText(label)
            if (label in shown) node.assertExists() else node.assertDoesNotExist()
        }
    }

    @Test
    fun `the player who accepted the count can resume play, and nothing else`() {
        actions(scoring.copy(scoring = "a1"))
        assertOnly("Resume play")
    }

    @Test
    fun `the player still deciding answers in the banner alone`() {
        actions(scoring.copy(scoring = "b1"))
        assertOnly()
    }

    @Test
    fun `a finished game offers a rematch and its deletion`() {
        actions(scoring.copy(status = "finished"))
        assertOnly("Rematch", "Delete game")
    }

    @Test
    fun `only the player to move can pass`() {
        actions(scoring.copy(status = "active"), isMyTurn = true)
        assertOnly("Pass")
    }

    @Test
    fun `the drawer marks the games waiting on the user's move`() {
        val fen = "${List(9) { "........." }.joinToString("/")} b 0 0 - 0"
        val live = scoring.copy(status = "active", black = "a1", fen = fen)
        var items: List<DrawerItem> = emptyList()
        rule.setContent {
            items = goDrawerItems(listOf(live, live.copy(id = "g2", black = "b1"), live.copy(id = "g3", status = "scoring")), "a1")
        }
        rule.waitForIdle()
        assertEquals(listOf("Your move", null, null), items.map { item -> item.waiting })
    }

    @Test
    fun `the drawer lists a game being scored with the active games`() {
        var items: List<DrawerItem> = emptyList()
        rule.setContent {
            items = goDrawerItems(listOf(scoring, scoring.copy(id = "g2", status = "finished")), "a1")
        }
        rule.waitForIdle()
        assertEquals(listOf("Active games", "Completed"), items.map { item -> item.section })
    }
}
