// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.ui.invitations

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.people.api.PeopleApi
import org.mochios.people.repository.PeopleRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Accept all, left while an invitation is accepted: the batch took the
 * cancellation for that invitation failing, went on to the others, and said
 * the batch had partly failed once the screen was gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatchLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: PeopleRepository
    private val listening = mutableListOf<Job>()

    /** Counted down as the first acceptance reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the first acceptance's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty().substringAfter("/people/").substringBefore("?")) {
                    "-/contacts" -> ok(
                        """{"contacts": [], "sent": [], "received": [
                            {"id": "p1", "name": "Ada", "direction": "from"},
                            {"id": "p2", "name": "Grace", "direction": "from"}]}""",
                    )
                    "-/contacts/photos" -> ok("""{"changed": 0}""")
                    "-/preferences/get" -> ok("""{"policy": "notify"}""")
                    "-/friends/accept" -> {
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        ok("{}")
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
        listening.forEach { it.cancel() }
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

    /** Clears [model], as leaving its screen does: its scope is cancelled, with whatever it waits on. */
    private fun clear(model: ViewModel) {
        val store = ViewModelStore()
        ViewModelProvider(store, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = model as T
        })[model.javaClass]
        store.clear()
    }

    @Test
    fun `accept all left part way says nothing`() {
        val model = InvitationsViewModel(repository)
        until { model.uiState.value.received.size == 2 && !model.uiState.value.isLoading }
        val events = Collections.synchronizedList(mutableListOf<InvitationsEvent>())
        listening += CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        model.acceptAll()
        until { reached.count == 0L }
        clear(model)
        gate.countDown()
        val end = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertEquals("THE POINT: no outcome said once left", emptyList<InvitationsEvent>(), events.toList())
    }
}
