// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.moderation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import kotlinx.coroutines.delay
import org.mochios.android.format.formatFingerprint
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.ui.components.EmptyState
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.FilterBar
import org.mochios.android.ui.components.InfiniteList
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.staff.R
import org.mochios.staff.model.ModerationEntry
import org.mochios.staff.navigation.StaffApp
import org.mochios.staff.ui.components.ScoreColorChip
import org.mochios.staff.ui.components.StaffStatusBadge
import org.mochios.staff.ui.components.moderationReasonLabel

/**
 * Read-only moderation feed, searched by listing title, and narrowed to one
 * listing when opened from that listing's history.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModerationLogScreen(
    navController: NavController,
    viewModel: ModerationLogViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()

    var searchInput by remember { mutableStateOf(state.query) }
    LaunchedEffect(searchInput) {
        delay(300L)
        if (searchInput != state.query) viewModel.setQuery(searchInput)
    }

    Column(Modifier.fillMaxSize()) {
        // The search matches listing titles, so within the one listing the
        // log is narrowed to it could only match every entry or none.
        if (state.listing == null) FilterBar(
            filters = emptyList(),
            search = {
                MochiTextField(
                    value = searchInput,
                    onValueChange = { value -> searchInput = value },
                    placeholder = { Text(stringResource(R.string.staff_moderation_search_placeholder)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    trailingIcon = if (searchInput.isNotEmpty()) {
                        {
                            MochiIconButton(onClick = { searchInput = "" }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = stringResource(R.string.staff_moderation_filter_clear),
                                )
                            }
                        }
                    } else null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            },
        )
        if (state.listing != null) {
            InputChip(
                selected = true,
                onClick = viewModel::clearListing,
                label = {
                    Text(
                        text = state.title.ifBlank { stringResource(R.string.staff_listing_untitled) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingIcon = {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.staff_moderation_filter_clear),
                        modifier = Modifier.size(InputChipDefaults.IconSize),
                    )
                },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }

        val currentError = state.error
        when {
            state.isLoading && state.entries.isEmpty() -> Box(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            currentError != null && state.entries.isEmpty() ->
                ErrorState(error = currentError, onRetry = viewModel::reload)

            state.entries.isEmpty() -> EmptyState(
                icon = Icons.Default.History,
                title = stringResource(R.string.staff_moderation_empty),
            )

            else -> InfiniteList(
                items = state.entries,
                key = { entry -> entry.id },
                load = state.load,
                hasMore = state.paging.more,
                onLoadMore = viewModel::loadMore,
            ) { entry ->
                ModerationRow(
                    entry = entry,
                    onOpen = {
                        StaffApp.listing(entry.listing)?.let { route -> navController.navigate(route) }
                    },
                )
            }
        }
    }
}

@Composable
private fun ModerationRow(
    entry: ModerationEntry,
    onOpen: () -> Unit,
) {
    val format = LocalFormat.current

    MochiCard(
        onClick = onOpen,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Listing link
            val linkText = entry.listingTitle.ifBlank { stringResource(R.string.staff_listing_untitled) }
            Text(
                text = linkText,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StaffStatusBadge(status = entry.action)
                ScoreColorChip(score = entry.score.toInt())
            }
            Spacer(Modifier.height(6.dp))

            // Actor + reason + created
            Row(verticalAlignment = Alignment.CenterVertically) {
                val actorLabel = when {
                    entry.actor == "system" -> stringResource(R.string.staff_moderation_system)
                    entry.actorName.isNotBlank() -> entry.actorName
                    else -> formatFingerprint(entry.actorFingerprint)
                }
                Text(
                    text = actorLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(120.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = moderationReasonLabel(entry.reason),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = format.formatTimestamp(entry.created),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
