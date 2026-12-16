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
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiClient
import org.mochios.android.api.MochiError
import org.mochios.android.api.Pinned
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.StepUpResult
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
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What [Answering] signs a step-up ceremony with. */
private const val ASSERTION =
    """{"id": "k", "rawId": "k", "type": "public-key", "response": {"clientDataJSON": "c", "authenticatorData": "a", "signature": "s"}}"""

/** What [Answering] makes a passkey with. */
private const val REGISTRATION =
    """{"id": "k", "rawId": "k", "type": "public-key", "response": {"clientDataJSON": "c", "attestationObject": "a"}}"""

/**
 * Passkey prompts that answer every ceremony with a made-up passkey, running
 * [asking] where the user would be asked; [asked] counts them.
 */
private class Answering(private val asking: () -> Unit) : PasskeyManager.Prompts {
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
 * Adding a passkey and stepping up with one judge the ceremony's site against
 * the server that answered its options, as the answer names it, not the
 * server held when they were asked for; and post its finish to that server or
 * to none, carrying a step-up's proof only to the server that issued it. Here
 * another server is chosen as the options are asked for, as the passkey is,
 * or once the step-up is proven. Every other change a step-up gates sends its
 * proof to the server that issued it or to none, too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasskeyServerTest {

    private val context = RuntimeEnvironment.getApplication()

    // Two servers on two sites: one reached as localhost, the other as
    // 127.0.0.1, both listening on the loopback.
    private lateinit var near: MockWebServer
    private lateinit var far: MockWebServer
    private lateinit var session: SessionManager

    // Each test's view model is cleared when it ends, so none goes on
    // following the session store the next test shares.
    private val models = ViewModelStore()

    /** The site the passkey options either server answers name. */
    @Volatile private var named = "localhost"

    /** Runs as a ceremony's options are asked for, before the request goes out. */
    @Volatile private var switching: () -> Unit = {}

    /** Runs where the user is asked for the passkey. */
    @Volatile private var asking: () -> Unit = {}

    private val credentials = Answering { asking() }

    /** Each server's requests, as `here:path` or `there:path`. */
    private val requests = CopyOnWriteArrayList<String>()

    /** Each server's POSTs, the changes among them, as [requests] names them. */
    private val posts = CopyOnWriteArrayList<String>()

    private val refused = MochiError.Local(org.mochios.android.R.string.error_passkey_site)

    /** What a ceremony refused unsent, as another server was chosen, ends with. */
    private val changed = MochiError.Local(org.mochios.android.R.string.error_server_changed)

    private fun answering(name: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
            requests += "$name:$path"
            if (request.method == "POST") posts += "$name:$path"
            return when (path) {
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
                "settings/-/user/account/passkey/verify/begin" ->
                    json("""{"ceremony": "c", "options": {"rp": {"id": "$named"}, "rpId": "$named", "challenge": "AA"}}""")
                "settings/-/user/account/passkey/register/finish" -> json("""{"ok": true}""")
                "settings/-/user/account/passkey/verify/finish" -> json("""{"token": "proof"}""")
                "settings/-/user/account/code/verify" -> json("""{"token": "proof-$name"}""")
                "settings/-/user/account/methods/set",
                "settings/-/user/account/passkey/delete",
                "settings/-/user/account/totp/disable",
                "settings/-/user/account/oauth/unlink" -> json("""{"ok": true}""")
                "settings/-/user/account/totp/setup" ->
                    json("""{"secret": "S", "url": "otpauth://totp/x", "issuer": "Mochi", "domain": "$name"}""")
                "settings/-/user/account/recovery/generate" -> json("""{"codes": ["one", "two"]}""")
                "_/auth/oauth/google/begin" -> json("""{"url": "https://accounts.example/consent", "nonce": "n"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Before
    fun begin() {
        near = MockWebServer().apply {
            dispatcher = answering("here")
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        far = MockWebServer().apply {
            dispatcher = answering("there")
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        AppContext.set(context)
        FakeKeystore.install()
        session = SessionManager(context)
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(here())
        }
    }

    @After
    fun end() {
        models.clear()
        near.shutdown()
        far.shutdown()
    }

    /** The server signed in to, whose site is localhost. */
    private fun here() = "http://localhost:${near.port}"

    /** Another server, whose site is 127.0.0.1. */
    private fun there() = "http://127.0.0.1:${far.port}"

    /** Choose [there] as the app's server. */
    private fun move() = runBlocking { session.setServerUrl(there()) }

    /** Choose [here] as the app's server again. */
    private fun back() = runBlocking { session.setServerUrl(here()) }

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    /** The app's client: its own server interceptor, outermost but for [switching]. */
    private fun retrofit(): Retrofit {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.endsWith("/begin")) switching()
                chain.proceed(chain.request())
            }
            .addInterceptor(ApiClient.provideServerInterceptor(session))
            .build()
        return Retrofit.Builder()
            .baseUrl(here() + "/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** What stepping up with a passkey answered, or threw. */
    private fun stepUp(): Result<StepUpResult> {
        val client = SettingsStepUpClient(retrofit().create(AccountApi::class.java), PasskeyManager(session, credentials))
        return runCatching { runBlocking { withTimeout(5_000) { client.passkey() } } }
    }

    /**
     * The error adding a passkey ends with, once the step-up's proof is in, or
     * null once its finish is sent to either server. The step-up is proven
     * with an emailed code, as the dialog would: [proving] runs before the
     * code is sent, and [proven] once the proof is in, before it is used.
     */
    /** The security screen's view model, once it has read the account. */
    private fun model(): LoginViewModel {
        val retrofit = retrofit()
        val api = retrofit.create(AccountApi::class.java)
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val passkeys = PasskeyManager(session, credentials)
        val made = LoginViewModel(api, passkeys, auth, session, SettingsStepUpClient(api, passkeys))
        val model = ViewModelProvider(models, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = made as T
        })[LoginViewModel::class.java]
        until { !model.uiState.value.isLoading && model.uiState.value.methods.isNotEmpty() }
        assertNull(model.uiState.value.error)
        return model
    }

    private fun register(proving: () -> Unit = {}, proven: () -> Unit = {}): MochiError? {
        val model = model()
        model.registerPasskey("Work key", "Passkey")
        proving()
        val proof = runBlocking { withTimeout(5_000) { model.stepUp.client.verifyEmail("123456") } }.token!!
        proven()
        model.stepUp.onVerified(proof)
        // A finish sent to either server ends the wait, so one sent where it
        // should not be is told by the assertions, not by a timeout.
        until { model.uiState.value.error != null || requests.any { request -> request.endsWith(":settings/-/user/account/passkey/register/finish") } }
        return model.uiState.value.error
    }

    /** What [name] was asked for that belongs to a passkey ceremony. */
    private fun ceremonies(name: String): List<String> =
        requests.filter { request -> request.startsWith("$name:") && "/passkey/" in request }.map { request -> request.substringAfter(':') }

    // CONTROL: nothing switches, and the step-up finishes where it began.
    @Test
    fun `stepping up finishes on the server that answered`() {
        assertEquals("proof", stepUp().getOrThrow().token)
        assertEquals(listOf("settings/-/user/account/passkey/verify/begin", "settings/-/user/account/passkey/verify/finish"), ceremonies("here"))
        assertEquals(emptyList<String>(), ceremonies("there"))
    }

    // Another server chosen as the options were asked for has them answered
    // there, naming the first server's site.
    @Test
    fun `stepping up judges the options by the server that answered them`() {
        switching = { move() }
        assertEquals("THE POINT", refused, stepUp().exceptionOrNull())
        assertEquals("nor is the passkey asked for", 0, credentials.asked.get())
        assertEquals(listOf("settings/-/user/account/passkey/verify/begin"), ceremonies("there"))
    }

    // Another server chosen as the passkey was asked for: the answer to the
    // first server's ceremony was posted to it.
    @Test
    fun `a step-up's finish is posted to no server chosen after its options`() {
        asking = { move() }
        assertTrue("refused unsent", stepUp().exceptionOrNull() is Pinned.Refused)
        assertEquals("THE POINT: the other server is sent nothing", emptyList<String>(), ceremonies("there"))
        assertEquals("nor the first its finish", listOf("settings/-/user/account/passkey/verify/begin"), ceremonies("here"))
    }

    // CONTROL: nothing switches, and the passkey is added where it began.
    @Test
    fun `adding a passkey finishes on the server that answered`() {
        assertNull(register())
        assertEquals(
            listOf("settings/-/user/account/passkey/register/begin", "settings/-/user/account/passkey/register/finish"),
            ceremonies("here"),
        )
        assertEquals(emptyList<String>(), ceremonies("there"))
    }

    // The step-up is proven on the other server, so its proof is that
    // server's when it answers the options, and the site alone stands in the
    // way.
    @Test
    fun `adding a passkey judges the options by the server that answered them`() {
        switching = { move() }
        assertEquals("THE POINT", refused, register(proving = { move() }, proven = { back() }))
        assertEquals("nor is the passkey asked for", 0, credentials.asked.get())
        assertEquals(listOf("settings/-/user/account/passkey/register/begin"), ceremonies("there"))
    }

    @Test
    fun `adding a passkey posts its finish to no server chosen after its options`() {
        asking = { move() }
        val error = register()
        assertEquals("THE POINT: the other server is sent nothing", emptyList<String>(), ceremonies("there"))
        assertEquals("nor the first its finish", listOf("settings/-/user/account/passkey/register/begin"), ceremonies("here"))
        assertEquals("refused unsent, and said so, not as a lost connection", changed, error)
    }

    // Another server chosen once the step-up was proven, its options naming
    // its own site: the finish, held to the server that answered them, took
    // the first server's proof there.
    @Test
    fun `adding a passkey sends no server another's proof`() {
        named = "127.0.0.1"
        val error = register(proven = { move() })
        assertEquals("THE POINT: the other server is sent no finish", listOf("settings/-/user/account/passkey/register/begin"), ceremonies("there"))
        assertEquals("nor is the passkey asked for", 0, credentials.asked.get())
        assertEquals("refused unsent, and said so", changed, error)
    }

    // Another step-up proven, on another screen, as the options were asked
    // for: the client knows only the latest proof, and the registration,
    // asking whose its own was only once the options came, was refused as
    // though the server had changed.
    @Test
    fun `adding a passkey is not refused for another step-up proven as its options are asked for`() {
        // Each proof named as its code, so the two differ.
        near.dispatcher = proving(answering("here"))
        val model = model()
        switching = { runBlocking { withTimeout(5_000) { model.stepUp.client.verifyEmail("another") } } }
        model.registerPasskey("Work key", "Passkey")
        val proof = runBlocking { withTimeout(5_000) { model.stepUp.client.verifyEmail("first") } }.token!!
        model.stepUp.onVerified(proof)
        until { model.uiState.value.error != null || requests.any { request -> request.endsWith(":settings/-/user/account/passkey/register/finish") } }
        assertNull("THE POINT: not refused", model.uiState.value.error)
        assertEquals(
            "added where it began",
            listOf("settings/-/user/account/passkey/register/begin", "settings/-/user/account/passkey/register/finish"),
            ceremonies("here"),
        )
    }

    // Its proof's server taken as the proof is handed over, another server
    // chosen as the options are asked for, naming its own site: the options
    // are that server's, the proof the first's, and the finish is refused.
    @Test
    fun `adding a passkey sends no server chosen as its options are asked for another's proof`() {
        named = "127.0.0.1"
        switching = { move() }
        val error = register()
        assertEquals("THE POINT: the other server is sent no finish", listOf("settings/-/user/account/passkey/register/begin"), ceremonies("there"))
        assertEquals("nor is the passkey asked for", 0, credentials.asked.get())
        assertEquals("refused unsent, and said so", changed, error)
    }

    /** A change a step-up gates: what it is, the path it posts the proof to, and how it is asked for. */
    private class Gated(val name: String, val path: String, val ask: (LoginViewModel) -> Unit)

    private val gated = listOf(
        Gated("a method's state", "settings/-/user/account/methods/set") { model -> model.setMethodState("email", "required") },
        Gated("a passkey deleted", "settings/-/user/account/passkey/delete") { model -> model.deletePasskey("k") },
        Gated("an authenticator set up", "settings/-/user/account/totp/setup") { model -> model.beginTotpSetup() },
        Gated("the authenticator turned off", "settings/-/user/account/totp/disable") { model -> model.disableTotp() },
        Gated("recovery codes made", "settings/-/user/account/recovery/generate") { model -> model.generateRecovery() },
        Gated("a sign-in linked", "_/auth/oauth/google/begin") { model -> model.linkOAuth("google") },
        Gated("a sign-in unlinked", "settings/-/user/account/oauth/unlink") { model -> model.unlinkOAuth("google") },
    )

    /** What a gated change ended with once its proof was handed over: its error, and the changes each server was sent. */
    private data class Sent(val error: MochiError?, val here: List<String>, val there: List<String>)

    /** Keep [token] as the settings app's token, as a start on the server held mints it. */
    private fun keep(token: String) = runBlocking { session.keepToken("settings", token, session.moment()) }

    /**
     * Asks for [change] on a fresh view model, on [here] with its settings
     * token held, and proves the step-up with an emailed code there, as the
     * dialog would; runs [proven] once the proof is in, and hands it over, or
     * hands over [proof] in place of any step-up, a proof this client was
     * never answered with.
     */
    private fun attempt(change: Gated, proven: () -> Unit = {}, proof: String? = null): Sent {
        models.clear()
        back()
        keep("token-here")
        val model = model()
        change.ask(model)
        assertTrue("${change.name}: a step-up is asked for", model.stepUp.visible.value)
        val handed = proof ?: runBlocking { withTimeout(5_000) { model.stepUp.client.verifyEmail("123456") } }.token!!
        proven()
        val from = posts.size
        model.stepUp.onVerified(handed)
        // A change sent to either server ends the wait, so one sent where it
        // should not be is told by the assertions, not by a timeout.
        until { model.uiState.value.error != null || posts.drop(from).any { post -> post.endsWith(":${change.path}") } }
        val sent = posts.drop(from)
        return Sent(
            model.uiState.value.error,
            sent.filter { post -> post.startsWith("here:") }.map { post -> post.substringAfter(':') },
            sent.filter { post -> post.startsWith("there:") }.map { post -> post.substringAfter(':') },
        )
    }

    // CONTROL: nothing switches, and each change reaches the server that
    // issued its proof.
    @Test
    fun `a change a step-up gates is sent to the server that issued the proof`() {
        val sent = gated.associate { change -> change.name to attempt(change) }
        assertEquals(gated.associate { change -> change.name to Sent(null, listOf(change.path), emptyList()) }, sent)
    }

    // Another server chosen once the step-up was proven, and the app's token
    // minted there: each change went to it, with the first server's proof.
    @Test
    fun `a change a step-up gates sends no server another's proof`() {
        val sent = gated.associate { change ->
            change.name to attempt(change, proven = {
                move()
                keep("token-there")
            })
        }
        assertEquals(
            "THE POINT: neither server is sent the change, and the user is told the server changed",
            gated.associate { change -> change.name to Sent(changed, emptyList(), emptyList()) },
            sent,
        )
    }

    @Test
    fun `a change a step-up gates sends a proof whose issuer is not known nowhere`() {
        val sent = gated.associate { change -> change.name to attempt(change, proof = "forged") }
        assertEquals(
            "THE POINT: neither server is sent the change, and the user is told the server changed",
            gated.associate { change -> change.name to Sent(changed, emptyList(), emptyList()) },
            sent,
        )
    }
}
