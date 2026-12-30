// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.go.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import org.mochios.android.ui.components.DrawerItem
import org.mochios.go.R
import org.mochios.go.model.Game
import org.mochios.go.model.playerAvatarUrl

/**
 * Drawer rows for the Go app: one per game, live games first, each headed by
 * its section. A game being scored is live: it waits on its players' answer.
 * [myIdentity] resolves the opponent, since `opponent_name` names the invitee
 * on both peers.
 */
@Composable
fun goDrawerItems(games: List<Game>, myIdentity: String): List<DrawerItem> {
    val activeLabel = stringResource(R.string.go_sidebar_active)
    val completedLabel = stringResource(R.string.go_sidebar_completed)
    val waiting = stringResource(R.string.go_status_your_move)
    val active = games.filter { game -> game.isLive }
    val completed = games.filterNot { game -> game.isLive }
    return buildList {
        for (game in active) add(game.toDrawerItem(myIdentity, activeLabel, waiting))
        for (game in completed) add(game.toDrawerItem(myIdentity, completedLabel, waiting))
    }
}

private fun Game.toDrawerItem(myIdentity: String, section: String, waitingLabel: String): DrawerItem {
    val opponentId = opponentId(myIdentity)
    return DrawerItem(
        id = id,
        title = "${opponentName(myIdentity)} ($boardSize×$boardSize)",
        // Blank opponent id means no avatar asset path; the row still gets a
        // seeded initials circle from the drawer's seed-without-icon branch.
        avatarUrl = if (opponentId.isNotBlank()) {
            playerAvatarUrl(id, opponentId)
        } else {
            null
        },
        seed = opponentId,
        section = section,
        // Until the identity is known no game is anyone's to move in.
        waiting = waitingLabel.takeIf { myIdentity.isNotEmpty() && isTurnOf(myIdentity) },
    )
}
