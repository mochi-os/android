// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.groups

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.people.api.PeopleApi
import org.mochios.people.repository.PeopleRepository
import org.mochios.people.util.searchMatches
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A member search overtaken by the next keystroke while its groups are read:
 * the read's cancellation was taken for a failed read, and the old query's
 * people were shown under the new one, with its spinner gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AddMemberSearchTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: PeopleRepository

    /** Counted down as the groups are asked for. */
    private val reached = CountDownLatch(1)

    /** Holds the groups' answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty().substringAfter("/people/").substringBefore("?")) {
                    "-/groups/get" -> ok("""{"group": {"id": "g1", "name": "Team"}, "members": []}""")
                    "-/users/search" -> ok("""{"results": [{"id": "u1", "name": "Ada"}]}""")
                    // A private friend, in no directory; a friend the user
                    // labelled; and a contact who is no friend.
                    "-/contacts" -> ok(
                        """{"contacts": [
                            {"id": "c1", "person": "p9", "friend": true, "name": "José", "directory": ""},
                            {"id": "c2", "person": "p8", "friend": true, "name": "Mum", "directory": "María López"},
                            {"id": "c3", "person": "p7", "friend": false, "name": "Josef", "directory": "Josef"}
                        ]}""",
                    )
                    "-/groups/list" -> {
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        ok("""{"groups": []}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/people/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        repository = PeopleRepository(retrofit.create(PeopleApi::class.java), FileStore(context))
    }

    @After
    fun end() {
        gate.countDown()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `a search overtaken while its groups are read shows nothing of its query`() {
        val model = AddMemberViewModel(SavedStateHandle(mapOf("id" to "g1")), repository)
        model.search("a")
        until { reached.count == 0L }
        model.search("ad")
        // The pause before the new search's request has not passed.
        shadowOf(Looper.getMainLooper()).idle()
        val state = model.state.value
        assertEquals("ad", state.searchQuery)
        assertTrue("THE POINT: the overtaken search's people are not shown", state.searchResults.isEmpty())
        assertTrue("and the new search still reads as searching", state.searchLoading)
    }

    /**
     * Only the directory's people were offered, so a friend whose profile is
     * private, in no directory, could not be added to a group from Android.
     */
    @Test
    fun `a private friend is offered, by the name they go by and without accents`() {
        gate.countDown()
        val model = AddMemberViewModel(SavedStateHandle(mapOf("id" to "g1")), repository)
        model.search("jose")
        until { !model.state.value.searchLoading }
        assertEquals(
            listOf("Ada" to "u1", "José" to "p9"),
            model.state.value.searchResults.map { result -> result.name to result.id },
        )
        model.search("maria lo")
        until { !model.state.value.searchLoading }
        assertEquals(
            "THE POINT: found by the directory's name, shown by the user's label",
            listOf("Ada" to "u1", "Mum" to "p8"),
            model.state.value.searchResults.map { result -> result.name to result.id },
        )
    }

    @Test
    fun `a search matches either case and accent, and a blank one everything`() {
        assertTrue(searchMatches("José", "jose"))
        assertTrue(searchMatches("María López", " MARIA lo "))
        assertTrue(searchMatches("Anyone", "   "))
        assertTrue(!searchMatches("Mum", "maria"))
    }
}
