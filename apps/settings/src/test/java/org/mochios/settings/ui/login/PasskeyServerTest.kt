// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.ui.networks.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val SERVER = "https://mochi.example"
private const val OTHER = "https://other.example"

/**
 * Adding a passkey and stepping up with one judge the ceremony's site against
 * the server its options came from, read before they are asked for, not the
 * server held once they arrive: here the account switches to another server
 * while the options are being answered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasskeyServerTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager

    // Each test's view model is cleared when it ends, so none goes on
    // following the session store the next test shares.
    private val models = ViewModelStore()

    /** The site the passkey options the server answers name. */
    @Volatile private var named = "mochi.example"

    /** Whether the server has answered for the options. */
    private val answered = AtomicBoolean(false)

    private val refused = MochiError.Local(org.mochios.android.R.string.error_passkey_site)

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/user/account/methods" -> json(
                        """{"methods": {
                            "email": {"state": "allowed", "system": "allowed", "available": true},
                            "passkey": {"state": "allowed", "system": "allowed", "available": true}}}""",
                    )
                    "settings/-/user/account/passkeys" -> json("""{"passkeys": []}""")
                    "settings/-/user/account/totp" -> json("""{"enabled": false}""")
                    "settings/-/user/account/recovery" -> json("""{"count": 0}""")
                    "settings/-/user/account/oauth" -> json("""{"identities": []}""")
                    "settings/-/user/account/passkey/register/begin",
                    "settings/-/user/account/passkey/verify/begin" -> {
                        runBlocking { session.setServerUrl(OTHER) }
                        answered.set(true)
                        json("""{"ceremony": "c", "options": {"rp": {"id": "$named"}, "rpId": "$named", "challenge": "AA"}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        AppContext.set(context)
        FakeKeystore.install()
        session = SessionManager(context)
        runBlocking {
            session.clearAll()
            session.setServerUrl(SERVER)
        }
    }

    @After
    fun end() {
        models.clear()
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private fun retrofit(): Retrofit = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .addConverterFactory(GsonConverterFactory.create())
        .build()

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** What stepping up with a passkey threw; one that never answers is cut off and throws. */
    private fun stepUp(): Throwable? {
        val client = SettingsStepUpClient(retrofit().create(AccountApi::class.java), PasskeyManager(context, session))
        val error = try {
            runBlocking { withTimeout(5_000) { client.passkey() } }
            null
        } catch (error: Throwable) {
            error
        }
        assertEquals(OTHER, session.server.value)
        return error
    }

    /** The error adding a passkey ends with, once the step-up's proof is in. */
    private fun register(): MochiError? {
        val retrofit = retrofit()
        val api = retrofit.create(AccountApi::class.java)
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val made = LoginViewModel(api, PasskeyManager(context, session), auth, session, SettingsStepUpClient(api, PasskeyManager(context, session)))
        val model = ViewModelProvider(models, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = made as T
        })[LoginViewModel::class.java]
        until { !model.uiState.value.isLoading && model.uiState.value.methods.isNotEmpty() }
        assertNull(model.uiState.value.error)
        model.registerPasskey("Work key", "Passkey")
        model.stepUp.onVerified("proof")
        until { answered.get() }
        // The check runs as the options arrive: a refusal shows at once, while
        // a ceremony that passes goes on to Credential Manager, which never
        // answers here.
        val settled = System.currentTimeMillis() + 1_000
        while (model.uiState.value.error == null && System.currentTimeMillis() < settled) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(10)
        }
        assertEquals(OTHER, session.server.value)
        return model.uiState.value.error
    }

    @Test
    fun `stepping up judges the options by the server that sent them`() {
        assertNotEquals(refused, stepUp())
    }

    @Test
    fun `stepping up refuses options naming the server switched to`() {
        named = "other.example"
        assertEquals(refused, stepUp())
    }

    @Test
    fun `adding a passkey judges the options by the server that sent them`() {
        assertNotEquals(refused, register())
    }

    @Test
    fun `adding a passkey refuses options naming the server switched to`() {
        named = "other.example"
        assertEquals(refused, register())
    }
}
