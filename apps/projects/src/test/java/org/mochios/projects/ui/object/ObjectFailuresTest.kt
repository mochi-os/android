// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.os.Looper
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.android.ui.components.CommentDrafts
import org.mochios.android.ui.components.LoadState
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.projects.R
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.model.ProjectObject
import org.mochios.projects.repository.ProjectsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.mochios.android.R as MochiR

/**
 * An item's comments or files that fail to load say so with a retry, rather
 * than passing for an item with none; once read, a later failure leaves them
 * as they were.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h1600dp")
class ObjectFailuresTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var socket: MochiWebSocket

    /** Whether the comments and the files fail, and how often each has been asked for. */
    @Volatile private var failing = true
    private val comments = AtomicInteger()
    private val files = AtomicInteger()

    private val retry = context.getString(MochiR.string.common_retry)

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun failed(reason: String) = MockResponse().setResponseCode(502).setBody("""{"error": "$reason"}""")

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?")) {
                    "/projects/p1/-/objects/o1" -> ok("""{"object": {"id": "o1", "project": "p1"}}""")
                    "/projects/p1/-/objects/o1/comments" -> {
                        comments.incrementAndGet()
                        if (failing) failed("The comments are away") else ok("""{"comments": []}""")
                    }
                    "/projects/p1/-/objects/o1/attachments" -> {
                        files.incrementAndGet()
                        if (failing) failed("The files are away") else ok("""{"attachments": []}""")
                    }
                    "/_/websocket" -> MockResponse().setResponseCode(404)
                    else -> ok("{}")
                }
        }
        server.start()
    }

    @After
    fun end() {
        socket.disconnectAll()
        server.shutdown()
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun open(): ObjectDetailViewModel {
        val base = server.url("/").toString().trimEnd('/')
        val session = SessionManager(context)
        runBlocking { session.setServerUrl(base) }
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base
            override suspend fun token(app: String): String? = null
            override suspend fun invalidate(app: String) {}
        })
        val model = ObjectDetailViewModel(ProjectsRepository(api, FileStore(context), context, session), session, socket)
        model.loadWithInitialObject("p1", "o1", ProjectObject(id = "o1", project = "p1"))
        return model
    }

    private fun reason(load: LoadState): String? = ((load as? LoadState.Failed)?.error as? MochiError.ServerError)?.message

    @Test
    fun `comments that fail to load say why with a retry, which reads them`() {
        val model = open()
        rule.setContent {
            val state by model.uiState.collectAsState()
            CommentsTab(
                comments = state.comments,
                currentUserId = null,
                projectId = "p1",
                drafts = CommentDrafts(),
                target = "o1",
                onCreateComment = { _, _, _ -> },
                resolveFileName = { "" },
                onUpdateComment = { _, _ -> },
                onDeleteComment = {},
                load = state.commentsLoad,
                onRetry = model::loadComments,
            )
        }
        until { model.uiState.value.commentsLoad is LoadState.Failed }
        rule.onNodeWithText("The comments are away").assertIsDisplayed()
        rule.onNodeWithText(context.getString(R.string.projects_comment_empty)).assertDoesNotExist()
        failing = false
        rule.onNodeWithText(retry).performClick()
        until { model.uiState.value.commentsLoad == LoadState.Idle }
        rule.onNodeWithText("The comments are away").assertDoesNotExist()
        rule.onNodeWithText(context.getString(R.string.projects_comment_empty)).assertIsDisplayed()
    }

    @Test
    fun `files that fail to load say why with a retry, to a reader who may not add any too`() {
        val model = open()
        rule.setContent {
            val state by model.uiState.collectAsState()
            AttachmentsSection(
                attachments = state.attachments,
                projectId = "p1",
                upload = null,
                onAddAttachments = null,
                onDeleteAttachment = null,
                load = state.attachmentsLoad,
                onRetry = model::loadAttachments,
            )
        }
        until { model.uiState.value.attachmentsLoad is LoadState.Failed }
        rule.onNodeWithText("The files are away").assertIsDisplayed()
        rule.onNodeWithText(context.getString(R.string.projects_attachment_empty)).assertDoesNotExist()
        failing = false
        rule.onNodeWithText(retry).performClick()
        until { model.uiState.value.attachmentsLoad == LoadState.Idle }
        rule.onNodeWithText("The files are away").assertDoesNotExist()
    }

    @Test
    fun `once read, a later failure leaves the comments and files as they were`() {
        failing = false
        val model = open()
        until { model.uiState.value.run { commentsLoad == LoadState.Idle && attachmentsLoad == LoadState.Idle } }
        failing = true
        model.loadComments()
        model.loadAttachments()
        until { comments.get() == 2 && files.get() == 2 }
        val settled = System.currentTimeMillis() + 300
        until { System.currentTimeMillis() > settled }
        assertEquals(LoadState.Idle, model.uiState.value.commentsLoad)
        assertEquals(LoadState.Idle, model.uiState.value.attachmentsLoad)
    }

    @Test
    fun `an item opened again after a failure starts afresh`() {
        val model = open()
        until { model.uiState.value.run { commentsLoad is LoadState.Failed && attachmentsLoad is LoadState.Failed } }
        assertEquals("The comments are away", reason(model.uiState.value.commentsLoad))
        assertEquals("The files are away", reason(model.uiState.value.attachmentsLoad))
        failing = false
        model.loadWithInitialObject("p1", "o1", ProjectObject(id = "o1", project = "p1"))
        assertTrue(model.uiState.value.commentsLoad == LoadState.Loading)
        until { model.uiState.value.run { commentsLoad == LoadState.Idle && attachmentsLoad == LoadState.Idle } }
    }
}
