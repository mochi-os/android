// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.router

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
import org.mochios.wikis.model.WikiInfo
import org.mochios.wikis.navigation.WikisApp

/** [LastViewedStore] key for the wiki last picked, absent for the wiki list. */
const val WIKIS_FEATURE = "wikis"

/** [LastViewedStore] key for the page last viewed in picked wiki [wikiId]. */
fun wikiPageFeature(wikiId: String): String = "${WIKIS_FEATURE}_page_$wikiId"

/**
 * Start destination: resolves the page last viewed in the wiki last picked,
 * as the web reopens it, or null when the wiki list was picked or none was;
 * the spinner masks the one-frame handoff. [onResolve] answers whether it
 * opened it: a link opened over the router as the app started is what opens
 * instead, and the wiki kept was then not reopened.
 */
@Composable
fun WikisRouter(onResolve: (page: String?) -> Boolean) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        val page = lastWikiPage(context)
        if (!onResolve(page)) {
            LastViewedStore.get(context, WIKIS_FEATURE)?.let { wiki -> LastViewedStore.reopened(WIKIS_FEATURE, wiki) }
        }
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/**
 * The route of the page last viewed: the wiki's own last page, or its home
 * page through the resolver when none was kept. Null when no wiki is kept.
 * The wiki is restored, so its screen knows the launch reopened it and gives
 * way to the wiki list should it be gone.
 */
internal fun lastWikiPage(context: Context): String? {
    val wiki = LastViewedStore.restore(context, WIKIS_FEATURE, none = "").ifEmpty { return null }
    val page = LastViewedStore.get(context, wikiPageFeature(wiki))
    return if (page == null) WikisApp.wikiHome(wiki) else WikisApp.pageView(wiki, page)
}

/**
 * Make wiki [wikiId] the one Wikis opens on, or the wiki list for
 * [WikisApp.HOME]: the user picked it in the drawer or the list. Opening a
 * wiki any other way, from a notification, a link or Back, leaves the pick
 * alone.
 */
fun pickWiki(context: Context, wikiId: String) {
    if (wikiId == WikisApp.HOME) {
        LastViewedStore.clear(context, WIKIS_FEATURE)
    } else {
        LastViewedStore.set(context, WIKIS_FEATURE, wikiId)
    }
}

/** The names [wiki] may be stored under: its id and its fingerprint. */
fun wikiNames(wiki: WikiInfo?): List<String?> = listOf(wiki?.id, wiki?.fingerprint)

/** The wiki Wikis opens on, if it is the one [names] name. */
private fun picked(context: Context, names: List<String?>): String? =
    LastViewedStore.get(context, WIKIS_FEATURE)?.takeIf { kept -> kept in names }

/**
 * Forget the wiki Wikis opens on, and its page, if it is the one the user has
 * left or deleted, under any of its names: [wikiId] as its screen was opened,
 * or [wiki]'s own. Wikis then opens on the wiki list.
 */
fun forgetWiki(context: Context, wikiId: String, wiki: WikiInfo?) {
    val kept = picked(context, listOf(wikiId) + wikiNames(wiki)) ?: return
    LastViewedStore.clear(context, WIKIS_FEATURE)
    LastViewedStore.clear(context, wikiPageFeature(kept))
}

/**
 * Records page [slug] as the one the next launch reopens in the wiki Wikis
 * opens on, when [wikiId], or any of [names], is that wiki. A page of another
 * wiki, opened from a notification or a link, changes nothing.
 */
@Composable
fun RememberWikiPage(wikiId: String, slug: String, names: List<String?> = emptyList()) {
    val context = LocalContext.current
    LaunchedEffect(wikiId, slug, names) {
        if (slug.isBlank()) return@LaunchedEffect
        val kept = picked(context, listOf(wikiId) + names) ?: return@LaunchedEffect
        LastViewedStore.set(context, wikiPageFeature(kept), slug)
    }
}
