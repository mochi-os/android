// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.router

import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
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
import org.mochios.wikis.ui.components.WikiDrawer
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
            }
        }
        rule.waitForIdle()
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

    @Test
    fun `leaving another wiki keeps the pick`() {
        LastViewedStore.set(context, WIKIS_FEATURE, "other")
        forgetWiki(context, "fp", WikiInfo(id = "1EntityId", fingerprint = "fp"))
        assertEquals("other", LastViewedStore.get(context, WIKIS_FEATURE))
    }
}
