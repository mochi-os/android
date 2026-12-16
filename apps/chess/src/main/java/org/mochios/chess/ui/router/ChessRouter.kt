// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chess.ui.router

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import org.mochios.android.ui.components.LastViewedStore

/**
 * Start destination: routes to the game last opened, or to the no-selection
 * sentinel when none is recorded; the spinner masks the one-frame handoff.
 * [onResolve] answers whether it opened it: a link opened over the router as
 * the app started is what opens instead.
 */
@Composable
fun ChessRouter(onResolve: (gameId: String) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        // Marked as reopened, so a game deleted elsewhere gives way to the
        // empty pane instead of an error at every launch; a linked game is
        // not.
        LastViewedStore.reopen(context, CHESS_FEATURE, open = onResolve)
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/** [LastViewedStore] key for the chess module. */
const val CHESS_FEATURE = "chess"
