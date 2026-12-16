// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.os.Looper
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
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
import org.mochios.android.R
import org.mochios.android.api.MochiError
import org.mochios.android.api.Pinned
import org.mochios.android.api.serverInterceptor
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.ui.auth.AuthViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val SERVER = "https://mochi.example"
private const val OTHER = "https://other.example"

/** What [Answering] signs a sign-in ceremony with. */
private const val ASSERTION =
    """{"id": "k", "rawId": "k", "type": "public-key", "response": {"clientDataJSON": "c", "authenticatorData": "a", "signature": "s"}}"""

/** What [Answering] makes a passkey with. */
private const val REGISTRATION =
    """{"id": "k", "rawId": "k", "type": "public-key", "response": {"clientDataJSON": "c", "attestationObject": "a"}}"""

/**
 * Passkey prompts that answer every ceremony with a made-up passkey, running
 * [asking] where the user would be asked; [asked] counts them.
 */
private class Answering(private val asking: () -> Unit = {}) : PasskeyManager.Prompts {
    val asked = AtomicInteger()

    override suspend fun create(options: String): String {
        asked.incrementAndGet()
        asking()
        return REGISTRATION
    }

    override suspend fun get(options: String): String {
        asked.incrementAndGet()
        asking()
        return ASSERTION
    }
}

/**
 * Every way the app signs a passkey ceremony refuses one naming another site
 * before Credential Manager is asked, which would otherwise sign it. The site
 * is judged against the server that answered the options, as the answer names
 * it, not the server held when they were asked for: another chosen before the
 * request went out has them answered there. The ceremony's finish goes to that
 * server or to none: another chosen once the options are in is sent nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasskeyManagerSiteTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var sessions: SessionManager
    private lateinit var passkeys: PasskeyManager

    // Two servers on two sites: one reached as localhost, the other as
    // 127.0.0.1, both listening on the loopback.
    private lateinit var near: MockWebServer
    private lateinit var far: MockWebServer
    private var model: AuthViewModel? = null

    /** The Credential Manager the last sign-in asked. */
    private var credentials = Answering()

    @Before
    fun begin() {
        FakeKeystore.install()
        sessions = SessionManager(context)
        runBlocking {
            sessions.signOut(sessions.occupant().session)
            sessions.setServerUrl(SERVER)
        }
        passkeys = PasskeyManager(context, sessions)
        near = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        far = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    }

    @After
    fun end() {
        // Left running, the model would follow the session store the next test shares.
        model?.viewModelScope?.cancel()
        near.shutdown()
        far.shutdown()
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

    // Another server chosen once the options were in: the passkey asked for
    // would answer a ceremony whose finish could go nowhere.
    @Test
    fun aCeremonyWhoseServerIsNoLongerHeldIsRefusedBeforeThePasskeyIsAskedFor() {
        val asked = Answering()
        val manager = PasskeyManager(sessions, asked)
        runBlocking { sessions.setServerUrl(OTHER) }
        val refusals = listOf(
            thrown { manager.register(options("""{"rp": {"id": "mochi.example"}, "challenge": "AA"}"""), SERVER) },
            thrown { manager.authenticate(options("""{"rpId": "mochi.example", "challenge": "AA"}"""), SERVER) },
            thrown { manager.authenticateRaw(options("""{"rpId": "mochi.example", "challenge": "AA"}"""), SERVER) },
        )
        assertEquals("THE POINT", listOf(true, true, true), refusals.map { refusal -> refusal is Pinned.Refused })
        assertEquals("nor is the passkey asked for", 0, asked.asked.get())
    }

    /** [server] as the app is pointed at it, reached as [host]: two hosts are two sites. */
    private fun address(server: MockWebServer, host: String) = "http://$host:${server.port}"

    /** The server signed in to, whose site is localhost. */
    private fun here() = address(near, "localhost")

    /** Another server, whose site is 127.0.0.1. */
    private fun there() = address(far, "127.0.0.1")

    /** Answers a passkey sign-in, its options naming [site]. */
    private fun answering(site: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
            "/_/auth/passkey/begin" -> MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"ceremony": "c", "options": {"rpId": "$site", "challenge": "AA"}}""")
            "/_/auth/passkey/finish" -> MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"has_identity": true}""")
            else -> MockResponse().setResponseCode(404)
        }
    }

    /** The paths [server] was asked for, in order. */
    private fun asked(server: MockWebServer): List<String> = buildList {
        while (true) add(server.takeRequest(0, TimeUnit.SECONDS)?.path ?: break)
    }

    /**
     * Sign in with a passkey on [here], running [switching] as the options are
     * asked for, before the request goes out, and [asking] where the user is
     * asked for the passkey; the error the attempt ends with, or null for none.
     */
    private fun signIn(switching: () -> Unit = {}, asking: () -> Unit = {}): MochiError? {
        runBlocking { sessions.setServerUrl(here()) }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.endsWith("/passkey/begin")) switching()
                chain.proceed(chain.request())
            }
            // The app's own: outermost but for the switch above.
            .addInterceptor(serverInterceptor { sessions.server.value })
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl(here() + "/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val repository = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), sessions)
        credentials = Answering(asking)
        val made = AuthViewModel(repository, sessions, PasskeyManager(sessions, credentials))
        model = made
        made.beginPasskeyAuth()
        val deadline = System.currentTimeMillis() + 5_000
        while (made.uiState.value.error == null && !made.uiState.value.authComplete) {
            shadowOf(Looper.getMainLooper()).idle()
            check(System.currentTimeMillis() < deadline) { "timed out at ${made.uiState.value}" }
            Thread.sleep(10)
        }
        return made.uiState.value.error
    }

    // CONTROL: nothing switches, and the sign-in finishes where it began.
    @Test
    fun signingInFinishesOnTheServerThatAnswered() {
        near.dispatcher = answering("localhost")
        far.dispatcher = answering("127.0.0.1")
        assertNull(signIn())
        assertEquals(listOf("/_/auth/passkey/begin", "/_/auth/passkey/finish"), asked(near))
        assertEquals(emptyList<String>(), asked(far))
    }

    // Another server chosen as the options were asked for has them answered
    // there, naming the first server's site: judged by the server read before
    // the request went out, they passed.
    @Test
    fun signingInJudgesTheOptionsByTheServerThatAnswered() {
        near.dispatcher = answering("localhost")
        far.dispatcher = answering("localhost")
        val error = signIn(switching = { runBlocking { sessions.setServerUrl(there()) } })
        assertEquals("THE POINT", refused, error)
        assertEquals("nor is the passkey asked for", 0, credentials.asked.get())
        assertEquals("answered there", listOf("/_/auth/passkey/begin"), asked(far))
        assertEquals(emptyList<String>(), asked(near))
    }

    // Another server chosen as the passkey was asked for: the answer to the
    // first server's ceremony was posted to it.
    @Test
    fun signingInPostsTheFinishToNoServerChosenAfterTheOptions() {
        near.dispatcher = answering("localhost")
        far.dispatcher = answering("127.0.0.1")
        val error = signIn(asking = { runBlocking { sessions.setServerUrl(there()) } })
        assertEquals("refused unsent, and said so, not as a lost connection", MochiError.Local(R.string.error_server_changed), error)
        assertEquals("the passkey was asked for", 1, credentials.asked.get())
        assertEquals("THE POINT: the other server is sent nothing", emptyList<String>(), asked(far))
        assertEquals("nor the first its finish", listOf("/_/auth/passkey/begin"), asked(near))
    }
}
