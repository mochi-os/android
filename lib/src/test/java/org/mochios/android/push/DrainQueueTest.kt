// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.model.WebSocketEvent
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What a socket's opening drains from the server's queue is delivered on the
 * one queue live pushes are, one at a time in order, and acked after.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DrainQueueTest {
    private lateinit var server: MockWebServer
    private val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "deliveries") }
    private val deliveries = executor.asCoroutineDispatcher()

    @Before
    fun begin() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun end() {
        server.shutdown()
        executor.shutdownNow()
    }

    @Test
    fun `drained pushes are delivered on the deliveries queue, then acked`() {
        server.enqueue(
            MockResponse().setBody(
                """{"data": [
                    {"subscription": "s1", "payload": "{\"title\": \"one\"}", "account": "a1", "event": "e1"},
                    {"subscription": "s1", "payload": "{\"title\": \"two\"}", "account": "a1", "event": "e2"}
                ]}"""
            )
        )
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("""{"data": []}"""))
        val delivered = mutableListOf<Pair<String, String>>()
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { _, payload ->
            // The coroutine debugger names the coroutine after the thread.
            delivered += Thread.currentThread().name.substringBefore(" @") to payload
            true
        }
        assertEquals(
            "THE POINT: on the deliveries queue, in order",
            listOf("deliveries" to """{"title": "one"}""", "deliveries" to """{"title": "two"}"""),
            delivered,
        )
        assertEquals("/notifications/-/push/drain", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        val ack = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/notifications/-/push/ack", ack.path)
        val events = JSONArray(URLDecoder.decode(ack.body.readUtf8().removePrefix("events="), "UTF-8"))
        assertEquals(listOf("e1", "e2"), (0 until events.length()).map { i -> events.getJSONObject(i).getString("event") })
    }

    @Test
    fun `a drain names the device and acks only what this phone delivered`() {
        server.enqueue(
            MockResponse().setBody(
                """{"data": [
                    {"subscription": "mine", "payload": "{\"title\": \"one\"}", "account": "a1", "event": "e1"},
                    {"subscription": "theirs", "payload": "{\"title\": \"two\"}", "account": "a2", "event": "e2"}
                ]}"""
            )
        )
        server.enqueue(MockResponse().setBody("{}"))
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { subscription, _ ->
            subscription == "mine"
        }
        val drain = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("THE POINT: the drain names the phone, so the server answers its rows alone", "device1", drain.getHeader("Device"))
        val ack = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/notifications/-/push/ack", ack.path)
        assertEquals("THE POINT: so does the ack", "device1", ack.getHeader("Device"))
        val events = JSONArray(URLDecoder.decode(ack.body.readUtf8().removePrefix("events="), "UTF-8"))
        assertEquals(
            "THE POINT: another phone's push is not acked, so its queued row stays for it",
            listOf("a1"),
            (0 until events.length()).map { i -> events.getJSONObject(i).getString("account") },
        )
    }

    @Test
    fun `nothing delivered is nothing acked`() {
        server.enqueue(
            MockResponse().setBody(
                """{"data": [{"subscription": "theirs", "payload": "{\"title\": \"two\"}", "account": "a2", "event": "e2"}]}"""
            )
        )
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { _, _ -> false }
        assertEquals("/notifications/-/push/drain", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertNull("THE POINT: no ack is sent for another phone's push", server.takeRequest(1, TimeUnit.SECONDS))
    }

    private fun page(vararg events: String) = MockResponse().setBody(
        JSONObject().put("data", JSONArray(events.map { id ->
            JSONObject().put("subscription", "s1").put("payload", "{}").put("account", "a1").put("event", id)
        })).toString()
    )

    // The server answers a page of the queue at a time, oldest first.
    @Test
    fun `a drain asks for the next page while each was delivered and acked whole`() {
        server.enqueue(page("e1"))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(page("e2"))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(page())
        val delivered = mutableListOf<String>()
        var seen = 0
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { _, _ ->
            delivered += "e${++seen}"
            true
        }
        assertEquals("THE POINT: the second page too", listOf("e1", "e2"), delivered)
        val paths = (0 until 5).map { server.takeRequest(5, TimeUnit.SECONDS)!!.path }
        assertEquals(List(3) { "/notifications/-/push/drain" }, paths.filterIndexed { i, _ -> i % 2 == 0 })
        assertNull("and no more once a page is empty", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun `a page with a push this phone could not deliver ends the drain`() {
        server.enqueue(page("e1", "e2"))
        server.enqueue(MockResponse().setBody("{}"))
        var offered = 0
        // The first is delivered and acked; the second is not.
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { _, _ -> offered++ == 0 }
        assertEquals("/notifications/-/push/drain", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertEquals("/notifications/-/push/ack", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertNull("THE POINT: the same rows are not asked for again", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun `a page whose ack the server refused ends the drain`() {
        server.enqueue(page("e1"))
        server.enqueue(MockResponse().setResponseCode(500))
        drainQueue(OkHttpClient(), server.url("/").toString(), "token1", "device1", deliveries) { _, _ -> true }
        assertEquals("/notifications/-/push/drain", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertEquals("/notifications/-/push/ack", server.takeRequest(5, TimeUnit.SECONDS)!!.path)
        assertNull("THE POINT: the unacked rows are not asked for again", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test
    fun `a live push is acked only once this phone delivers it`() {
        val event = WebSocketEvent(subId = "theirs", payload = """{"tag": "app-topic-object"}""", account = "a2")
        val acked = mutableListOf<Pair<String, String>>()
        val tag = { payload: String -> JSONObject(payload).optString("tag").takeIf { it.isNotBlank() } }
        receivePush(event, { _, _ -> false }, tag) { account, id -> acked += account to id }
        assertEquals("THE POINT: another phone's live push is not acked", emptyList<Pair<String, String>>(), acked)
        receivePush(event.copy(subId = "mine", account = "a1"), { _, _ -> true }, tag) { account, id -> acked += account to id }
        assertEquals("CONTROL: this phone's is", listOf("a1" to "app-topic-object"), acked)
    }
}
