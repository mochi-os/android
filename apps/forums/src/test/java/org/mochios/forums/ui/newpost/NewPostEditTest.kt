// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.newpost

import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.forums.api.ForumsApi
import org.mochios.forums.repository.ForumsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.mochios.android.R as MochiR

/**
 * Editing a post: the form is the post's only once the post has been read,
 * and saving sends only what the editor changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewPostEditTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: ForumsRepository

    /** Whether the server refuses to read the post. */
    @Volatile private var down = false

    /** How many new posts the server fails before taking one. */
    @Volatile private var lost = 0

    /** Whether the post read for an edit has no words, a link post's way. */
    @Volatile private var bodyless = false

    /** Each request's path and body. */
    private val requests = ConcurrentLinkedQueue<Pair<String, String>>()

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                requests.add(path to request.body.readUtf8())
                return when (path) {
                    "/forums/f1/-/p1" ->
                        if (down) {
                            MockResponse().setResponseCode(500).setBody("""{"error": "down"}""")
                        } else {
                            ok(
                                """{"forum": {"id": "f1"}, "post": {"id": "p1", "forum": "f1", "title": "Old title", "body": "${if (bodyless) "" else "Body"}",""" +
                                    """ "url": "https://there.example/a", "sensitive": 1, "language": "fr",""" +
                                    """ "attachments": [{"id": "a1", "name": "one.png", "type": "image/png", "caption": ""},""" +
                                    """ {"id": "a2", "name": "two.png", "type": "image/png", "caption": ""}]}, "comments": []}""",
                            )
                        }
                    "/forums/f1/-/p1/edit" -> ok("{}")
                    "/forums/-/post/create" ->
                        if (lost > 0) {
                            lost -= 1
                            MockResponse().setResponseCode(502).setBody("""{"error": "Lost"}""")
                        } else {
                            ok("""{"id": "p2", "forum": "f1"}""")
                        }
                    "/forums/f1/-/members/search" ->
                        MockResponse().setResponseCode(403).setBody("""{"error": "Not allowed"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/forums/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ForumsApi::class.java)
        repository = ForumsRepository(api, FileStore(context), context, SessionManager(context))
    }

    @After
    fun end() {
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /** Runs the screen and the main thread until [done]; the main thread's clock moves on each turn. */
    private fun wait(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!done()) {
            rule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out; requests ${requests.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    private fun settle() {
        repeat(10) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    private fun sent(path: String): String? = requests.lastOrNull { it.first == path }?.second

    private fun part(body: String, name: String): String? =
        Regex("name=\"$name\"\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r]*)\\r\\n").find(body)?.groupValues?.get(1)

    private fun edit() = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1", "postId" to "p1")), repository)

    // A post whose answer was lost was most likely made: sent again, it goes
    // under the same id, so the server answers with it, not a second.
    @Test
    fun `a new post sent again after a failed send goes under the same id`() {
        lost = 1
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        model.setTitle("A title")
        model.setBody("A body")
        model.submit()
        until { model.uiState.value.error != null }
        settle()
        model.submit()
        until { model.uiState.value.postSuccess }
        val ids = requests.filter { it.first == "/forums/-/post/create" }.map { part(it.second, "id") }
        assertEquals("two sends", 2, ids.size)
        assertTrue("an id went with the post", ids[0].orEmpty().matches(Regex("^[0-9a-f]{32}$")))
        assertEquals("THE POINT: the resend carries the first send's id", ids[0], ids[1])
    }

    @Test
    fun `a new post sent again once the first is taken goes under a new id`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        model.setTitle("A title")
        model.setBody("A body")
        model.submit()
        until { model.uiState.value.postSuccess }
        settle()
        model.submit()
        until { requests.count { it.first == "/forums/-/post/create" } == 2 }
        settle()
        val ids = requests.filter { it.first == "/forums/-/post/create" }.map { part(it.second, "id") }
        assertTrue("THE POINT: the second is a post of its own", ids[0] != ids[1])
    }

    @Test
    fun `an edit whose post failed to come sends nothing`() {
        down = true
        val model = edit()
        until { model.uiState.value.original is Original.Failed }
        model.setTitle("New title")
        model.setBody("New body")
        model.submit()
        settle()
        assertNull("THE POINT: no edit goes over a post never read", sent("/forums/f1/-/p1/edit"))
        assertFalse(model.uiState.value.postSuccess)
    }

    @Test
    fun `an edit whose post came on a retry is sent`() {
        down = true
        val model = edit()
        until { model.uiState.value.original is Original.Failed }
        down = false
        model.retry()
        until { model.uiState.value.original is Original.Loaded }
        model.setTitle("New title")
        model.submit()
        until { model.uiState.value.postSuccess }
        val body = sent("/forums/f1/-/p1/edit")!!
        assertEquals("New title", part(body, "title"))
        assertEquals("""["a1","a2"]""", part(body, "order"))
    }

    @Test
    fun `an edit sends only the marks the editor changed`() {
        val model = edit()
        until { model.uiState.value.original is Original.Loaded }
        assertTrue(model.sensitive.value)
        model.setTitle("New title")
        model.setLanguage("de")
        model.submit()
        until { model.uiState.value.postSuccess }
        val body = sent("/forums/f1/-/p1/edit")!!
        assertEquals("de", part(body, "language"))
        assertNull("THE POINT: the link as it was is not sent", part(body, "url"))
        assertNull("nor the sensitive mark", part(body, "sensitive"))
    }

    @Test
    fun `an edit whose post failed to come shows the failure with a retry in place of the form`() {
        down = true
        val model = edit()
        rule.setContent { NewPostScreen(onBack = {}, onPostCreated = { _, _ -> }, viewModel = model) }
        wait { model.uiState.value.original is Original.Failed }
        rule.waitForIdle()
        rule.onAllNodesWithText(context.getString(org.mochios.forums.R.string.forums_post_title_field)).assertCountEquals(0)
        model.setTitle("New title")
        model.setBody("New body")
        rule.waitForIdle()
        rule.onNode(hasText(context.getString(MochiR.string.common_save)) and hasClickAction()).assertIsNotEnabled()
        down = false
        rule.onNodeWithText(context.getString(MochiR.string.common_retry)).performClick()
        wait { model.uiState.value.original is Original.Loaded }
        rule.waitForIdle()
        rule.onAllNodesWithText(context.getString(org.mochios.forums.R.string.forums_post_title_field)).assertCountEquals(1)
    }

    @Test
    fun `an edit of a link post with no words is saved`() {
        bodyless = true
        val model = edit()
        rule.setContent { NewPostScreen(onBack = {}, onPostCreated = { _, _ -> }, viewModel = model) }
        wait { model.uiState.value.original is Original.Loaded }
        wait { model.canSubmit.value }
        rule.waitForIdle()
        rule.onNode(hasText(context.getString(MochiR.string.common_save)) and hasClickAction()).assertIsEnabled()
        model.setTitle("New title")
        model.submit()
        until { model.uiState.value.postSuccess }
        assertEquals("THE POINT: the edit of a post with no words is sent", "New title", part(sent("/forums/f1/-/p1/edit")!!, "title"))
    }

    @Test
    fun `a new post of a link alone is sent, and one of a title alone is not`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        model.setTitle("A title")
        settle()
        assertFalse("a title alone carries nothing", model.canSubmit.value)
        model.submit()
        settle()
        assertNull("and is not sent", sent("/forums/-/post/create"))
        model.setLink("https://there.example/a")
        until { model.canSubmit.value }
        model.submit()
        until { model.uiState.value.postSuccess }
        assertEquals("THE POINT: a post of a link and no words is sent", "", part(sent("/forums/-/post/create")!!, "body"))
    }

    @Test
    fun `a refused mention search reaches the field instead of reading as no one found`() {
        val failure = runCatching { kotlinx.coroutines.runBlocking { edit().searchMembers("al") } }.exceptionOrNull()
        assertTrue("THE POINT: the search's refusal is thrown, got $failure", failure != null)
    }
}
