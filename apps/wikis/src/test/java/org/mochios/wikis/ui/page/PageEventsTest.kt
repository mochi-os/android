// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui.page

import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.wikis.navigation.WikisApp
import org.mochios.wikis.ui.TestWiki
import org.mochios.wikis.ui.components.WikiDrawerViewModel
import org.mochios.wikis.ui.ok
import org.mochios.wikis.ui.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The page screen's events: a snackbar is shown without holding the events
 * behind it, so a delete confirmed while one is up leaves the page at once,
 * its confirmation busy until it has gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class PageEventsTest {

    @get:Rule
    val rule = createComposeRule()

    private val wiki = TestWiki { method, path ->
        when ("$method $path") {
            "GET /wikis/w1/-/information" ->
                ok("""{"wiki": {"id": "w1", "fingerprint": "wfp", "name": "Wiki"}, "permissions": {"view": true, "edit": true, "delete": true}}""")
            "GET /wikis/w1/-/pages/home" -> ok("""{"page": {"id": "p1", "slug": "home", "title": "Home", "content": "Text", "tags": ["alpha"]}}""")
            "POST /wikis/w1/-/pages/home/tag/remove" -> ok("{}")
            "POST /wikis/w1/-/pages/home/delete" -> ok("""{"ok": true, "slug": "home"}""")
            else -> null
        }
    }

    @Before
    fun begin() {
        wiki.start()
    }

    @After
    fun end() = wiki.stop()

    @Test
    fun `a delete leaves the page while a snackbar is still up, its confirmation busy until then`() {
        val model = PageViewModel(SavedStateHandle(mapOf("wikiId" to "w1", "page" to "home")), wiki.repository, wiki.session, wiki.socket)
        val said = wiki.collect(model.events)
        lateinit var navigation: NavHostController
        rule.setContent {
            navigation = rememberNavController()
            NavHost(navigation, startDestination = WikisApp.HOME) {
                composable(WikisApp.HOME) {}
                composable(WikisApp.WIKI_HOME, arguments = listOf(navArgument("wikiId") { type = NavType.StringType })) {}
                composable(
                    WikisApp.PAGE_VIEW,
                    arguments = listOf(
                        navArgument("wikiId") { type = NavType.StringType },
                        navArgument("page") { type = NavType.StringType },
                    ),
                ) {
                    PageViewScreen(navigation, viewModel = model, drawerViewModel = WikiDrawerViewModel(wiki.repository))
                }
            }
        }
        rule.runOnIdle { navigation.navigate(WikisApp.pageView("w1", "home")) }
        // Reading the nodes is what lets the main thread run the answers.
        rule.waitUntil(5_000) {
            rule.onAllNodes(isRoot()).fetchSemanticsNodes()
            model.uiState.value.page != null
        }
        rule.waitForIdle()

        // From here a snackbar's seconds pass only as the test says.
        rule.mainClock.autoAdvance = false
        model.removeTag("alpha")
        until { said.any { event -> event is PageViewEvent.Notice } }
        rule.mainClock.advanceTimeBy(500)

        model.delete()
        until { said.any { event -> event == PageViewEvent.Deleted } }
        assertTrue("THE POINT: the confirmation stays busy until the screen has left", model.uiState.value.isDeleting)
        rule.mainClock.advanceTimeBy(500)
        assertEquals(
            "THE POINT: the page is left with the tag's snackbar still up",
            WikisApp.WIKI_HOME,
            navigation.currentBackStackEntry?.destination?.route,
        )
    }
}
