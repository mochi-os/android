// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.navigation

import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import org.mochios.android.util.holds
import org.mochios.android.util.leaveRouter
import org.mochios.wikis.ui.attachments.AttachmentsScreen
import org.mochios.wikis.ui.changes.ChangesListScreen
import org.mochios.wikis.ui.comments.CommentsScreen
import org.mochios.wikis.ui.editor.EditorGuard
import org.mochios.wikis.ui.editor.PageEditorScreen
import org.mochios.wikis.ui.find.FindWikisScreen
import org.mochios.wikis.ui.history.PageHistoryScreen
import org.mochios.wikis.ui.history.RevisionViewScreen
import org.mochios.wikis.ui.list.CreateWikiScreen
import org.mochios.wikis.ui.list.WikiListScreen
import org.mochios.wikis.ui.page.PageViewScreen
import org.mochios.wikis.ui.page.WikiHomeScreen
import org.mochios.wikis.ui.router.WikisRouter
import org.mochios.wikis.ui.search.SearchScreen
import org.mochios.wikis.ui.settings.WikiSettingsScreen
import org.mochios.wikis.ui.tags.TagPagesScreen
import org.mochios.wikis.ui.tags.TagsListScreen

object WikisApp {
    // ---- Class-level routes (no wikiId) ----
    /** The wiki list. */
    const val HOME = "wikis"

    /**
     * Where the app starts: it reopens the page last viewed over the list, or
     * the list itself.
     */
    const val ROUTER = "wikis/router"
    const val FIND = "wikis/find"
    const val CREATE = "wikis/create"

    // ---- Builders for entity-context routes ----
    //
    // Slugs and tags are percent-encoded. The server holds both to letters,
    // digits, `-` and `_`, but a link in a page's body becomes a slug, and an
    // unencoded `/`, `?` or `#` in it would become extra path segments or a
    // query string, so the route would match a different screen or none at all.
    fun wikiHome(wikiId: String) = "wikis/${segment(wikiId)}"
    fun pageView(wikiId: String, page: String) = "wikis/${segment(wikiId)}/${segment(page)}"
    fun pageEdit(wikiId: String, page: String) = "wikis/${segment(wikiId)}/${segment(page)}/edit"
    fun newPage(wikiId: String, slug: String? = null) =
        if (slug.isNullOrBlank()) {
            "wikis/${segment(wikiId)}/new"
        } else {
            "wikis/${segment(wikiId)}/new?slug=${segment(slug)}"
        }
    fun pageHistory(wikiId: String, page: String) = "wikis/${segment(wikiId)}/${segment(page)}/history"
    fun pageRevision(wikiId: String, page: String, version: Int) =
        "wikis/${segment(wikiId)}/${segment(page)}/history/$version"
    fun comments(wikiId: String, page: String) = "wikis/${segment(wikiId)}/${segment(page)}/comments"
    fun settings(wikiId: String, tab: String = "settings") =
        "wikis/${segment(wikiId)}/settings?tab=${segment(tab)}"
    fun tags(wikiId: String) = "wikis/${segment(wikiId)}/tags"
    fun tagPages(wikiId: String, tag: String) = "wikis/${segment(wikiId)}/tag/${segment(tag)}"
    fun search(wikiId: String, q: String? = null) =
        if (q.isNullOrBlank()) {
            "wikis/${segment(wikiId)}/search"
        } else {
            "wikis/${segment(wikiId)}/search?q=${segment(q)}"
        }
    fun changes(wikiId: String) = "wikis/${segment(wikiId)}/changes"
    fun attachments(wikiId: String, page: String) = "wikis/${segment(wikiId)}/${segment(page)}/attachments"

    /** Percent-encode one route segment. `Uri.encode` leaves nothing reserved. */
    private fun segment(value: String) = Uri.encode(value)

    // ---- Pattern constants for composable() route definitions ----
    const val WIKI_HOME = "wikis/{wikiId}"
    const val PAGE_VIEW = "wikis/{wikiId}/{page}"
    const val PAGE_EDIT = "wikis/{wikiId}/{page}/edit"
    const val NEW_PAGE = "wikis/{wikiId}/new?slug={slug}"
    const val PAGE_HISTORY = "wikis/{wikiId}/{page}/history"
    const val PAGE_REVISION = "wikis/{wikiId}/{page}/history/{version}"
    const val COMMENTS = "wikis/{wikiId}/{page}/comments"
    const val SETTINGS = "wikis/{wikiId}/settings?tab={tab}"
    const val TAGS = "wikis/{wikiId}/tags"
    const val TAG_PAGES = "wikis/{wikiId}/tag/{tag}"
    const val SEARCH = "wikis/{wikiId}/search?q={q}"
    const val CHANGES = "wikis/{wikiId}/changes"
    const val ATTACHMENTS = "wikis/{wikiId}/{page}/attachments"
}

/**
 * Leave the [router] for the wiki list, with [page] - the page last viewed -
 * opened over it, so Back from the page lands on the list as it does from a
 * wiki opened there. Only while the router is still on top: a link opened over
 * it as the app started is what the user asked for. Answers whether it left
 * the router.
 */
fun NavController.reopen(router: NavBackStackEntry, page: String?): Boolean {
    if (currentBackStackEntry?.id != router.id) return false
    leaveRouter(router, WikisApp.HOME)
    page?.let { route -> navigate(route) }
    return true
}

/**
 * Open the wiki list for a link: the copy already on the stack, dropping what
 * is above it, or one in place of the router when the app started there, so
 * Back from the list cannot uncover the router and reopen the last page.
 * A page editor's unsaved edits are asked about first, in [leaveEditors].
 */
