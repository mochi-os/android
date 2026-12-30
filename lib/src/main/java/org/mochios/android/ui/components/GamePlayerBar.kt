// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.api.OwnedAddress
import org.mochios.android.ui.theme.LocalSpacing

/**
 * One player of a chess or go game, beside the board: avatar, name and stone,
 * then on a second line what they have taken, and the time they have used.
 *
 * @param player their entity id, whose time is read from [times].
 * @param name the name shown: the app's word for the viewer on their own row.
 * @param initials the name an avatar with no picture takes its letters from.
 * @param label the colour's name, written where there is room and otherwise
 *     only read out.
 * @param lead how far ahead in material, shown as "+3"; nothing at zero or less.
 * @param times null until every move has been read, since a part would undercount.
 * @param captures what they have taken; null while there is nothing.
 */
@Composable
fun GamePlayerBar(
    player: String,
    name: String,
    colour: StoneColor,
    label: String,
    avatarUrl: OwnedAddress?,
    modifier: Modifier = Modifier,
    initials: String = name,
    lead: Int = 0,
    times: GameTimes? = null,
    captures: (@Composable () -> Unit)? = null,
) {
    val spacing = LocalSpacing.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val wide = maxWidth >= 420.dp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = PLAYER_ROW),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.gap(8.dp)),
        ) {
            EntityAvatar(name = initials, src = avatarUrl, seed = player, size = 32.dp)
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(spacing.gap(6.dp)),
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(modifier = if (wide) Modifier else Modifier.semantics { contentDescription = label }) {
                        GameHeaderStoneDot(colour)
                    }
                    if (wide) {
                        Text(text = label, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1)
                    }
                }
                if (captures != null || lead > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(spacing.gap(6.dp)),
                    ) {
                        captures?.invoke()
                        if (lead > 0) {
                            Text(
                                text = "+$lead",
                                // The sign stays before the figure in a right-to-left language.
                                style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Ltr),
                                color = muted,
                            )
                        }
                    }
                }
            }
            if (times != null) PlayerClock(times, player)
        }
    }
}

/** The time [player] has used, filled while it is running. */
@Composable
private fun PlayerClock(times: GameTimes, player: String) {
    val running = times.running == player
    val now = rememberNow(running)
    val time = formatTimeUsed(times.at(player, now))
    val label = stringResource(R.string.game_time_used)
    val scheme = MaterialTheme.colorScheme
    Text(
        text = time,
        style = MaterialTheme.typography.labelLarge.copy(
            fontWeight = FontWeight.SemiBold,
            fontFeatureSettings = "tnum",
        ),
        color = if (running) scheme.onPrimary else scheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (running) scheme.primary else scheme.surfaceVariant)
            .semantics { contentDescription = "$label $time" }
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/**
 * A chess or go board between its two players' rows, as wide as the pane
 * allows up to [BOARD_WIDTH]. Where the pane is too short it gives way to the
 * rows and to what is [below], but for the latter no further than
 * [BOARD_PHONE]; what still does not fit scrolls. [room] is the least height
 * kept for [below], so that the board holds its size while a button there comes
 * and goes.
 */
@Composable
fun GameBoardFrame(
    opponent: @Composable () -> Unit,
    viewer: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    room: Dp = 0.dp,
    below: @Composable () -> Unit = {},
    board: @Composable () -> Unit,
) {
    val space = LocalSpacing.current.gap(8.dp)
    BoxWithConstraints(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val height = maxHeight
        val scroll = rememberScrollState()
        Layout(
            contents = listOf(
                opponent,
                board,
                viewer,
                {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(space),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) { below() }
                },
            ),
            // With nothing to scroll the drag stays with what is on the board.
            modifier = Modifier
                .verticalScroll(scroll, enabled = scroll.maxValue > 0)
                .widthIn(max = BOARD_WIDTH)
                .fillMaxWidth(),
        ) { (top, middle, bottom, under), constraints ->
            val width = constraints.maxWidth
            val gap = space.roundToPx()
            val buttons = under.map { it.measure(Constraints.fixedWidth(width)) }
            val taken = maxOf(buttons.sumOf { it.height }, room.roundToPx())
            val free = height.roundToPx() - (PLAYER_ROW.roundToPx() + gap) * 2 - gap
            val least = minOf(free, BOARD_PHONE.roundToPx())
            val side = maxOf(free - if (taken > 0) taken + gap else 0, least, BOARD_LEAST.roundToPx())
                .coerceAtMost(width)
            val rows = (top + middle + bottom).map { it.measure(Constraints.fixedWidth(side)) } +
                buttons.filter { it.height > 0 }
            layout(width, rows.sumOf { it.height + gap }) {
                var y = 0
                for (row in rows) {
                    row.place((width - row.width) / 2, y)
                    y += row.height + gap
                }
            }
        }
    }
}

/** The least height of a player's row, which their captures do not add to. */
private val PLAYER_ROW = 44.dp

/**
 * The widest a board is drawn, the width of one on a phone, which buttons under
 * it do not reduce, and the narrowest a low pane makes it.
 */
private val BOARD_WIDTH = 560.dp
private val BOARD_PHONE = 400.dp
private val BOARD_LEAST = 240.dp
