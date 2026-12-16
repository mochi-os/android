// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.router

import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.wikis.R
import org.mochios.wikis.model.WikiInfo
import org.mochios.wikis.navigation.WikisApp
import org.mochios.wikis.navigation.openWikis
import org.mochios.wikis.navigation.reopen
import org.mochios.wikis.ui.TestWiki
import org.mochios.wikis.ui.components.WikiDrawer
import org.mochios.wikis.ui.components.WikiDrawerViewModel
import org.mochios.wikis.ui.page.PageViewModel
import org.mochios.wikis.ui.page.PageViewScreen
import org.mochios.wikis.ui.page.WikiHomeScreen
import org.mochios.wikis.ui.page.WikiHomeViewModel
import org.mochios.wikis.ui.refused
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The app starting at its router: the page last viewed in the wiki last
 * picked reopens over the wiki list, as the web reopens it; a link as the app
 * starts is what opens instead, and leaves the pick alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WikisRouterTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var navigation: NavHostController

    @Before
    fun begin() {
        LastViewedStore.forget(context)
    }

    private fun start(link: (NavController.() -> Unit)? = null) {
        rule.setContent {
            val controller = rememberNavController()
            navigation = controller
            LaunchedEffect(Unit) { link?.invoke(controller) }
            NavHost(controller, startDestination = WikisApp.ROUTER) {
                composable(WikisApp.ROUTER) { entry ->
                    WikisRouter(onResolve = { page -> controller.reopen(entry, page) })
                }
                composable(WikisApp.HOME) {
                    Text("list")
                }
                composable(
                    route = WikisApp.WIKI_HOME,
                    arguments = listOf(navArgument("wikiId") { type = NavType.StringType }),
                ) {
                    Text("resolver")
                }
                composable(
                    route = WikisApp.PAGE_VIEW,
                    arguments = listOf(
                        navArgument("wikiId") { type = NavType.StringType },
                        navArgument("page") { type = NavType.StringType },
                    ),
                ) { entry ->
                    RememberWikiPage(entry.arguments?.getString("wikiId").orEmpty(), entry.arguments?.getString("page").orEmpty())
                    Text("page")
                }
                composable(
                    route = WikisApp.PAGE_EDIT,
                    arguments = listOf(
                        navArgument("wikiId") { type = NavType.StringType },
                        navArgument("page") { type = NavType.StringType },
                    ),
                ) {
                    Text("editor")
                }
            }
        }
        rule.waitForIdle()
    }

    /**
     * A link while a page is being edited goes to the list as any link does,
     * once the editor's unsaved edits are dealt with (PageEditorLeaveTest); a
     * bare link to the list used to leave the editor showing and do nothing.
     */
    @Test
    fun `a link while a page is being edited leaves the editor with the rest above the list`() {
        start()
        rule.runOnIdle {
            navigation.navigate(WikisApp.pageView("w1", "notes"))
            navigation.navigate(WikisApp.pageEdit("w1", "notes"))
        }
        rule.waitForIdle()
        rule.runOnIdle { navigation.openWikis() }
        rule.waitForIdle()
        assertEquals("THE POINT: the list, not the editor", listOf(WikisApp.HOME), stack())
        rule.runOnIdle { navigation.navigate(WikisApp.pageView("w2", "plans")) }
        rule.waitForIdle()
        assertEquals(listOf(WikisApp.HOME, "w2/plans"), stack())
    }

    /** The back stack's screens, as "route" or "wiki/page". */
    private fun stack(): List<String> = navigation.currentBackStack.value
        .mapNotNull { entry ->
            val route = entry.destination.route ?: return@mapNotNull null
            val wiki = entry.arguments?.getString("wikiId")
            val page = entry.arguments?.getString("page")
            when {
                page != null -> "$wiki/$page"
                wiki != null -> "$wiki"
                else -> route
            }
        }

    @Test
    fun `with nothing kept the app opens on the wiki list`() {
        start()
        assertEquals(listOf(WikisApp.HOME), stack())
    }

    /** The page view wrote these at every visit, and nothing read them. */
    @Test
    fun `the page last viewed reopens over the wiki list`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "w1")
        LastViewedStore.set(context, wikiPageFeature("w1"), "notes")
        start()
        assertEquals(listOf(WikisApp.HOME, "w1/notes"), stack())
        assertEquals("passing the list on the way keeps the page", "w1", LastViewedStore.get(context, WIKIS_FEATURE))
    }

    @Test
    fun `a wiki kept without a page reopens at its home`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "w1")
        start()
        assertEquals(listOf(WikisApp.HOME, "w1"), stack())
    }

    @Test
    fun `going back to the wiki list keeps the wiki picked`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "w1")
        LastViewedStore.set(context, wikiPageFeature("w1"), "notes")
        start()
        rule.runOnIdle { navigation.popBackStack() }
        rule.waitForIdle()
        assertEquals(listOf(WikisApp.HOME), stack())
        assertEquals(WikisApp.pageView("w1", "notes"), lastWikiPage(context))
    }

    @Test
    fun `a page viewed in the wiki picked is the one it reopens at`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "w1")
        LastViewedStore.set(context, wikiPageFeature("w1"), "notes")
        start()
        rule.runOnIdle { navigation.navigate(WikisApp.pageView("w1", "plans")) }
        rule.waitForIdle()
        assertEquals(WikisApp.pageView("w1", "plans"), lastWikiPage(context))
    }

    @Test
    fun `a link as the app starts opens the linked page over the list, in place of the router`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "w1")
        LastViewedStore.set(context, wikiPageFeature("w1"), "notes")
        start {
            openWikis()
            navigate(WikisApp.pageView("w2", "plans"))
        }
        assertEquals(listOf(WikisApp.HOME, "w2/plans"), stack())
        assertEquals("THE POINT: the link leaves the pick alone", WikisApp.pageView("w1", "notes"), lastWikiPage(context))
        assertNull(LastViewedStore.get(context, wikiPageFeature("w2")))
    }

    @Test
    fun `a link while a page is open returns to the list beneath it`() {
        start()
        rule.runOnIdle { navigation.navigate(WikisApp.pageView("w1", "notes")) }
        rule.waitForIdle()
        rule.runOnIdle {
            navigation.openWikis()
            navigation.navigate(WikisApp.pageView("w2", "plans"))
        }
        rule.waitForIdle()
        assertEquals(listOf(WikisApp.HOME, "w2/plans"), stack())
    }

    /** The drawer, open on one wiki; [moved] hears each wiki it moves to, "all" for All wikis. */
    private fun drawer(selected: String, moved: MutableList<String>) {
        rule.setContent {
            WikiDrawer(
                drawerState = rememberDrawerState(DrawerValue.Open),
                wikis = listOf(WikiInfo(id = "1EntityId", name = "Notes", fingerprint = "fp")),
                selectedId = selected,
                onSelectWiki = { id -> moved += id },
                onSelectAll = { moved += "all" },
                onFind = {},
                onCreate = {},
            ) {
                Text("content")
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun `a wiki picked in the drawer is the one Wikis opens on`() {
        val moved = mutableListOf<String>()
        drawer(WikisApp.HOME, moved)
        rule.onNodeWithText("Notes").performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: the pick is kept", "fp", LastViewedStore.get(context, WIKIS_FEATURE))
        assertEquals(listOf("fp"), moved)
    }

    @Test
    fun `All wikis picked in the drawer is what Wikis opens on`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "fp")
        val moved = mutableListOf<String>()
        drawer("fp", moved)
        rule.onNodeWithText(context.getString(R.string.wikis_sidebar_all)).performClick()
        rule.waitForIdle()
        assertNull(LastViewedStore.get(context, WIKIS_FEATURE))
        assertEquals(listOf("all"), moved)
    }

    @Test
    fun `leaving the picked wiki forgets it and its page, whichever of its names was picked`() {
        val wiki = WikiInfo(id = "1EntityId", fingerprint = "fp")
        LastViewedStore.set(context, WIKIS_FEATURE, "fp")
        LastViewedStore.set(context, wikiPageFeature("fp"), "notes")
        forgetWiki(context, "1EntityId", wiki)
        assertNull(LastViewedStore.get(context, WIKIS_FEATURE))
        assertNull(LastViewedStore.get(context, wikiPageFeature("fp")))
        LastViewedStore.set(context, WIKIS_FEATURE, "1EntityId")
        forgetWiki(context, "fp", wiki)
        assertNull(LastViewedStore.get(context, WIKIS_FEATURE))
    }

    /**
     * The app started at its router, with the wiki screens themselves over a
     * server on which no wiki answers, with [kept] (feature to id) in the
     * store; a [link] as the app starts. The store is filled once the server
     * is set: binding the session to a server other than an earlier test's
     * forgets the account's store.
     */
    private fun startGone(kept: Map<String, String>, link: (NavController.() -> Unit)? = null) {
        val wiki = TestWiki { _, _ -> refused(404, "Wiki not found") }.start()
        gone = wiki
        kept.forEach { (feature, id) -> LastViewedStore.set(context, feature, id) }
        assertEquals(kept[WIKIS_FEATURE], LastViewedStore.get(context, WIKIS_FEATURE))
        rule.setContent {
            val controller = rememberNavController()
            navigation = controller
            LaunchedEffect(Unit) { link?.invoke(controller) }
            NavHost(controller, startDestination = WikisApp.ROUTER) {
                composable(WikisApp.ROUTER) { entry ->
                    WikisRouter(onResolve = { page -> controller.reopen(entry, page) })
                }
                composable(WikisApp.HOME) {
                    Text("list")
                }
                composable(
                    route = WikisApp.WIKI_HOME,
                    arguments = listOf(navArgument("wikiId") { type = NavType.StringType }),
                ) { entry ->
                    val model = remember { WikiHomeViewModel(SavedStateHandle(mapOf("wikiId" to entry.arguments?.getString("wikiId"))), wiki.repository) }
                    WikiHomeScreen(controller, viewModel = model)
                }
                composable(
                    route = WikisApp.PAGE_VIEW,
                    arguments = listOf(
                        navArgument("wikiId") { type = NavType.StringType },
                        navArgument("page") { type = NavType.StringType },
                    ),
                ) { entry ->
                    val model = remember {
                        PageViewModel(
                            SavedStateHandle(mapOf("wikiId" to entry.arguments?.getString("wikiId"), "page" to entry.arguments?.getString("page"))),
                            wiki.repository, wiki.session, wiki.socket,
                        )
                    }
                    PageViewScreen(controller, viewModel = model, drawerViewModel = remember { WikiDrawerViewModel(wiki.repository) })
                }
            }
        }
    }

    /** The server [startGone] started, stopped after each test. */
    private var gone: TestWiki? = null

    @After
    fun end() {
        gone?.stop()
    }

    /** Waits until the back stack is [expected]; reading the nodes lets the main thread run the answers. */
    private fun settledOn(expected: List<String>) {
        rule.waitUntil(5_000) {
            rule.onAllNodes(isRoot()).fetchSemanticsNodes()
            stack() == expected
        }
    }

    @Test
    fun `a page reopened in a wiki that is gone gives way to the wiki list, which Wikis then opens on`() {
        startGone(mapOf(WIKIS_FEATURE to "w1", wikiPageFeature("w1") to "notes"))
        settledOn(listOf(WikisApp.HOME))
        assertNull("THE POINT: forgotten", LastViewedStore.get(context, WIKIS_FEATURE))
        assertNull("and its page", LastViewedStore.get(context, wikiPageFeature("w1")))
    }

    @Test
    fun `a wiki reopened at its home that is gone gives way to the wiki list, which Wikis then opens on`() {
        startGone(mapOf(WIKIS_FEATURE to "w1"))
        settledOn(listOf(WikisApp.HOME))
        assertNull("THE POINT: forgotten", LastViewedStore.get(context, WIKIS_FEATURE))
    }

    @Test
    fun `a gone wiki opened from a link says so, and is forgotten`() {
        startGone(mapOf(WIKIS_FEATURE to "w2")) {
            openWikis()
            navigate(WikisApp.pageView("w2", "plans"))
        }
        rule.waitUntil(5_000) {
            rule.onAllNodes(isRoot()).fetchSemanticsNodes()
            LastViewedStore.get(context, WIKIS_FEATURE) == null
        }
        rule.waitForIdle()
        assertEquals("a link is what the user asked for", listOf(WikisApp.HOME, "w2/plans"), stack())
    }

    @Test
    fun `a gone wiki's home opened from a link says so, and is forgotten with its page`() {
        startGone(mapOf(WIKIS_FEATURE to "w2", wikiPageFeature("w2") to "plans")) {
            openWikis()
            navigate(WikisApp.wikiHome("w2"))
        }
        rule.waitUntil(5_000) {
            rule.onAllNodes(isRoot()).fetchSemanticsNodes()
            LastViewedStore.get(context, WIKIS_FEATURE) == null
        }
        rule.waitForIdle()
        assertNull("THE POINT: its page is not kept either", LastViewedStore.get(context, wikiPageFeature("w2")))
        assertEquals("a link is what the user asked for", listOf(WikisApp.HOME, "w2"), stack())
    }

    @Test
    fun `leaving another wiki keeps the pick`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "other")
        forgetWiki(context, "fp", WikiInfo(id = "1EntityId", fingerprint = "fp"))
        assertEquals("other", LastViewedStore.get(context, WIKIS_FEATURE))
    }
}
