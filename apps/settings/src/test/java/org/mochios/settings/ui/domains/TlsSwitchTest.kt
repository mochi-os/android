// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.domains

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.DomainsApi
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.prove
import org.mochios.settings.ui.login.proving
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A domain's TLS switch moves on the tap, not once the server has answered
 * and the list been read again, and goes back when the server refuses, as
 * the RSS feeds' switch does. Opening an automatic domain to everyone's
 * handles does the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TlsSwitchTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val updates = CopyOnWriteArrayList<String>()

    /** Holds the update's answer back until released, so a test sees the switch before it. */
    private val gate = CountDownLatch(1)

    /** Whether the server refuses the update. */
    @Volatile private var refuse = false

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @After
    fun end() {
        gate.countDown()
        server.shutdown()
    }

    private fun answer(): MockResponse {
        gate.await(5, TimeUnit.SECONDS)
        return if (refuse) {
            MockResponse().setResponseCode(500).setBody("""{"error": "Not now"}""").setHeader("Content-Type", "application/json")
        } else {
            json("{}")
        }
    }

    private val retrofit by lazy {
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private fun api(): DomainsApi = retrofit.create(DomainsApi::class.java)

    private fun stepUp() = SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context)))

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/domains/data" -> json("""{"domains": [{"domain": "a.example", "verified": 1, "tls": 1, "automatic": true}], "count": 1, "admin": true}""")
                    "settings/-/domains/update" -> {
                        updates += request.body.readUtf8()
                        answer()
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        })
        server.start()
    }

    private fun model(): DomainsViewModel {
        val made = DomainsViewModel(api(), stepUp())
        until { !made.uiState.value.isLoading && made.uiState.value.domains.isNotEmpty() }
        return made
    }

    @Test
    fun `the TLS switch moves at once, and its change waits for the step-up`() {
        val model = model()
        model.setTls("a.example", false)
        assertEquals(0, model.uiState.value.domains.single().tls)
        assertTrue("a step-up is asked for", model.stepUp.visible.value)
        model.stepUp.prove("proof")
        gate.countDown()
        until { updates.isNotEmpty() }
        assertEquals("domain=a.example&tls=false&token=proof", updates.single())
    }

    @Test
    fun `the TLS switch goes back when the step-up is backed out of, sending nothing`() {
        val model = model()
        model.setTls("a.example", false)
        assertEquals(0, model.uiState.value.domains.single().tls)
        model.stepUp.cancel()
        assertEquals(1, model.uiState.value.domains.single().tls)
        gate.countDown()
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertTrue(updates.isEmpty())
    }

    @Test
    fun `the TLS switch goes back when the server refuses, saying why`() {
        refuse = true
        val model = model()
        val said = CopyOnWriteArrayList<String>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { model.messages.collect { said += it } }
        model.setTls("a.example", false)
        model.stepUp.prove("proof")
        gate.countDown()
        until { said.isNotEmpty() }
        collector.cancel()
        assertEquals(listOf("Not now"), said)
        assertEquals(1, model.uiState.value.domains.single().tls)
    }

    @Test
    fun `an automatic domain opened to everyone shows it at once, sending only that with the step-up's proof`() {
        val model = model()
        assertEquals(true, model.uiState.value.domains.single().automatic)
        model.setAutomatic("a.example", false)
        assertEquals(false, model.uiState.value.domains.single().automatic)
        model.stepUp.prove("proof")
        gate.countDown()
        until { updates.isNotEmpty() }
        assertEquals("domain=a.example&automatic=false&token=proof", updates.single())
    }

    @Test
    fun `an automatic domain goes back when the server refuses to open it, saying why`() {
        refuse = true
        val model = model()
        val said = CopyOnWriteArrayList<String>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch { model.messages.collect { said += it } }
        model.setAutomatic("a.example", false)
        model.stepUp.prove("proof")
        gate.countDown()
        until { said.isNotEmpty() }
        collector.cancel()
        assertEquals(listOf("Not now"), said)
        assertEquals(true, model.uiState.value.domains.single().automatic)
    }
}
