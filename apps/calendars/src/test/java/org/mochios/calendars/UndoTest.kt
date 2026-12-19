// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.repository.EventChangedException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.URLDecoder

/**
 * What the editor's Undo needs from a delete: the server cuts the occurrence,
 * or the ones from it on, out of the series, and answers the series it left,
 * to write the original back over, or nothing when the whole event went; and
 * the way back held for the calendar to take once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UndoTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: CalendarsRepository

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/calendars/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        repository = CalendarsRepository(
            retrofit.create(CalendarsApi::class.java),
            retrofit.create(MenuApi::class.java),
            FileStore(RuntimeEnvironment.getApplication()),
            RuntimeEnvironment.getApplication(),
        )
    }

    @After
    fun stop() = server.shutdown()

    /** The series as the server answers it, at [etag]. */
    private fun series(etag: String) = MockResponse().setBody(
        """{"data": {"event": {"id": "e1", "calendar": "c1", "etag": "$etag", "recurring": true, "components": []}}}""",
    )

    /** The form fields of a request's body, decoded. */
    private fun fields(body: String) = body.split('&').associate { pair ->
        val (key, value) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        key to URLDecoder.decode(value, "UTF-8")
    }

    @Test
    fun `deleting one occurrence sends its scope and place, and answers the series it left`() = runBlocking {
        server.enqueue(series("b"))
        val changed = repository.deleteEvent("e1", "a", "one", 1_790_676_000, "20261006T023000", "Europe/London")
        assertEquals("e1", changed!!.id)
        assertEquals("b", changed.etag)
        val sent = fields(server.takeRequest().body.readUtf8())
        assertEquals(
            mapOf(
                "event" to "e1", "etag" to "a", "scope" to "one", "occurrence" to "1790676000",
                "given" to "20261006T023000", "timezone" to "Europe/London",
            ),
            sent,
        )
    }

    @Test
    fun `deleting the whole event sends no scope, and answers nothing`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"data": {}}"""))
        assertNull(repository.deleteEvent("e1", "a"))
        assertEquals(mapOf("event" to "e1", "etag" to "a"), fields(server.takeRequest().body.readUtf8()))
    }

    @Test
    fun `a delete the server answers with no event of its own answers none`() = runBlocking {
        // From the first occurrence on, nothing of the series is left.
        server.enqueue(MockResponse().setBody("""{"data": {"event": {"id": ""}}}"""))
        assertNull(repository.deleteEvent("e1", "a", "following", 1_790_071_200))
    }

    @Test
    fun `a delete over the event as the editor read it is refused when it changed since`() = runBlocking {
        // The etag read is all the editor sends, and a 412 is the editor's to
        // answer with Reload rather than a write over the change.
        server.enqueue(MockResponse().setResponseCode(412).setBody("""{"error": "changed"}"""))
        val one = runCatching { repository.deleteEvent("e1", "a", "one", 1_790_676_000) }
        assertTrue(one.exceptionOrNull() is EventChangedException)
        assertEquals("THE POINT: nothing read again behind the editor's back", 1, server.requestCount)
    }

    @Test
    fun `the way back from a delete is taken once`() {
        var restored = 0
        repository.deleted { restored++ }
        val back = repository.restoring()
        assertNotNull(back)
        runBlocking { back!!() }
        assertEquals(1, restored)
        assertNull(repository.restoring())
    }
}
