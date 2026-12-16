// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.sessions

import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.i18n.AppContext
import org.mochios.settings.R
import org.mochios.settings.api.AppToken
import org.mochios.settings.api.SessionsApi
import org.mochios.settings.api.TokenApp
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The sessions stay on screen while they are read again after one is revoked;
 * the tokens apps minted are listed by app; a refused revocation is said in
 * its confirmation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionsRefreshTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val lists = AtomicInteger()

    /** Holds each read of the list after the first back until released, when set. */
    @Volatile private var gate: CountDownLatch? = null

    /** What the sessions list answers. */
    @Volatile private var listing = """{"sessions": [{"id": "s1", "current": true}, {"id": "s2"}], "signins": [], "passwords": []}"""

    /** What a revocation answers. */
    @Volatile private var revoked: MockResponse = MockResponse().setBody("""{"ok": true}""").setHeader("Content-Type", "application/json")

    @get:Rule
    val rule = createComposeRule()

    private fun model(): SessionsViewModel =
        SessionsViewModel(
            Retrofit.Builder()
                .baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(SessionsApi::class.java),
        )

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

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
        AppContext.set(RuntimeEnvironment.getApplication())
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/user/account/sessions" -> {
                        if (lists.incrementAndGet() > 1) gate?.await(5, TimeUnit.SECONDS)
                        json(listing)
                    }
                    "settings/-/user/account/session/revoke" -> revoked
                    "settings/-/user/account/token/revoke" -> revoked
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
    }

    @After
    fun end() {
        gate?.countDown()
        server.shutdown()
    }

    /** A revocation used to blank the list to a spinner while it was read again. */
    @Test
    fun `the sessions stay while they are read again after a revocation`() {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(SessionsApi::class.java)
        val model = SessionsViewModel(api)
        until { !model.uiState.value.isLoading && model.uiState.value.sessions.isNotEmpty() }
        gate = CountDownLatch(1)
        var closed = false
        model.revoke("s2") { closed = true }
        until { closed && lists.get() >= 2 }
        assertFalse(model.uiState.value.isLoading)
        assertEquals(2, model.uiState.value.sessions.size)
        gate!!.countDown()
    }

    @Test
    fun `the tokens apps minted are listed by app, each app's most recently used first`() {
        listing = """{"sessions": [], "signins": [], "passwords": [], "tokens": [
            {"hash": "h1", "name": "laptop", "created": 10, "used": 50, "app": {"id": "a2", "name": "repositories"}},
            {"hash": "h2", "name": "phone", "created": 20, "used": 0, "app": {"id": "a1", "name": "Calendars"}},
            {"hash": "h3", "name": "desktop", "created": 30, "used": 90, "app": {"id": "a2", "name": "repositories"}}
        ]}"""
        val model = model()
        until { !model.uiState.value.isLoading }
        val groups = model.uiState.value.tokens
        assertEquals(listOf("Calendars", "repositories"), groups.map { it.app.name })
        assertEquals(listOf("h3", "h1"), groups[1].tokens.map { it.hash })
    }

    @Test
    fun `a server whose core lists no tokens shows no tokens`() {
        val model = model()
        until { !model.uiState.value.isLoading }
        assertTrue(model.uiState.value.tokens.isEmpty())
    }

    @Test
    fun `a refused revocation is said in its confirmation, not under it`() {
        revoked = MockResponse().setResponseCode(403).setBody("""{"error": "Not allowed here"}""").setHeader("Content-Type", "application/json")
        val model = model()
        until { !model.uiState.value.isLoading }
        var answer: String? = "unanswered"
        model.revoke("s2") { answer = it }
        until { answer != "unanswered" }
        assertEquals("Not allowed here", answer)
        // Not the screen's snackbar, which the dialog still open would hide.
        assertNull(model.uiState.value.error)
        assertNull(model.uiState.value.revoking)
    }

    @Test
    fun `the confirmation shows the refusal and stays open for another try`() {
        var tries = 0
        rule.setContent {
            AppTokenRow(
                token = AppToken(hash = "h1", name = "laptop", app = TokenApp("a1", "repositories")),
                revoking = false,
                onRevoke = { onDone -> tries++; onDone(if (tries == 1) "Not allowed here" else null) },
            )
        }
        rule.onNodeWithContentDescription(context.getString(R.string.sessions_revoke)).performClick()
        rule.onNodeWithText(context.getString(R.string.sessions_revoke_token_title)).assertExists()
        rule.onAllNodesWithText(context.getString(R.string.sessions_revoke)).filterToOne(hasClickAction()).performClick()
        rule.onNodeWithText("Not allowed here").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        rule.onNodeWithText(context.getString(R.string.sessions_revoke_token_title)).assertExists()
        // Tried again and revoked: the confirmation closes, its refusal with it.
        rule.onAllNodesWithText(context.getString(R.string.sessions_revoke)).filterToOne(hasClickAction()).performClick()
        rule.onNodeWithText(context.getString(R.string.sessions_revoke_token_title)).assertDoesNotExist()
        rule.onNodeWithText("Not allowed here").assertDoesNotExist()
    }
}
