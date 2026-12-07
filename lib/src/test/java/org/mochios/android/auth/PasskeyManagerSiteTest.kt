// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.mochios.android.api.MochiError
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.ui.auth.AuthViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

private const val SERVER = "https://mochi.example"
private const val OTHER = "https://other.example"

/**
 * Every way the app signs a passkey ceremony refuses one naming another site
 * before Credential Manager is asked, which would otherwise sign it. The site
 * is judged against the server the options came from, as read before they
 * were asked for, not the server held when the ceremony runs: the account may
 * have been switched in between.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasskeyManagerSiteTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var sessions: SessionManager
    private lateinit var passkeys: PasskeyManager
    private lateinit var server: MockWebServer
    private var model: AuthViewModel? = null

    @Before
    fun begin() {
        FakeKeystore.install()
        sessions = SessionManager(context)
        runBlocking {
            sessions.clearAll()
            sessions.setServerUrl(SERVER)
        }
        passkeys = PasskeyManager(context, sessions)
        server = MockWebServer()
        server.start()
    }

    @After
    fun end() {
        // Left running, the model would follow the session store the next test shares.
        model?.viewModelScope?.cancel()
        server.shutdown()
    }

    private fun options(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    /** What [call] threw, or null when it threw nothing; one that never answers is cut off and throws. */
    private fun thrown(call: suspend () -> Unit): Throwable? =
        try {
            runBlocking { withTimeout(5_000) { call() } }
            null
        } catch (error: Throwable) {
            error
        }

    private val refused = MochiError.Local(R.string.error_passkey_site)

    /** The server held, read as a caller reads it before asking for options; the account then switches to [OTHER]. */
    private fun readThenSwitch(): String {
        val fetched = passkeys.server()
        assertEquals(SERVER, fetched)
        runBlocking { sessions.setServerUrl(OTHER) }
        assertEquals(OTHER, sessions.server.value)
        return fetched
    }

    // CONTROL: the server's own ceremony passes the check, and fails only where
    // there is no Credential Manager to answer it.
    @Test
    fun theServersOwnCeremoniesPassTheCheck() {
        assertNotEquals(refused, thrown { passkeys.register(options("""{"rp": {"id": "mochi.example"}, "challenge": "AA"}"""), SERVER) })
        assertNotEquals(refused, thrown { passkeys.authenticate(options("""{"rpId": "mochi.example", "challenge": "AA"}"""), SERVER) })
        assertNotEquals(refused, thrown { passkeys.authenticateRaw(options("""{"rpId": "mochi.example", "challenge": "AA"}"""), SERVER) })
    }

    @Test
    fun addingAPasskeyForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.register(options("""{"rp": {"id": "elsewhere.example"}, "challenge": "AA"}"""), SERVER) })
    }

    @Test
    fun aRelyingPartyThatIsNoObjectIsRefusedAsAnotherSite() {
        assertEquals(refused, thrown { passkeys.register(options("""{"rp": "mochi.example", "challenge": "AA"}"""), SERVER) })
    }

    @Test
    fun signingInForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.authenticate(options("""{"rpId": "elsewhere.example", "challenge": "AA"}"""), SERVER) })
    }

    @Test
    fun steppingUpForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.authenticateRaw(options("""{"rpId": "elsewhere.example", "challenge": "AA"}"""), SERVER) })
    }

    /**
     * Which of the three ceremonies, given options naming [site] that came
     * from [fetched], are refused as another site's. All three are run, so a
     * failure names each one that went wrong.
     */
    private fun refusals(site: String, fetched: String): Set<String> = mapOf(
        "register" to thrown { passkeys.register(options("""{"rp": {"id": "$site"}, "challenge": "AA"}"""), fetched) },
        "authenticate" to thrown { passkeys.authenticate(options("""{"rpId": "$site", "challenge": "AA"}"""), fetched) },
        "authenticateRaw" to thrown { passkeys.authenticateRaw(options("""{"rpId": "$site", "challenge": "AA"}"""), fetched) },
    ).filterValues { it == refused }.keys

    @Test
    fun aCeremonyNamingTheServerItsOptionsCameFromPassesAfterTheAccountSwitches() {
        val fetched = readThenSwitch()
        assertEquals(emptySet<String>(), refusals("mochi.example", fetched))
    }

    @Test
    fun aCeremonyNamingTheServerSwitchedToIsRefused() {
        val fetched = readThenSwitch()
        assertEquals(setOf("register", "authenticate", "authenticateRaw"), refusals("other.example", fetched))
    }

    /**
     * Sign in with a passkey while the account switches to [OTHER] as the
     * server answers options naming [named]; the error the attempt has shown
     * once the options are in, or null for none.
     */
    private fun signIn(named: String): MochiError? {
        val answered = AtomicBoolean(false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path.orEmpty().removePrefix("/") != "_/auth/passkey/begin") return MockResponse().setResponseCode(404)
                runBlocking { sessions.setServerUrl(OTHER) }
                answered.set(true)
                return MockResponse().setHeader("Content-Type", "application/json")
                    .setBody("""{"ceremony": "c", "options": {"rpId": "$named", "challenge": "AA"}}""")
            }
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val repository = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), sessions)
        val made = AuthViewModel(repository, sessions, passkeys)
        model = made
        made.beginPasskeyAuth()
        val deadline = System.currentTimeMillis() + 5_000
        while (!answered.get()) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out at ${made.uiState.value}" }
            Thread.sleep(10)
        }
        // The check runs as the options arrive: a refusal shows at once, while
        // a ceremony that passes goes on to Credential Manager, which never
        // answers here.
        val settled = System.currentTimeMillis() + 1_000
        while (made.uiState.value.error == null && System.currentTimeMillis() < settled) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(OTHER, sessions.server.value)
        return made.uiState.value.error
    }

    @Test
    fun signingInJudgesTheOptionsByTheServerThatSentThem() {
        assertNotEquals(refused, signIn("mochi.example"))
    }

    @Test
    fun signingInRefusesOptionsNamingTheServerSwitchedTo() {
        assertEquals(refused, signIn("other.example"))
    }
}
