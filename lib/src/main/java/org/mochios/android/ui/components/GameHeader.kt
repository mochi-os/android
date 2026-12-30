// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.mochios.android.R
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.ui.theme.LocalSpacing

/** Stone colour used by [GameHeaderStoneDot] in chess/go. */
enum class StoneColor { WHITE, BLACK }

/** A detail screen's top bar title, on one line; the players' avatars sit by the board. */
@Composable
fun GameTopBarTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        modifier = modifier,
        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The strip under a detail screen's top bar: the state of play, and one quiet
 * line of [meta] under it. [myTurn] draws a coloured dot before the status;
 * pass null once the game ends. [drawOffered] says the viewer's own offer of a
 * draw is waiting for its answer.
 */
@Composable
fun GameStatusBar(
    status: String,
    myTurn: Boolean? = null,
    modifier: Modifier = Modifier,
    drawOffered: Boolean = false,
    meta: @Composable RowScope.() -> Unit,
) {
    val spacing = LocalSpacing.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = STATUS_GUTTER, vertical = spacing.gap(8.dp)),
        verticalArrangement = Arrangement.spacedBy(spacing.gap(4.dp)),
    ) {
        Row(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (myTurn != null) {
                val dotColor = if (myTurn) {
                    Color(0xFF10B981) // emerald-500
                } else {
                    muted.copy(alpha = 0.3f)
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(Modifier.width(spacing.gap(6.dp)))
            }
            val offered = stringResource(R.string.game_draw_offered)
            Text(
                text = buildAnnotatedString {
                    append(status)
                    if (drawOffered) {
                        withStyle(SpanStyle(color = muted, fontWeight = FontWeight.Normal)) {
                            append(SEPARATOR)
                            append(offered)
                        }
                    }
                },
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.gap(4.dp)),
            content = meta,
        )
    }
}

/**
 * [GameStatusBar]'s line for chess and go: the board's [size], if it can vary,
 * how long the game has run from [start], up to [end] or still running, and its
 * number of [moves].
 */
@Composable
fun RowScope.GameProgress(moves: Int, start: Long, end: Long?, size: String? = null) {
    val now = rememberNow(running = end == null)
    if (size != null) {
        GameMeta(size)
        GameMeta("·")
    }
    Icon(
        imageVector = Icons.Outlined.Timer,
        contentDescription = null,
        modifier = Modifier.size(14.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    GameMeta(formatTimeUsed((end ?: now) - start))
    GameMeta("·")
    GameMeta(pluralStringResource(R.plurals.game_moves, moves, LocalFormat.current.formatNumber(moves)))
}

/** One muted word or figure of [GameStatusBar]'s second line. */
@Composable
fun GameMeta(text: String, modifier: Modifier = Modifier, strong: Boolean = false) {
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.bodySmall.copy(
            fontWeight = if (strong) FontWeight.Medium else FontWeight.Normal,
        ),
        color = if (strong) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * 8 dp filled circle for white vs black stones. Each dot carries a ring so it
 * stays visible against a light or dark background.
 */
@Composable
fun GameHeaderStoneDot(color: StoneColor) {
    val fill: Color
    val ring: Color
    when (color) {
        StoneColor.BLACK -> {
            fill = Color(0xFF1F2937) // gray-800
            ring = Color(0xFF6B7280) // gray-500
        }
        StoneColor.WHITE -> {
            fill = Color(0xFFF3F4F6) // gray-100
            ring = Color(0xFF9CA3AF) // gray-400
        }
    }
    Box(
        modifier = Modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(fill)
            .border(width = 1.dp, color = ring, shape = CircleShape),
    )
}

/** Gutter on the status strip's content, matching the top bar's, which keeps its size at every density. */
private val STATUS_GUTTER = 16.dp

private const val SEPARATOR = " · "
