// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.history

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import org.mochios.android.R as MochiR
import org.mochios.android.api.messageOrFallback
import org.mochios.android.format.personName
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.i18n.formatTimestamp
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.InfiniteList
import org.mochios.android.ui.components.LoadState
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.util.fingerprint
import org.mochios.wikis.R
import org.mochios.wikis.model.Revision
import org.mochios.wikis.navigation.WikisApp
import org.mochios.wikis.ui.components.AuthorAvatar
import org.mochios.wikis.ui.components.AvatarSize
import org.mochios.wikis.ui.components.LocalWikiContext
import org.mochios.android.ui.components.addressByAuthor
import org.mochios.wikis.ui.components.WikiContextValue

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageHistoryScreen(
    navController: NavController,
    viewModel: PageHistoryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val wikiInfo = state.wiki
    val context = LocalContext.current
    // The version the reader has asked to restore, and so the question that is
    // standing over the list.
    var revertTarget by remember { mutableStateOf<Int?>(null) }

    val revertFailedMsg = stringResource(R.string.wikis_revert_page_failed)
    val revertedMsg = stringResource(
        R.string.wikis_revert_page_success,
        (revertTarget ?: 0).toString(),
    )

    // A revert makes the page the thing worth looking at, not its history.
    LaunchedEffect(state.reverted) {
        if (state.reverted) {
            revertTarget = null
            Toast.makeText(context, revertedMsg, Toast.LENGTH_SHORT).show()
            navController.navigate(WikisApp.pageView(viewModel.wikiId, viewModel.slug)) {
                popUpTo(WikisApp.pageView(viewModel.wikiId, viewModel.slug)) { inclusive = true }
            }
        }
    }

    LaunchedEffect(state.revertError) {
        val failure = state.revertError
        if (failure != null) {
            revertTarget = null
            Toast.makeText(
                context,
                failure.messageOrFallback(revertFailedMsg),
                Toast.LENGTH_LONG,
            ).show()
            viewModel.clearRevertError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.wikis_history_title)) },
                navigationIcon = {
                    MochiIconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(MochiR.string.common_back),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            val error = state.error
            when {
                // The wiki's information or the first page failed: one retry
                // asks for whichever is missing.
                error != null && (wikiInfo == null || state.revisions.isEmpty()) -> {
                    ErrorState(
                        error = error,
                        onRetry = viewModel::load,
                    )
                }
                wikiInfo == null || state.isLoading && state.revisions.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                else -> {
                    val wikiCtx = WikiContextValue(
                        wikiId = viewModel.wikiId,
                        info = wikiInfo,
                        permissions = state.permissions,
                        serverUrl = viewModel.serverUrl,
                    )
                    CompositionLocalProvider(LocalWikiContext provides wikiCtx) {
                        PageHistoryBody(
                            slug = viewModel.slug,
                            wikiId = viewModel.wikiId,
                            revisions = state.revisions,
                            currentVersion = state.currentVersion,
                            deleted = state.deleted,
                            canRevert = state.permissions.edit,
                            hasMore = state.hasMore,
                            load = state.load,
                            onLoadMore = { viewModel.loadMore() },
                            onView = { version ->
                                navController.navigate(
                                    WikisApp.pageRevision(viewModel.wikiId, viewModel.slug, version)
                                )
                            },
                            onRevert = { version -> revertTarget = version },
                        )
                    }
                }
            }
        }
    }

    val target = revertTarget
    if (target != null) {
        RevertDialog(
            slug = viewModel.slug,
            version = target,
            isReverting = state.isReverting,
            onConfirm = { comment -> viewModel.revert(target, comment) },
            onDismiss = { revertTarget = null },
        )
    }
}

@Composable
internal fun PageHistoryBody(
    slug: String,
    wikiId: String,
    revisions: List<Revision>,
    currentVersion: Int,
    hasMore: Boolean,
    load: LoadState,
    onLoadMore: () -> Unit,
    onView: (Int) -> Unit,
    onRevert: (Int) -> Unit,
    // The page is deleted: the header says so in place of a version
    deleted: Boolean = false,
    // A revert takes edit, which the server checks: a reader without it is
    // offered none.
    canRevert: Boolean = false,
) {
    // One revision per author across the list, the first each has: the
    // avatar route names a revision, so naming each row's own had the image
    // cache fetch and store the same picture once per row.
    val avatars = remember(revisions) { addressByAuthor(revisions, { it.author }, { it.id }) }
    Column(modifier = Modifier.fillMaxSize()) {
        // Subtitle: "Viewing history for <slug>, current version N", or on a
        // deleted page that it is deleted
        Text(
            text = if (deleted) {
                stringResource(R.string.wikis_history_viewing_deleted, slug)
            } else {
                stringResource(
                    R.string.wikis_history_viewing,
                    slug,
                    currentVersion.toString(),
                )
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )

        HorizontalDivider()

        // The next page is asked for as the end of the list comes into view;
        // one that fails stands as the list's last row, with Retry.
        InfiniteList(
            items = revisions,
            load = load,
            hasMore = hasMore,
            onLoadMore = onLoadMore,
            contentPadding = PaddingValues(vertical = 4.dp),
            key = { revision -> revision.id.ifEmpty { revision.version.toString() } },
            emptyContent = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 48.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.wikis_history_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
        ) { revision ->
            RevisionRow(
                revision = revision,
                avatar = avatars[revision.author] ?: revision.id,
                isCurrent = revision.version == currentVersion,
                canRevert = canRevert,
                onView = { onView(revision.version) },
                onRevert = { onRevert(revision.version) },
            )
            HorizontalDivider()
        }
    }
}

@Composable
private fun RevisionRow(
    revision: Revision,
    // The revision the author's avatar is served under (see PageHistoryBody).
    avatar: String,
    isCurrent: Boolean,
    canRevert: Boolean,
    onView: () -> Unit,
    onRevert: () -> Unit,
) {
    val format = LocalFormat.current
    val createdLabel = format.formatTimestamp(revision.created)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onView)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Version (monospace, tap to view)
        Text(
            text = "v${revision.version}",
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(56.dp),
        )

        Column(
            modifier = Modifier.weight(1f),
        ) {
            // Title (tap to view)
            Text(
                text = revision.title.ifBlank { "—" },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))

            // Author + date
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AuthorAvatar(
                    revisionId = avatar,
                    authorFingerprint = revision.author,
                    authorName = revision.name,
                    size = AvatarSize.XS,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = personName(revision.name, fingerprint(revision.author)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = createdLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Comment row (or em-dash placeholder, matching web's "-" cell)
            val comment = revision.comment.ifBlank { "-" }
            Spacer(Modifier.height(2.dp))
            Text(
                text = comment,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.width(8.dp))

        // Actions: view + revert (hide revert for the current version, and
        // from a reader who may not edit)
        Row(
            horizontalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            MochiIconButton(onClick = onView) {
                Icon(
                    Icons.Default.Visibility,
                    contentDescription = stringResource(R.string.wikis_history_view_action),
                )
            }
            if (canRevert && !isCurrent) {
                MochiIconButton(onClick = onRevert) {
                    Icon(
                        Icons.Default.Restore,
                        contentDescription = stringResource(R.string.wikis_history_revert_action),
                    )
                }
            }
        }
    }
}
