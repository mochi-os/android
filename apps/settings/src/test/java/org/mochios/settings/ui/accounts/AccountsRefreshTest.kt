// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.accounts

import android.os.Looper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.ConnectedAccount
import org.mochios.settings.api.ConnectedAccountsApi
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * The connected accounts stay on screen while they are read again after a
 * change; and a hosted network account is removed only with a step-up's
 * proof, as on the Networks screen, while any other goes at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountsRefreshTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val lists = AtomicInteger()

    /** Holds each read of the list after the first back until released, when set. */
    @Volatile private var gate: CountDownLatch? = null

    /** The bodies of the removals the server took. */
    private val removals = CopyOnWriteArrayList<String>()

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private val hosted = ConnectedAccount(id = "f1", type = "fediverse", identifier = "@alice@a.example", hosted = true)
    private val linked = ConnectedAccount(id = "f2", type = "fediverse", identifier = "@alice@b.example", hosted = false)

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/accounts/providers" -> json("""[{"type": "openai", "capabilities": ["ai"], "flow": "form", "fields": []}]""")
                    "settings/-/accounts/list" -> {
                        if (lists.incrementAndGet() > 1) gate?.await(5, TimeUnit.SECONDS)
                        json("""[{"id": "a1", "type": "openai", "identifier": "default"}]""")
                    }
                    "settings/-/notifications/devices" -> json("[]")
                    "settings/-/accounts/default" -> json("{}")
                    "settings/-/accounts/remove" -> {
                        removals += request.body.readUtf8()
                        json("{}")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        })
        server.start()
    }

    private val retrofit by lazy {
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private fun model(): ConnectedAccountsViewModel {
        val made = ConnectedAccountsViewModel(
            retrofit.create(ConnectedAccountsApi::class.java),
            SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))),
        )
        until { !made.uiState.value.isLoading && made.uiState.value.accounts.isNotEmpty() }
        return made
    }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    /**
     * Core refuses a hosted account's removal without a step-up's proof, and
     * this screen used to send none: removing one from it was refused.
     */
    @Test
    fun `a hosted account is removed only with a step-up's proof, and a cancelled step-up removes nothing`() {
        val model = model()
        model.remove(hosted)
        assertTrue("a step-up is asked for", model.stepUp.visible.value)
        settle()
        assertTrue("nothing is sent before the step-up", removals.isEmpty())
        model.stepUp.cancel()
        settle()
        assertTrue("a cancelled step-up sends nothing", removals.isEmpty())
        model.remove(hosted)
        model.stepUp.prove("proof")
        until { removals.isNotEmpty() }
        assertEquals(listOf("id=f1&token=proof"), removals)
    }

    @Test
    fun `an account not hosted here is removed at once, with no step-up`() {
        val model = model()
        model.remove(linked)
        assertFalse(model.stepUp.visible.value)
        until { removals.isNotEmpty() }
        assertEquals(listOf("id=f2"), removals)
    }

    @After
    fun end() {
        gate?.countDown()
        server.shutdown()
    }

    /** Each change used to blank the list to a spinner while it was read again. */
    @Test
    fun `the accounts stay while they are read again after a change`() {
        val model = model()
        gate = CountDownLatch(1)
        model.setAiDefault("a1")
        until { lists.get() >= 2 }
        assertFalse(model.uiState.value.isLoading)
        assertEquals(1, model.uiState.value.accounts.size)
        gate!!.countDown()
    }
}
