// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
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
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.ShellApi
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.android.i18n.PreferencesManager
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.DocumentApi
import org.mochios.settings.api.LanguagesApi
import org.mochios.settings.api.NotificationPrefsApi
import org.mochios.settings.api.SystemDocumentsApi
import org.mochios.settings.ui.display.DisplayViewModel
import org.mochios.settings.ui.document.DocumentViewModel
import org.mochios.settings.ui.login.LoginViewModel
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.prove
import org.mochios.settings.ui.login.proving
import org.mochios.settings.ui.networks.FakeKeystore
import org.mochios.settings.ui.notificationprefs.CategoryEditViewModel
import org.mochios.settings.ui.preferences.UserSettingsViewModel
import org.mochios.settings.ui.systemdocuments.SystemDocumentsViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * A screen left while its request waits on the server shows nothing of it:
 * the catch around the request took the cancellation for the server failing,
 * and showed an error over a screen no longer there. The Documents editor,
 * Display, a notification category's form, Preferences and a server document.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreensLeftTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    /** The request whose answer is held back while the screen is left. */
    @Volatile private var hold: Hold? = null

    /** Whether a reset to the defaults is refused. */
    @Volatile private var unsetRefused = false

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    @Before
    fun begin() {
        AppContext.set(context)
        FakeKeystore.install()
        runBlocking { SessionManager(context).let { it.signOut(it.occupant().session) } }
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
                hold?.pass(path)
                return when (path) {
                    "_/token" -> json("""{"token": "t", "asset": ""}""")
                    "_/shell" -> json("{}")
                    "_/languages" -> json("""{"languages": []}""")
                    "settings/-/user/preferences/data" -> json("""{"preferences": {"theme": ""}, "themes": [], "default_theme": null}""")
                    "settings/-/user/preferences/unset" ->
                        if (unsetRefused) json("""{"error": "Preferences are locked"}""").setResponseCode(400) else json("{}")
                    "settings/-/system/documents/list" -> json("""{"documents": [{"name": "terms", "language": "en"}]}""")
                    "settings/-/system/document/get" -> json("""{"name": "terms", "language": "en", "body": "Body"}""")
                    "settings/-/system/document/set" -> json("""{"ok": true}""")
                    "settings/-/notifications/destinations" -> json("{}")
                    "settings/-/notifications/categories" -> json("[]")
                    "settings/-/notifications/categories/create" -> json("{}")
                    "settings/-/document/get" -> json("""{"name": "terms", "body": "Terms"}""")
                    "settings/-/user/account/methods" -> json("""{"methods": {"email": {"state": "allowed", "system": "allowed", "available": true}}}""")
                    "settings/-/user/account/passkeys" -> json("""{"passkeys": []}""")
                    "settings/-/user/account/totp" -> json("""{"enabled": false}""")
                    "settings/-/user/account/recovery" -> json("""{"count": 0}""")
                    "settings/-/user/account/oauth" -> json("""{"identities": []}""")
                    "_/auth/methods" -> json("""{"oauth": {"github": true}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        })
        server.start()
    }

    @After
    fun end() {
        hold?.release()
        server.shutdown()
    }

    private val retrofit by lazy {
        Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(GsonConverterFactory.create()).build()
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** Holds the answer to the next request for [path]. */
    private fun held(path: String): Hold = Hold(path).also { hold = it }

    private fun stepUpClient() = SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context)))

    /**
     * The app's preferences, as Hilt makes them: the manager's constructor
     * and its API are the library's own, so they are reached as Hilt reaches
     * them.
     */
    private fun preferences(): PreferencesManager {
        val session = SessionManager(context)
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        @Suppress("UNCHECKED_CAST")
        val api = retrofit.create(Class.forName("org.mochios.android.i18n.PreferencesApi") as Class<Any>)
        val made = PreferencesManager::class.java.declaredConstructors.single { constructor -> constructor.parameterCount == 5 }
        made.isAccessible = true
        return made.newInstance(context, session, api, auth, retrofit.create(ShellApi::class.java)) as PreferencesManager
    }

    private fun documents() = SystemDocumentsViewModel(retrofit.create(SystemDocumentsApi::class.java), stepUpClient())

    @Test
    fun `documents read as the editor is left show no error`() {
        val hold = held("settings/-/system/documents/list")
        val model = documents()
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `a document opened as the editor is left shows no error`() {
        val model = documents()
        until { !model.uiState.value.isLoading }
        val hold = held("settings/-/system/document/get")
        model.load("terms", "en")
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `a document saved as the editor is left shows no error`() {
        val model = documents()
        until { !model.uiState.value.isLoading }
        val hold = held("settings/-/system/document/set")
        model.save("terms", "en", "New body")
        model.stepUp.prove("proof")
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `display read as the screen is left shows no error`() {
        val hold = held("settings/-/user/preferences/data")
        val model = DisplayViewModel(preferences(), SessionManager(context))
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `display reset as the screen is left shows no error`() {
        val model = DisplayViewModel(preferences(), SessionManager(context))
        until { !model.uiState.value.isLoading }
        val hold = held("settings/-/user/preferences/unset")
        model.reset(listOf("theme"))
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    /**
     * A refused reset used to go to the screen's snackbar, under the
     * confirmation still open: Display's, and Preferences' regional one.
     */
    @Test
    fun `a refused reset is said to the dialog that asked, not the screen under it`() {
        unsetRefused = true
        val display = DisplayViewModel(preferences(), SessionManager(context))
        until { !display.uiState.value.isLoading }
        val shown = mutableListOf<String?>()
        display.reset(listOf("theme")) { shown += it }
        until { shown.isNotEmpty() && !display.uiState.value.isResetting }
        assertEquals(listOf<String?>("Preferences are locked"), shown)
        assertNull("THE POINT: not the screen's snackbar", display.uiState.value.error)

        val regional = UserSettingsViewModel(preferences(), retrofit.create(LanguagesApi::class.java))
        until { !regional.uiState.value.isLoading }
        val said = mutableListOf<String?>()
        regional.reset(listOf("timezone")) { said += it }
        until { said.isNotEmpty() && !regional.uiState.value.isResetting }
        assertEquals(listOf<String?>("Preferences are locked"), said)
        assertNull("THE POINT: not the screen's snackbar", regional.uiState.value.error)
    }

    private fun category() = CategoryEditViewModel(retrofit.create(NotificationPrefsApi::class.java), Gson(), SavedStateHandle())

    @Test
    fun `a category form read as it is left shows no error`() {
        val hold = held("settings/-/notifications/destinations")
        val model = category()
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `a category saved as its form is left shows no error`() {
        val model = category()
        until { model.uiState.value.isLoaded }
        model.setName("Work")
        val hold = held("settings/-/notifications/categories/create")
        model.save()
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `preferences read as the screen is left show no error`() {
        val hold = held("settings/-/user/preferences/data")
        val model = UserSettingsViewModel(preferences(), retrofit.create(LanguagesApi::class.java))
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    // The providers' read is best-effort: its cancellation was taken for a
    // failed read, and the page was shown loaded once left.
    @Test
    fun `login methods left while the server's providers are read show nothing of them`() {
        val hold = held("_/auth/methods")
        val session = SessionManager(context)
        val model = LoginViewModel(
            retrofit.create(AccountApi::class.java),
            PasskeyManager(context, session),
            AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session),
            session,
            stepUpClient(),
        )
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left", left, after)
    }

    @Test
    fun `a server document read as its screen is left shows no error`() {
        val hold = held("settings/-/document/get")
        val model = DocumentViewModel(retrofit.create(DocumentApi::class.java), SavedStateHandle(mapOf("kind" to "terms")))
        val (left, after) = hold.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }
}
