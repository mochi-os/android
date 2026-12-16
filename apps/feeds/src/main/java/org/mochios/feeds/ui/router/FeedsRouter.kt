// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.router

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
import org.mochios.feeds.model.Feed

/**
 * Start destination: routes to the feed the user last picked in the drawer,
 * or the aggregate when none is recorded; the spinner masks the one-frame
 * handoff. [onResolve] answers whether it opened it: a link opened over the
 * router as the app started is what opens instead, and the feed kept was then
 * not reopened.
 */
@Composable
fun FeedsRouter(onResolve: (feedId: String) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        LastViewedStore.reopen(context, FEEDS_FEATURE, open = onResolve)
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

const val FEEDS_FEATURE = "feeds"

/**
 * Make [feedId], or [LastViewedStore.ALL], the feed Feeds opens on: the user
 * picked it in the drawer. Opening a feed any other way, from a notification,
 * a link or Back, leaves the pick alone.
 */
fun pickFeed(context: Context, feedId: String) {
    LastViewedStore.set(context, FEEDS_FEATURE, feedId)
}

/**
 * Forget the feed Feeds opens on if it is the one the user has unsubscribed
 * from or deleted, whichever of its names was picked: [feedId] as its screen
 * was opened, or [feed]'s id or fingerprint. Feeds then opens on every feed.
 */
fun forgetFeed(context: Context, feedId: String, feed: Feed?) {
    LastViewedStore.drop(context, FEEDS_FEATURE, listOf(feedId) + feedNames(feed))
}

/** The names [feed] may be stored under: its id and its fingerprint. */
fun feedNames(feed: Feed?): List<String?> = listOf(feed?.id, feed?.fingerprint)

/**
 * Whether [feedId] is gone from the user's feeds: [notFound] on the server,
 * or not among [feeds], the user's feeds once they are read (null before).
 * Every feed at once is never gone.
 */
fun feedMissing(feedId: String, notFound: Boolean, feeds: List<Feed>?): Boolean =
    LastViewedStore.gone(feedId, notFound, feeds?.flatMap { feed -> listOf(feed.id, feed.fingerprint) })
