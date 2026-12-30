// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.mochios.android.ui.components.DrawerItem
import org.mochios.chess.R
import org.mochios.chess.model.playerAvatarUrl

/**
 * Drawer for the chess app: active and completed games, each newest
 * `updated` first.
 */
@Composable
fun chessDrawerItems(
    activeGames: List<ChessSidebarGame>,
    completedGames: List<ChessSidebarGame>,
): List<DrawerItem> {
    val activeLabel = stringResource(R.string.chess_sidebar_active)
    val completedLabel = stringResource(R.string.chess_sidebar_completed)
    val waiting = stringResource(R.string.chess_status_your_move)
    return buildList {
        for (game in activeGames) add(game.toDrawerItem(activeLabel, waiting))
        for (game in completedGames) add(game.toDrawerItem(completedLabel, waiting))
    }
}

private fun ChessSidebarGame.toDrawerItem(section: String, waitingLabel: String) = DrawerItem(
    id = id,
    title = opponentName,
    // Blank opponent id means no avatar asset path; the row still gets a
    // seeded initials circle from the drawer's seed-without-icon branch.
    avatarUrl = if (opponentId.isNotBlank()) playerAvatarUrl(id, opponentId) else null,
    seed = opponentId,
    section = section,
    waiting = waitingLabel.takeIf { waiting },
)

/**
 * Flat sidebar row; [id] is the game's row id, and is the route segment.
 * [waiting] marks a game whose next move is the user's.
 */
data class ChessSidebarGame(
    val id: String,
    val opponentId: String,
    val opponentName: String,
    val waiting: Boolean = false,
)
