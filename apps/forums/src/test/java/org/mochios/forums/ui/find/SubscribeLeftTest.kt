// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.find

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
import org.junit.Before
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A subscribe left while the server is asked: its cancellation was taken for
 * the subscribe failing, and an error was written over a screen no longer
 * there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SubscribeLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var repository: ForumsRepository

    /** Counted down as the subscribe reaches the server. */
    private val reached = CountDownLatch(1)

    /** Holds the subscribe's answer until the test is done with it. */
    private val gate = CountDownLatch(1)

    /** Set, the next subscribe answers that the server named could not be reached. */
    private val unreachable = AtomicBoolean()

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty().substringAfter("/forums/").substringBefore("?")) {
                    "-/recommendations" -> ok("""{"forums": []}""")
                    "f1/-/subscribe" -> {
                        if (unreachable.getAndSet(false)) {
                            return MockResponse().setResponseCode(502).setBody("""{"error": "The forum's server did not answer"}""")
                        }
                        reached.countDown()
                        gate.await(5, TimeUnit.SECONDS)
                        ok("""{"fingerprint": "f1", "id": "f1"}""")
                    }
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
    fun `a subscribe left while the server is asked shows no error`() {
        subscribeAndLeave(ForumDirectoryItem(id = "f1", key = "f1", name = "Forum"))
    }

    @Test
    fun `a subscribe left while it is tried again without the server's hint shows no error`() {
        unreachable.set(true)
        subscribeAndLeave(ForumDirectoryItem(id = "f1", key = "f1", name = "Forum", server = "https://forums.example"))
    }

    private fun subscribeAndLeave(item: ForumDirectoryItem) {
        val model = FindForumsViewModel(SavedStateHandle(), repository)
        until { !model.uiState.value.isLoading }
        model.subscribe(item)
        until { reached.count == 0L }
        clear(model)
        gate.countDown()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        val state = model.uiState.value
        assertNull("THE POINT: no error once left", state.error)
        assertEquals("nothing written over the subscribe in flight", "f1", state.subscribingKey)
    }
}
