// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.ui.theme.LocalSpacing
import org.mochios.android.ui.theme.spaced

/**
 * The statistics of chess, go and words: totals over the finished games and a
 * card for each opponent, which opens the games against them. Read again each
 * time the screen comes back into view.
 *
 * @param icon the app's icon, for a player with no finished games.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameStatsScreen(
    results: GameResults,
    icon: Painter,
    onBack: () -> Unit,
    onOpenGame: (String) -> Unit,
) {
    val state by results.state.collectAsState()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val opponent = state.stats?.opponents?.firstOrNull { row -> row.id == chosen }
    WhileStarted { results.load() }
    BackHandler(enabled = opponent != null) { chosen = null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = opponent?.name ?: stringResource(R.string.game_stats_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    MochiIconButton(onClick = { if (opponent != null) chosen = null else onBack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        val stats = state.stats
        PullToRefreshBox(
            isRefreshing = state.isLoading && stats != null,
            onRefresh = results::load,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when {
                stats == null && state.error != null -> state.error?.let { error ->
                    ErrorState(error = error, onRetry = results::load)
                }
                stats == null -> Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                opponent != null -> Games(stats.against(opponent.id), state.identity, onOpenGame)
                else -> Totals(stats, icon, onChoose = { id -> chosen = id })
            }
        }
    }
}

/** The totals and the opponents, or the empty state for a player with no finished games. */
@Composable
private fun Totals(stats: GameStats, icon: Painter, onChoose: (String) -> Unit) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = spaced(PaddingValues(16.dp)),
        verticalArrangement = Arrangement.spacedBy(LocalSpacing.current.gap(12.dp)),
    ) {
        if (stats.tally.played == 0) {
            item {
                Box(modifier = Modifier.fillParentMaxSize()) {
                    EmptyState(icon = icon, title = stringResource(R.string.game_stats_empty))
                }
            }
            return@LazyColumn
        }
        item { TotalCards(stats.tally) }
        items(stats.opponents, key = { row -> row.id }) { row ->
            MochiCard(onClick = { onChoose(row.id) }, modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(LocalSpacing.current.card(16.dp, 12.dp)),
                    verticalArrangement = Arrangement.spacedBy(LocalSpacing.current.gap(4.dp)),
                ) {
                    Text(
                        text = row.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TallyLine(row.tally)
                }
            }
        }
    }
}

/** A tally's four figures under their labels. */
@Composable
private fun figures(tally: GameTally): List<Pair<String, String>> {
    val format = LocalFormat.current
    return listOf(
        stringResource(R.string.game_stats_played) to format.formatNumber(tally.played),
        stringResource(R.string.game_stats_won) to format.formatNumber(tally.won),
        stringResource(R.string.game_stats_lost) to format.formatNumber(tally.lost),
        stringResource(R.string.game_stats_drawn) to format.formatNumber(tally.drawn),
    )
}

@Composable
private fun TotalCards(tally: GameTally) {
    val gap = LocalSpacing.current.gap(12.dp)
    BoxWithConstraints {
        val across = if (maxWidth >= 600.dp) 4 else 2
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            for (line in figures(tally).chunked(across)) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for ((label, value) in line) {
                        MochiCard(modifier = Modifier.weight(1f)) {
                            Column(modifier = Modifier.padding(LocalSpacing.current.card(16.dp, 12.dp))) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = value,
                                    style = MaterialTheme.typography.headlineSmall.copy(
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** An opponent's figures in a line that wraps, since the labels' length varies by language. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TallyLine(tally: GameTally) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(LocalSpacing.current.gap(16.dp))) {
        for ((label, value) in figures(tally)) {
            Row(horizontalArrangement = Arrangement.spacedBy(LocalSpacing.current.gap(4.dp))) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }
}

/** The finished games against one opponent; a deleted one has nothing to open. */
@Composable
private fun Games(games: List<GameResult>, me: String, onOpenGame: (String) -> Unit) {
    val format = LocalFormat.current
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        items(games, key = { game -> game.id }) { game ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (game.deleted) Modifier else Modifier.clickable { onOpenGame(game.id) })
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = format.formatDate(game.ended),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (game.deleted) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(
                        when (gameOutcome(game, me)) {
                            GameOutcome.WON -> R.string.game_stats_won
                            GameOutcome.LOST -> R.string.game_stats_lost
                            GameOutcome.DRAWN -> R.string.game_stats_drawn
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()
        }
    }
}
