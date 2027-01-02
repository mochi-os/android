// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.feeds.ui.post

import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.android.model.PlaceData
import org.mochios.feeds.api.FeedsApi
import org.mochios.feeds.api.MenuApi
import org.mochios.feeds.model.PostData
import org.mochios.feeds.model.TravellingData
import org.mochios.feeds.repository.FeedsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * A post made at a place shows its map, whatever else it holds, until its
 * writer takes the map away; one being edited keeps it as its author left it,
 * and a place newly chosen starts with its map.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PostMapTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: FeedsRepository

    private val tallinn = PlaceData(name = "Tallinn", lat = 59.4, lon = 24.7)
    private val tartu = PlaceData(name = "Tartu", lat = 58.4, lon = 26.7)

    /** What the post being edited holds beside its text. */
    @Volatile private var stored = ""

    /** Each write's body, by path. */
    private val writes = ConcurrentHashMap<String, String>()

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                if (request.method == "POST") writes[path] = request.body.readUtf8()
                return when (path) {
                    "/feeds/f1/-/post/new" -> ok("""{"feeds": [{"id": "f1", "fingerprint": "f1", "name": "Feed", "owner": 1}]}""")
                    "/feeds/f1/-/p1" -> ok("""{"posts": [{"id": "p1", "feed": "f1", "body": "Stored"$stored}], "permissions": {"manage": true}}""")
                    "/feeds/f1/-/p1/edit" -> ok("""{"success": true}""")
                    else -> if (request.method == "POST") ok("{}") else MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val base = server.url("/").toString().trimEnd('/')
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/feeds/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val session = SessionManager(context)
        runBlocking {
            session.setServerUrl(base)
            session.setBoundAccount("a1")
        }
        repository = FeedsRepository(
            retrofit.create(FeedsApi::class.java),
            retrofit.create(MenuApi::class.java),
            FileStore(context),
            context,
            session,
        )
    }

    @After
    fun end() = server.shutdown()

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    /** Runs the main thread until [done]; an assertion fails if it never is. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out")
            Thread.sleep(10)
        }
    }

    private fun file(name: String): Uri = Uri.fromFile(File(context.cacheDir, name).apply { writeText("x") })

    private fun compose() = CreatePostViewModel(SavedStateHandle(mapOf("feedId" to "f1")), repository, context)

    private fun edit(): CreatePostViewModel =
        CreatePostViewModel(SavedStateHandle(mapOf("feedId" to "f1", "postId" to "p1")), repository, context)
            .also { model -> until { model.edit.value is EditState.Loaded } }

    private fun shown(model: CreatePostViewModel): Boolean {
        shadowOf(Looper.getMainLooper()).idle()
        return model.map.value
    }

    /** The data the post is sent with. */
    private fun sent(model: CreatePostViewModel, path: String) = run {
        model.createPost()
        until { writes.keys.any { it.endsWith(path) } }
        val body = writes.entries.first { it.key.endsWith(path) }.value
        val start = body.indexOf("\r\n\r\n", body.indexOf("name=\"data\"")) + 4
        JsonParser.parseString(body.substring(start, body.indexOf("\r\n--", start))).asJsonObject
    }

    @Test
    fun `a post shows its map whatever it holds, which is left unsaid`() {
        val model = compose()
        model.applyCheckin(tallinn)
        model.addAttachments(listOf(file("paper.pdf"), file("photo.jpg"), file("video.mp4")))
        assertTrue(shown(model))
        val checkin = sent(model, "/post/create").getAsJsonObject("checkin")
        assertEquals("Tallinn", checkin["name"].asString)
        assertFalse(checkin.has("map"))
    }

    @Test
    fun `a map taken away is sent as such, the place kept`() {
        val model = compose()
        model.applyTravelling(tallinn, tartu)
        model.setMap(false)
        val travelling = sent(model, "/post/create").getAsJsonObject("travelling")
        assertFalse(travelling["map"].asBoolean)
        assertEquals("Tartu", travelling.getAsJsonObject("destination")["name"].asString)
    }

    @Test
    fun `a place newly chosen starts with its map`() {
        val model = compose()
        model.applyCheckin(tallinn)
        model.setMap(false)
        model.applyCheckin(tartu)
        assertTrue(shown(model))
        model.setMap(false)
        model.applyTravelling(tallinn, tartu)
        assertTrue(shown(model))
    }

    @Test
    fun `a post with nothing but a place is sent`() {
        val model = compose()
        model.applyCheckin(tallinn)
        assertEquals("Tallinn", sent(model, "/post/create").getAsJsonObject("checkin")["name"].asString)
        assertNull(model.error.value)
    }

    @Test
    fun `an edited post keeps its map as it was`() {
        stored = """, "data": {"checkin": {"name": "Tallinn", "lat": 59.4, "lon": 24.7}}"""
        val model = edit()
        model.addAttachments(listOf(file("photo.jpg")))
        assertTrue(shown(model))

        stored = """, "data": {"checkin": {"name": "Tallinn", "lat": 59.4, "lon": 24.7, "map": false}}"""
        val off = edit()
        assertFalse(shown(off))
        assertFalse(sent(off, "/p1/edit").getAsJsonObject("checkin")["map"].asBoolean)
    }

    @Test
    fun `the map above the attachments is taken away and put back there`() {
        val model = compose()
        model.applyCheckin(tallinn)
        rule.setContent { CreatePostScreen(onNavigateBack = {}, viewModel = model) }
        rule.waitForIdle()
        rule.onNodeWithTag("map").assertExists()
        rule.onNodeWithText("Map").assertDoesNotExist()

        rule.onNodeWithContentDescription("Remove").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("map").assertDoesNotExist()
        rule.onNodeWithText("Tallinn").assertExists()
        assertFalse(model.map.value)

        rule.onNodeWithText("Map").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("map").assertExists()
        assertTrue(model.map.value)
    }

    @Test
    fun `a post draws the map its author left on, of a place with coordinates`() {
        assertEquals(tallinn, PostData(checkin = tallinn).checkinOnMap)
        assertNull(PostData(checkin = tallinn.copy(map = false)).checkinOnMap)
        assertNull(PostData(checkin = PlaceData(name = "Nowhere")).checkinOnMap)
        assertNotNull(PostData(travelling = TravellingData(tallinn, tartu)).travellingOnMap)
        assertNull(PostData(travelling = TravellingData(tallinn, tartu, map = false)).travellingOnMap)
        assertNull(PostData(travelling = TravellingData(tallinn, null)).travellingOnMap)
    }
}
