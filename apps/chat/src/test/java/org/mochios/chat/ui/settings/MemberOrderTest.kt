// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.chat.ui.settings

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.chat.api.ChatApi
import org.mochios.chat.model.ChatDetail
import org.mochios.chat.model.ChatMember
import org.mochios.chat.repository.ChatRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The settings screen's members as the web has them: listed you first, then
 * everyone else by name, whatever order the server sends them in; and someone
 * added to a chat between two joining a group of the three instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1600dp")
class MemberOrderTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringAfter("/chat/").substringBefore("?")
                if (path == "-/create" || path.endsWith("/-/member/add")) {
                    posted += path to request.body.readUtf8()
                }
                return when (path) {
                    "c1/-/view" -> MockResponse().setBody(
                        """{"data": {"chat": {"id": "c1", "name": "Team", "status": "active", "members": [
                            {"id": "c", "name": "Carol"}, {"id": "me", "name": "Zed"}, {"id": "b", "name": "bob"}
                        ]}, "identity": "me"}}""",
                    )
                    "p1/-/view" -> MockResponse().setBody(
                        """{"data": {"chat": {"id": "p1", "name": "bob", "status": "active", "pair": 1, "members": [
                            {"id": "me", "name": "Zed"}, {"id": "b", "name": "bob"}
                        ]}, "identity": "me"}}""",
                    )
                    "-/create" -> MockResponse().setBody("""{"data": {"id": "g1", "name": "Trio", "members": []}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun end() = server.shutdown()

    private val posted = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    private fun loaded(chat: String): ChatSettingsViewModel {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/chat/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val model = ChatSettingsViewModel(
            SavedStateHandle(mapOf("chatId" to chat)),
            ChatRepository(retrofit.create(ChatApi::class.java), FileStore(context), context),
        )
        settle { !model.uiState.value.isLoading && model.uiState.value.chat.members.isNotEmpty() }
        return model
    }

    private fun settle(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /**
     * A chat between two takes no third member (#674), as the server holds
     * one: two members, neither relayed from Matrix or XMPP, on no account.
     */
    @Test
    fun `a chat between two is one the settings start a group from`() {
        val me = ChatMember(id = "me", name = "Zed")
        val bob = ChatMember(id = "b", name = "bob")
        fun pair(chat: ChatDetail) = ChatSettingsUiState(chat = chat, identity = "me").pair
        // As the server says: a group left with two is a group still.
        assertFalse(pair(ChatDetail(members = listOf(me, bob), pair = 0)))
        assertTrue(pair(ChatDetail(members = listOf(me, bob), pair = 1)))
        // From a server whose chat app predates it, by the roster.
        assertTrue(pair(ChatDetail(members = listOf(me, bob))))
        assertFalse(pair(ChatDetail(members = listOf(me, bob, ChatMember(id = "c", name = "Carol")))))
        assertFalse(pair(ChatDetail(members = listOf(me, ChatMember(id = "@dave:example.org", name = "Dave", relay = "me")))))
        assertFalse(pair(ChatDetail(members = listOf(me, bob), account = "a1")))
    }

    /**
     * Someone chosen to join a chat between two joins a group of the three,
     * under a name the user gives it, which then opens. (The add dialog is not
     * driven here: under Robolectric, Compose never idles once it is open.)
     */
    @Test
    fun `starting a group from a chat between two makes one of the three`() {
        val model = loaded("p1")
        var opened: String? = null
        model.startGroup("Trio", "c") { opened = it }
        settle { opened != null }
        assertEquals("g1", opened)
        assertEquals(listOf("-/create"), posted.map { it.first })
        val body = java.net.URLDecoder.decode(posted.single().second, "UTF-8")
        assertTrue(body, body.contains("name=Trio") && body.contains("members=b,c"))
    }

    @Test
    fun `you come first, then the other members by name`() {
        val model = loaded("c1")
        rule.setContent { ChatSettingsScreen(onBack = {}, onChatLeft = {}, onChatCreated = {}, viewModel = model) }
        rule.waitForIdle()
        val tops = listOf("Zed", "bob", "Carol").map { name ->
            rule.onNodeWithText(name).fetchSemanticsNode().boundsInRoot.top
        }
        assertEquals(tops.sorted(), tops)
    }
}