fun NavController.openWikis() {
    when {
        holds(WikisApp.HOME) -> popBackStack(WikisApp.HOME, inclusive = false)
        holds(WikisApp.ROUTER) -> navigate(WikisApp.HOME) {
            popUpTo(WikisApp.ROUTER) { inclusive = true }
        }
        else -> navigate(WikisApp.HOME) { launchSingleTop = true }
    }
}

/**
 * Follow a link's [navigation] once no page editor on the stack would drop
 * unsaved edits to it. With an editor on the stack, the wiki screens above the
 * list are left first, from the top, as a link to the list leaves them, and an
 * editor holding unsaved edits asks on the way, as its Back does: keeping them
 * keeps that editor and drops the link, discarding them goes on down. With no
 * editor on the stack the link goes at once.
 */
fun NavController.leaveEditors(navigation: () -> Unit) {
    if (!holds(WikisApp.PAGE_EDIT) && !holds(WikisApp.NEW_PAGE)) return navigation()
    while (true) {
        val entry = currentBackStackEntry ?: break
        val route = entry.destination.route ?: break
        val wikis = route.startsWith("${WikisApp.HOME}/")
        if (!wikis || route == WikisApp.ROUTER) break
        if (route == WikisApp.PAGE_EDIT || route == WikisApp.NEW_PAGE) {
            val editor = ViewModelProvider(entry)[EditorGuard::class.java]
            if (editor.unsaved()) {
                editor.guard.request(true) {
                    if (currentBackStackEntry?.id == entry.id) popBackStack()
                    leaveEditors(navigation)
                }
                return
            }
        }
        if (!popBackStack()) break
    }
    navigation()
}

fun NavGraphBuilder.wikisNavGraph(
    navController: NavController,
    onOpenNotifications: () -> Unit,
) {
    composable(WikisApp.ROUTER) { entry ->
        WikisRouter(onResolve = { page -> navController.reopen(entry, page) })
    }

    composable(WikisApp.HOME) {
        WikiListScreen(navController, onOpenNotifications = onOpenNotifications)
    }

    composable(WikisApp.FIND) {
        FindWikisScreen(
            onBack = { navController.popBackStack() },
            onSubscribed = { wikiId ->
                navController.navigate(WikisApp.wikiHome(wikiId)) {
                    popUpTo(WikisApp.HOME)
                }
            },
        )
    }

    composable(WikisApp.CREATE) {
        CreateWikiScreen(
            onBack = { navController.popBackStack() },
            // Straight into the editor for the new wiki's home page. A wiki
            // is created empty, so opening its home would land on "page not
            // found" and make the first act of a new wiki a dead end. Drop the
            // create screen on the way, so Back from the editor returns to the
            // wiki list rather than the form.
            onCreated = { wikiId, home ->
                navController.navigate(WikisApp.newPage(wikiId, home)) {
                    popUpTo(WikisApp.CREATE) { inclusive = true }
                }
            },
        )
    }

    composable(
        route = WikisApp.WIKI_HOME,
        arguments = listOf(navArgument("wikiId") { type = NavType.StringType }),
    ) {
        WikiHomeScreen(navController)
    }

    composable(
        route = WikisApp.PAGE_VIEW,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
        ),
    ) {
        PageViewScreen(navController)
    }

    composable(
        route = WikisApp.PAGE_EDIT,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
        ),
    ) {
        PageEditorScreen(navController)
    }

    composable(
        route = WikisApp.NEW_PAGE,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            // A suggested slug the editor seeds its field with — the wiki's
            // home when this is the wiki's first page. Empty for a plain
            // "New page", where the user names it themselves.
            navArgument("slug") {
                type = NavType.StringType
                defaultValue = ""
                nullable = false
            },
        ),
    ) {
        PageEditorScreen(navController)
    }

    composable(
        route = WikisApp.PAGE_HISTORY,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
        ),
    ) {
        PageHistoryScreen(navController)
    }

    composable(
        route = WikisApp.PAGE_REVISION,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
            navArgument("version") { type = NavType.IntType },
        ),
    ) {
        RevisionViewScreen(navController)
    }

    composable(
        route = WikisApp.COMMENTS,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
        ),
    ) {
        CommentsScreen(navController)
    }

    composable(
        route = WikisApp.SETTINGS,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("tab") {
                type = NavType.StringType
                defaultValue = "settings"
                nullable = false
            },
        ),
    ) {
        WikiSettingsScreen(navController)
    }

    composable(
        route = WikisApp.TAGS,
        arguments = listOf(navArgument("wikiId") { type = NavType.StringType }),
    ) {
        TagsListScreen(navController)
    }

    composable(
        route = WikisApp.TAG_PAGES,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("tag") { type = NavType.StringType },
        ),
    ) {
        TagPagesScreen(navController)
    }

    composable(
        route = WikisApp.SEARCH,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("q") {
                type = NavType.StringType
                defaultValue = ""
                nullable = false
            },
        ),
    ) {
        SearchScreen(navController)
    }

    composable(
        route = WikisApp.CHANGES,
        arguments = listOf(navArgument("wikiId") { type = NavType.StringType }),
    ) {
        ChangesListScreen(navController)
    }

    composable(
        route = WikisApp.ATTACHMENTS,
        arguments = listOf(
            navArgument("wikiId") { type = NavType.StringType },
            navArgument("page") { type = NavType.StringType },
        ),
    ) {
        AttachmentsScreen(navController)
    }
}

