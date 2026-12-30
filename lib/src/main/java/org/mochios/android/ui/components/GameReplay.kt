// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LastPage
import androidx.compose.material.icons.automirrored.filled.NavigateBefore
import androidx.compose.material.icons.automirrored.filled.NavigateNext
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.ui.theme.LocalSpacing
import org.mochios.android.ui.theme.spaced

/**
 * Which position of an ended game is showing, counted in moves from 0, the
 * start, to [last]. [last] is -1 when there is nothing to step through.
 */
@Stable
class GameReplay internal constructor(val last: Int, private val state: MutableIntState) {
    val index: Int get() = state.intValue
    val atStart: Boolean get() = index <= 0
    val atEnd: Boolean get() = index >= last

    /** Show the position after [move] moves, held to the range. */
    fun show(move: Int) {
        state.intValue = move.coerceIn(0, last.coerceAtLeast(0))
    }
}

/**
 * The replay of a game of [count] positions, the start included. It opens on
 * the last, and goes back there when the count changes, which is a different
 * game or a new record.
 */
@Composable
fun rememberGameReplay(count: Int): GameReplay {
    val state = rememberSaveable(count) { mutableIntStateOf((count - 1).coerceAtLeast(0)) }
    return remember(count, state) { GameReplay(count - 1, state) }
}

/** The replay's four steps around where it stands; nothing for a game with no moves. */
@Composable
fun GameReplayControls(replay: GameReplay, modifier: Modifier = Modifier) {
    if (replay.last < 1) return
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The set has a mirrored icon for the last move only: the first is its reflection.
        Step(
            icon = Icons.AutoMirrored.Filled.LastPage,
            label = stringResource(R.string.game_move_first),
            enabled = !replay.atStart,
            reflected = true,
            onClick = { replay.show(0) },
        )
        Step(
            icon = Icons.AutoMirrored.Filled.NavigateBefore,
            label = stringResource(R.string.game_move_previous),
            enabled = !replay.atStart,
            onClick = { replay.show(replay.index - 1) },
        )
        Text(
            text = "${replay.index} / ${replay.last}",
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier
                .widthIn(min = 72.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        Step(
            icon = Icons.AutoMirrored.Filled.NavigateNext,
            label = stringResource(R.string.game_move_next),
            enabled = !replay.atEnd,
            onClick = { replay.show(replay.index + 1) },
        )
        Step(
            icon = Icons.AutoMirrored.Filled.LastPage,
            label = stringResource(R.string.game_move_last),
            enabled = !replay.atEnd,
            onClick = { replay.show(replay.last) },
        )
    }
}

@Composable
private fun Step(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    reflected: Boolean = false,
    onClick: () -> Unit,
) {
    MochiIconButton(onClick = onClick, enabled = enabled) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = if (reflected) Modifier.scale(scaleX = -1f, scaleY = 1f) else Modifier,
        )
    }
}

/**
 * A game's moves over its chat, numbered in pairs, about five rows scrolled to
 * the one that led to the position showing, fewer on a phone on its side.
 * Nothing while there are none, nor while the keyboard is up, when the chat
 * needs the room.
 *
 * @param moves every move in order, as the app writes it.
 * @param current the position showing, counted in moves.
 * @param onSelect shows the position after a move; null makes the list read-only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameMoveList(
    moves: List<String>,
    current: Int,
    modifier: Modifier = Modifier,
    onSelect: ((Int) -> Unit)? = null,
) {
    if (moves.isEmpty() || WindowInsets.isImeVisible) return
    val row = if (onSelect != null) 40.dp else 28.dp
    val marked = (current - 1).coerceAtLeast(0) / 2
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (marked - 2).coerceAtLeast(0))
    LaunchedEffect(marked, moves.size) {
        // The list is first laid out after its first effects.
        withFrameNanos { }
        val shown = list.layoutInfo.visibleItemsInfo
        val first = shown.firstOrNull { item -> item.offset >= 0 }?.index
        val last = shown.lastOrNull { item -> item.offset + item.size <= list.layoutInfo.viewportEndOffset }?.index
        if (first != null && last != null && marked !in first..last) {
            list.animateScrollToItem((marked - (last - first) / 2).coerceAtLeast(0))
        }
    }
    LazyColumn(
        state = list,
        modifier = modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val rows = (row * 5).roundToPx()
                val most = if (constraints.hasBoundedHeight) minOf(rows, constraints.maxHeight * 2 / 5) else rows
                val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = most))
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            },
        contentPadding = spaced(PaddingValues(horizontal = 12.dp, vertical = 4.dp)),
    ) {
        items(count = (moves.size + 1) / 2) { pair ->
            Row(
                modifier = Modifier.heightIn(min = row),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(LocalSpacing.current.gap(4.dp)),
            ) {
                Text(
                    text = "${pair + 1}.",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.widthIn(min = 36.dp),
                )
                for (index in pair * 2..pair * 2 + 1) {
                    val move = moves.getOrNull(index)
                    if (move == null) {
                        Spacer(modifier = Modifier.weight(1f))
                    } else {
                        Move(
                            text = move,
                            marked = index + 1 == current,
                            onClick = onSelect?.let { select -> { select(index + 1) } },
                        )
                    }
                }
            }
        }
    }
    HorizontalDivider()
}

@Composable
private fun RowScope.Move(text: String, marked: Boolean, onClick: (() -> Unit)?) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(if (marked) scheme.primary.copy(alpha = 0.1f) else scheme.surface.copy(alpha = 0f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .heightIn(min = if (onClick != null) 40.dp else 24.dp)
            .semantics(mergeDescendants = true) { selected = marked }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = text,
            // Notation reads left to right in every language: "Nf3+", "D4".
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (marked) FontWeight.SemiBold else FontWeight.Normal,
                textDirection = TextDirection.Ltr,
            ),
            color = if (marked) scheme.primary else scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
