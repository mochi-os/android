// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.api

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Signing out takes the session, every app token and the phone's synced
 * contacts and calendars, so only a 401 about this session may do it: core's
 * own, or one core confirms. An app relaying a peer server's 401 must not.
 */
class InvalidationTest {
    private lateinit var server: MockWebServer
    private val answers = mutableMapOf<String, MockResponse>()

    /** What runs as the server takes each path, before it answers: an account switched meanwhile. */
    private val taking = mutableMapOf<String, () -> Unit>()

    /** The session held, which the cookie jar attaches as each request is sent. */
    @Volatile private var held: String? = "s1"

    /** Runs as the jar attaches the session, before it reads [held]. */
    @Volatile private var attaching: () -> Unit = {}

    private var cleared = 0

    /** The sessions the interceptor asked to clear, judged dead. */
    private val judged = mutableListOf<String>()

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.substringBefore('?')
                taking[path]?.invoke()
                return answers[path] ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    /** The session held, attached as [SessionManager.cookieJar][org.mochios.android.auth.SessionManager.cookieJar] attaches it: below every interceptor. */
    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {}

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            attaching()
            val session = held ?: return emptyList()
            return listOf(Cookie.Builder().domain(url.host).path("/").name("session").value(session).build())
        }
    }

    /** Clears as [SessionManager.clearIfHeld][org.mochios.android.auth.SessionManager.clearIfHeld] does: only the session judged, while it is held. */
    private fun client() = OkHttpClient.Builder()
        .addInterceptor(invalidationInterceptor(clear = { dead ->
            judged += dead
            if (held == dead) {
                cleared++
                held = null
            }
        }))
        .cookieJar(jar)
        .build()

    private fun call(path: String): Pair<Int, String> =
        client().newCall(
            Request.Builder().url(server.url(path)).header("Authorization", "Bearer app-token").build()
        ).execute().use { response -> response.code to response.body.string() }

    private fun requests(): List<RecordedRequest> =
        generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.toList()

    @Test
    fun `a peer's 401 relayed by an app keeps the session, once core says it lives`() {
        answers["/forums/f1/-/view"] = json(401, """{"error": "Not signed in there"}""")
        answers["/_/identity"] = json(200, """{"user": {"status": "active"}}""")
        val (code, body) = call("/forums/f1/-/view")
        assertEquals(0, cleared)
        assertEquals("the request's own error reaches its caller", 401, code)
        assertEquals("""{"error": "Not signed in there"}""", body)
        val asked = requests()
        assertEquals(listOf("/forums/f1/-/view", "/_/identity"), asked.map { it.path })
        assertNull("core is asked about the session alone", asked[1].getHeader("Authorization"))
        assertEquals("GET", asked[1].method)
    }

    // An app relaying a peer's answer can carry core's code in its body.
    @Test
    fun `core's code in an app's answer is put to core too`() {
        answers["/forums/f1/-/view"] = json(401, """{"error": "authentication_required"}""")
        answers["/_/identity"] = json(200, """{"user": {"status": "active"}}""")
        call("/forums/f1/-/view")
        assertEquals(0, cleared)
    }

    @Test
    fun `core's own 401 signs out`() {
        answers["/_/token"] = json(401, """{"error": "authentication_required", "message": "Sign in"}""")
        call("/_/token")
        assertEquals(1, cleared)
        assertEquals("nothing more to ask", listOf("/_/token"), requests().map { it.path })
    }

    @Test
    fun `a 401 core confirms signs out`() {
        answers["/feeds/-/list"] = json(401, """{"error": "authentication_required"}""")
        answers["/_/identity"] = json(401, """{"error": "authentication_required", "message": "Sign in"}""")
        call("/feeds/-/list")
        assertEquals(1, cleared)
    }

    @Test
    fun `an identity read that does not answer keeps the session`() {
        answers["/feeds/-/list"] = json(401, """{"error": "x"}""")
        answers["/_/identity"] = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
        call("/feeds/-/list")
        assertEquals(0, cleared)
    }

    @Test
    fun `an HTML 401 is a portal's, not core's`() {
        answers["/feeds/-/list"] = MockResponse().setResponseCode(401).setHeader("Content-Type", "text/html").setBody("<html>")
        call("/feeds/-/list")
        assertEquals(0, cleared)
        assertEquals(listOf("/feeds/-/list"), requests().map { it.path })
    }

    @Test
    fun `a session that changed meanwhile is not the one cleared`() {
        answers["/_/token"] = json(401, """{"error": "authentication_required"}""")
        taking["/_/token"] = { held = "s2" }
        call("/_/token")
        assertEquals("THE POINT: the session the request rode is the one put to the sign-out", listOf("s1"), judged)
        assertEquals(0, cleared)
    }

    // Another account switched to as the request set out, its session the
    // one the jar attached, and the first back before the 401 was judged:
    // read as the request set out, the first account's session was judged by
    // a 401 about the other's, and signed out.
    @Test
    fun `a 401 is judged against the session the request was sent with`() {
        answers["/_/token"] = json(401, """{"error": "authentication_required"}""")
        attaching = { if (held == "s1") held = "s2" }
        taking["/_/token"] = { held = "s1" }
        call("/_/token")
        assertEquals("sent with the other's", "session=s2", requests().single().getHeader("Cookie"))
        assertEquals("THE POINT: the session sent is the one judged", listOf("s2"), judged)
        assertEquals("and the first account's stays", "s1", held)
        assertEquals(0, cleared)
    }

    // Another account switched to while the request was out, its session the
    // one the jar attached to the identity read, and the first back before
    // the read was answered: core's word on the other's session signed the
    // first out.
    @Test
    fun `core's word on another session says nothing of the one the request rode`() {
        answers["/feeds/-/list"] = json(401, """{"error": "Not signed in there"}""")
        answers["/_/identity"] = json(401, """{"error": "authentication_required", "message": "Sign in"}""")
        taking["/feeds/-/list"] = { held = "s2" }
        taking["/_/identity"] = { held = "s1" }
        call("/feeds/-/list")
        val asked = requests()
        assertEquals(listOf("/feeds/-/list", "/_/identity"), asked.map { it.path })
        assertEquals("the identity read rode the other's", "session=s2", asked[1].getHeader("Cookie"))
        assertEquals("THE POINT: no session is judged dead", emptyList<String>(), judged)
        assertEquals("and the first account's stays", "s1", held)
    }

    @Test
    fun `no 401, no question`() {
        answers["/feeds/-/list"] = json(200, """{"data": []}""")
        call("/feeds/-/list")
        assertEquals(listOf("/feeds/-/list"), requests().map { it.path })
    }
}
