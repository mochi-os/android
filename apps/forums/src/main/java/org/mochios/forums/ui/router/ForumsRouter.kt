// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.router

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.forums.model.Forum

/**
 * Start destination: routes to the forum the user last picked in the drawer,
 * or All forums; an empty string means none was ever picked, and
 * [ForumScreen] opens the drawer. [onResolve] answers whether it opened it: a
 * link opened over the router as the app started is what opens instead, and
 * the forum kept was then not reopened.
 */
@Composable
fun ForumsRouter(onResolve: (forumId: String) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        LastViewedStore.reopen(context, FORUMS_FEATURE, none = "", open = onResolve)
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

const val FORUMS_FEATURE = "forums"

/** The names [forum] may be stored under: its id and its fingerprint. */
fun forumNames(forum: Forum?): List<String?> = listOf(forum?.id, forum?.fingerprint)

/**
 * Forget the forum Forums opens on if it is the one the user has left or
 * deleted, under any of its names: [forumId] as its screen was opened, or
 * [forum]'s own.
 */
fun forgetForum(context: Context, forumId: String, forum: Forum?) {
    LastViewedStore.drop(context, FORUMS_FEATURE, listOf(forumId) + forumNames(forum))
}

/**
 * Whether [forumId] is gone from the user's forums: [notFound] on the server,
 * or not among [forums], the user's forums once they are read (null before).
 */
fun forumMissing(forumId: String, notFound: Boolean, forums: List<Forum>?): Boolean =
    LastViewedStore.gone(forumId, notFound, forums?.flatMap { forum -> listOf(forum.id, forum.fingerprint) })
