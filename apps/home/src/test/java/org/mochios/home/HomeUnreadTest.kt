// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.home

import android.os.Looper
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiResponse
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.android.notifications.MochiNotification
import org.mochios.android.notifications.NotificationCategory
import org.mochios.android.notifications.NotificationTopic
import org.mochios.home.api.HomeApi
import org.mochios.home.api.Icon
import org.mochios.home.api.IconsResponse
import org.mochios.home.api.Style
import org.mochios.home.repository.Grid
import org.mochios.home.repository.HomeCache
import org.mochios.home.repository.HomeRepository
import org.mochios.home.repository.MenuSource
import org.mochios.home.repository.Person
import org.mochios.home.repository.Tile
import org.mochios.home.ui.HomeContent
import org.mochios.home.ui.HomeMenuViewModel
import org.mochios.home.ui.HomeScreen
import org.mochios.home.ui.HomeUiState
import org.mochios.home.ui.HomeViewModel
import org.mochios.home.ui.unreadByApp
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import retrofit2.Response

/**
 * Each app's icon carries its own count of unread notifications, as the web's
 * home page draws it: matched by the app's id, in place of the highlight, and
 * read again whenever what is unread may have changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeUnreadTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val badge = Color(0xFFFF0000)
    private val dot = Color(0xFF0000FF)

    private fun notification(id: String, app: String) =
        MochiNotification(id = id, app = app, topic = "t", `object` = id, title = "x")

    private fun says(words: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, words)
    private val saysNothing = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)

    @Before
    fun begin() {
        AppContext.set(context)
    }

    private fun show(tiles: List<Tile>, unread: Map<String, Int>) {
        rule.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = dot, error = badge, onError = Color.White)) {
                HomeContent(
                    state = HomeUiState(grid = Grid(tiles), loading = false),
                    pinnable = false,
                    unread = unread,
                    onOpen = {},
                    onPin = {},
                    onRetry = {},
                )
            }
        }
    }

    /** How many pixels on screen are [colour]. */
    private fun painted(colour: Color): Int {
        val map = rule.onRoot().captureToImage().toPixelMap()
        return (0 until map.height).sumOf { y -> (0 until map.width).count { x -> map[x, y] == colour } }
    }

    @Test
    fun `notifications are counted by their app's id, one naming none left out`() {
        val counted = unreadByApp(listOf(notification("1", "chat-id"), notification("2", "feeds-id"), notification("3", "chat-id"), notification("4", "")))
        assertEquals(mapOf("chat-id" to 2, "feeds-id" to 1), counted)
    }

    @Test
    fun `an app's tile says its own count, found by id rather than by path`() {
        show(listOf(Tile("chat", "Chat", app = "12ab"), Tile("feeds", "Feeds", app = "34cd"), Tile("go", "Go", app = "56ef")), mapOf("12ab" to 3, "34cd" to 1, "go" to 9))
        rule.onNodeWithText("Chat").assert(says("3 unread notifications"))
        rule.onNodeWithText("Feeds").assert(says("1 unread notification"))
        rule.onNodeWithText("Go").assert(saysNothing)
    }

    @Test
    fun `the count is drawn on the icon, and takes the highlight's place`() {
        // An app the client ships no glyph for, so only the marks are painted.
        show(listOf(Tile("none", "None", highlight = true, app = "n")), mapOf("n" to 3))
        assertEquals("the badge", true, painted(badge) > 20)
        assertEquals("THE POINT: no highlight under it", 0, painted(dot))
    }

    @Test
    fun `with nothing unread there is no count, and the highlight stays`() {
        show(listOf(Tile("none", "None", highlight = true, app = "n")), emptyMap())
        assertEquals(0, painted(badge))
        assertEquals("the highlight", true, painted(dot) > 20)
    }

    private class Source(var list: List<MochiNotification>) : MenuSource {
        override val count = MutableStateFlow(1)
        override val readings = MutableStateFlow(0)
        override fun follow() {}
        override suspend fun recount() {}
        override suspend fun person() = Person("p1", "Ada")
        override suspend fun accent(identity: String): String? = null
        override suspend fun unread() = list
        override suspend fun read(id: String) {}
        override suspend fun readAll() {}
        override suspend fun categories(): List<NotificationCategory> = emptyList()
        override suspend fun topic(notification: MochiNotification): NotificationTopic? = null
        override suspend fun categorise(notification: MochiNotification, category: String?) {}
    }

    @Test
    fun `the home screen counts anew as notifications come and go with its menu closed`() {
        val api = object : HomeApi {
            override suspend fun icons(data: Boolean) = Response.success(
                IconsResponse(listOf(Icon(id = "c", name = "Chat", link = "chat"), Icon(id = "f", name = "Feeds", link = "feeds"))),
            )
            override suspend fun style(person: String): Response<ApiResponse<Style>> = error("not asked")
        }
        val source = Source(listOf(notification("1", "c")))
        val home = HomeViewModel(HomeRepository(api, HomeCache(context, Gson()), SessionManager(context)))
        val menu = HomeMenuViewModel(source)
        rule.setContent {
            HomeScreen(onOpenNotifications = {}, onLogout = {}, onOpenLink = {}, onManageCategories = {}, viewModel = home, menu = menu)
        }
        fun settle() {
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
        }
        rule.waitUntil(5_000) { home.state.value.grid != null }
        settle()
        rule.onNodeWithText("Chat").assert(saysNothing)

        source.readings.value = 1
        settle()
        rule.onNodeWithText("Chat").assert(says("1 unread notification"))

        // Chat's was read as Feeds' arrived: the total is 1 still.
        source.list = listOf(notification("2", "f"))
        source.readings.value = 2
        settle()
        rule.onNodeWithText("Chat").assert(saysNothing)
        rule.onNodeWithText("Feeds").assert(says("1 unread notification"))
    }
}
