// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.calendars

import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.calendars.api.CalendarsApi
import org.mochios.calendars.api.MenuApi
import org.mochios.calendars.model.Calendar
import org.mochios.calendars.repository.CalendarsRepository
import org.mochios.calendars.storage.VisibilityStore
import org.mochios.calendars.ui.calendar.CalendarViewModel
import org.mochios.calendars.ui.calendar.Tally
import org.mochios.calendars.ui.editor.EventEditViewModel
import org.mochios.calendars.ui.editor.Scope
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A calendar screen left while a request or a file's copy waits: the
 * cancellation was taken for a failure, so the screen went on to show itself
 * loaded, or said a failure, once gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreensLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private lateinit var repository: CalendarsRepository

    /** Answers by path under `/calendars/`; 404 otherwise. */
    private val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    /** Counted down as the held request, or the held copy, begins. */
    private val reached = CountDownLatch(1)

    /** Holds the held request's answer, or the held copy, until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        AppContext.set(context)
        VisibilityStore.hidden(context, emptySet())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringAfter("/calendars/").substringBefore("?")
                return routes[path]?.invoke(request) ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
        data("-/calendars", """{"calendars": [{"id": "c1", "name": "Home", "default": true}, {"id": "c2", "name": "Work"}]}""")
        data("-/preferences/get", """{"preferences": {}}""")
        data("-/events/bounds", """{"first": 0, "last": 0, "endless": false}""")
        data("-/events", """{"instances": [], "truncated": false}""")
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/calendars/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        repository = CalendarsRepository(
            retrofit.create(CalendarsApi::class.java),
            retrofit.create(MenuApi::class.java),
            FileStore(context),
            context,
        )
    }

    @After
    fun end() {
        gate.countDown()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun data(path: String, json: String) {
        routes[path] = { ok(json) }
    }

    /** Holds the answer to [path] until the test lets it go. */
    private fun hold(path: String, json: String) {
        routes[path] = {
            reached.countDown()
            gate.await(5, TimeUnit.SECONDS)
            ok(json)
        }
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Clears [model], as leaving its screen does, once the held request has begun, then lets it go. */
    private fun leave(model: ViewModel) {
        until { reached.count == 0L }
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
        gate.countDown()
        val end = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
    }

    // The copy's cancellation was taken for a file that could not be read:
    // the import's dialog closed and "unreadable" was said.
    @Test
    fun `an import left while its file is copied neither closes nor says the file is unreadable`() {
        val picked = Uri.parse("content://org.mochios.picked/leaving.ics")
        shadowOf(context.contentResolver).registerInputStream(picked, object : InputStream() {
            private var given = false

            override fun read(): Int {
                if (given) return -1
                reached.countDown()
                gate.await(5, TimeUnit.SECONDS)
                given = true
                return 'B'.code
            }
        })
        val model = CalendarViewModel(context, repository, London)
        until { !model.uiState.value.isLoading }
        model.import(Calendar(id = "c1", name = "Home", default = true), picked)
        leave(model)
        assertEquals("THE POINT: the import is left as it was", Tally(calendar = "c1", name = "Home"), model.importing.value)
    }

    // The copy ran to its end, but the import, cancelled meanwhile, was
    // thrown the cancellation instead of the file, and nothing deleted it.
    @Test
    fun `an import left while its file is copied leaves no copy in the cache`() {
        val picked = Uri.parse("content://org.mochios.picked/staged.ics")
        shadowOf(context.contentResolver).registerInputStream(picked, object : InputStream() {
            private var given = false

            override fun read(): Int {
                if (given) return -1
                reached.countDown()
                gate.await(5, TimeUnit.SECONDS)
                given = true
                return 'B'.code
            }
        })
        val model = CalendarViewModel(context, repository, London)
        until { !model.uiState.value.isLoading }
        val before = cached()
        model.import(Calendar(id = "c1", name = "Home", default = true), picked)
        leave(model)
        assertEquals("THE POINT: no copy is left in the cache", before, cached())
    }

    // The create's cancellation was mapped as a failure and said over the
    // editor once gone.
    @Test
    fun `a new event created as the editor is left says no failure`() {
        hold("-/events/create", """{"event": {"id": "e2", "calendar": "c1", "etag": "b", "recurring": false, "components": []}}""")
        val model = EventEditViewModel(context, repository, London, SavedStateHandle())
        until { !model.uiState.value.isLoading }
        model.title("Stand-up")
        model.create()
        leave(model)
        assertNull("THE POINT: no failure said once left", model.uiState.value.error)
        assertTrue("nothing written over the create in flight", model.uiState.value.isSaving)
    }

    @Test
    fun `a new event's editor left while the preferences are read shows no form`() {
        hold("-/preferences/get", """{"preferences": {}}""")
        val model = EventEditViewModel(context, repository, London, SavedStateHandle())
        leave(model)
        assertTrue("THE POINT: no form shown once left", model.uiState.value.isLoading)
    }

    // An occurrence moved to another calendar whose series could not be
    // written, left while its copy is taken back: the series' failure was
    // said over the editor once gone.
    @Test
    fun `an occurrence moved as the editor is left says no failure`() {
        data(
            "-/events/get",
            """{"event": {"id": "e1", "calendar": "c1", "etag": "a", "recurring": true, "components": [
                {"name": "VEVENT", "properties": [
                    {"name": "UID", "params": {}, "value": "uid-1"},
                    {"name": "SUMMARY", "params": {}, "value": "Stand-up"},
                    {"name": "DTSTART", "params": {}, "value": "20261002T100000Z"},
                    {"name": "DTEND", "params": {}, "value": "20261002T110000Z"},
                    {"name": "RRULE", "params": {}, "value": "FREQ=DAILY"}
                ], "components": []}
            ]}}""",
        )
        data("-/events/create", """{"event": {"id": "e2", "calendar": "c2", "etag": "b", "recurring": false, "components": []}}""")
        routes["-/events/update"] = { MockResponse().setResponseCode(500).setBody("""{"error": "down"}""") }
        hold("-/events/delete", """{}""")
        val model = EventEditViewModel(context, repository, London, SavedStateHandle(mapOf("event" to "e1", "occurrence" to "1791021600")))
        until { !model.uiState.value.isLoading && model.uiState.value.title == "Stand-up" }
        model.calendar("c2")
        model.save()
        model.scope(Scope.ONE)
        leave(model)
        assertNull("THE POINT: no failure said once left", model.uiState.value.error)
        assertTrue("nothing written over the save in flight", model.uiState.value.isSaving)
    }

    // Every file under the cache: a picked file is staged in a directory of its own.
    private fun cached(): Set<String> =
        context.cacheDir.walk().filter { file -> file.isFile }.map { file -> file.relativeTo(context.cacheDir).path }.toSet()
}
