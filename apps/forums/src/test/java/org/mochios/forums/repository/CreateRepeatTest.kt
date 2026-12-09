// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.
package org.mochios.forums.repository

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.forums.api.ForumsApi
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * A create carries the id it is made under (Resend), so a resend after a lost
 * answer finds what the first made rather than making it twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CreateRepeatTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: ForumsRepository

    @Before
    fun begin() {
        server = MockWebServer()
        server.start()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/forums/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ForumsApi::class.java)
        repository = ForumsRepository(api, FileStore(context), context, SessionManager(context))
    }

    @After
    fun end() = server.shutdown()

    @Test
    fun `a post is sent under the id it is given`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data": {"id": "p9", "forum": "f1"}}"""))
        repository.createPostFromUris(forumId = "f1", title = "Title", body = "Hello", uris = emptyList(), id = "a".repeat(32))
        val sent = server.takeRequest().body.readUtf8()
        assertTrue("THE POINT: the id goes with the post", sent.contains("name=\"id\"") && sent.contains("a".repeat(32)))
    }

    @Test
    fun `a comment is sent under the id it is given`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data": {"id": "c9"}}"""))
        repository.createCommentFromUris(forumId = "f1", postId = "p1", body = "Hello", uris = emptyList(), id = "b".repeat(32))
        val sent = server.takeRequest().body.readUtf8()
        assertTrue("THE POINT: the id goes with the comment", sent.contains("name=\"id\"") && sent.contains("b".repeat(32)))
    }

    @Test
    fun `a create given no id sends none`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data": {"id": "c9"}}"""))
        repository.createCommentFromUris(forumId = "f1", postId = "p1", body = "Hello", uris = emptyList())
        assertFalse(server.takeRequest().body.readUtf8().contains("name=\"id\""))
    }
}
