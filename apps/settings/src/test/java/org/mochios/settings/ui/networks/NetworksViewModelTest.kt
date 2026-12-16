// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.i18n.AppContext
import org.mochios.settings.R
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.Handle
import org.mochios.settings.api.NetworkAccount
import org.mochios.settings.api.NetworkRestoring
import org.mochios.settings.api.NetworksApi
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.prove
import org.mochios.settings.ui.login.proving
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Networks view model against a server: an OAuth link begun from the app
 * names the app's scheme and its PKCE challenge, keeps the verifier for the
 * return, and lands the link at the exchange; lists go up as one JSON list;
 * and a change signing in again would not undo waits for a step-up, whose
 * proof it carries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworksViewModelTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager

    /** Each request the server took: its path and its body, decoded. */
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** Holds an account test's answer back until a test lets it go. */
    @Volatile private var testGate: CountDownLatch? = null

    /** When the server began and finished each change, in order. */
    private val order = CopyOnWriteArrayList<String>()

    /** Whether the server refuses a home feed. */
    @Volatile private var homeRefused = false

    /** Holds an account's making or removal back while it is set, and whether the making is refused. */
    @Volatile private var accountGate: CountDownLatch? = null
    @Volatile private var createRefused = false

    /** Holds the list back while it is set. */
    @Volatile private var dataGate: CountDownLatch? = null

    /** Holds a handle's release back while it is set. */
    @Volatile private var releaseGate: CountDownLatch? = null

    /** Whether the server refuses a password, an account's keys, or a name's check. */
    @Volatile private var passwordRefused = false
    @Volatile private var keysRefused = false
    @Volatile private var keysReplaceRefused = false
    @Volatile private var availableRefused = false

    /**
     * Whether the identity directory confirmed a recovery key, and whether an
     * account's change is refused, with [updateReason] or with no reason.
     */
    @Volatile private var confirmed: Boolean? = null
    @Volatile private var updateRefused = false
    @Volatile private var updateReason = ""

    private fun refused(status: Int, error: String) =
        MockResponse().setResponseCode(status).setBody("""{"error": "$error"}""").setHeader("Content-Type", "application/json")

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
                val body = request.body.readUtf8()
                requests += path to body + "|" + request.getHeader("Authorization").orEmpty()
                return when (path) {
                    "settings/-/user/networks/data" -> {
                        dataGate?.await(5, TimeUnit.SECONDS)
                        json("""{"offered": true, "networks": ["fediverse"]}""")
                    }
                    "settings/-/user/networks/handle/available" ->
                        if (availableRefused) refused(400, "Checks are paused") else json("""{"available": true, "name": "alice"}""")
                    "settings/-/user/networks/account/keys" ->
                        if (keysRefused) refused(400, "No keys here") else json("""[{"kind": "signing", "algorithm": "p256", "created": 1}]""")
                    "settings/-/user/networks/account/keys/recovery" -> {
                        order += "recovery"
                        json("""{"public": "did:key:z", "private": "deadbeef"${confirmed?.let { ", \"confirmed\": $it" }.orEmpty()}}""")
                    }
                    "settings/-/user/networks/account/link" ->
                        if (body.contains("challenge=")) {
                            json("""{"url": "https://m.example/oauth/authorize", "nonce": "n1"}""")
                        } else {
                            json("""{"id": "l1"}""")
                        }
                    "settings/-/user/networks/account/aliases" -> json("""{"id": "f1"}""")
                    "settings/-/user/networks/account/test" -> {
                        order += "test"
                        testGate?.await(5, TimeUnit.SECONDS)
                        order += "tested"
                        json("""{"success": true, "message": "Connected"}""")
                    }
                    "settings/-/user/networks/account/update" -> {
                        order += "update"
                        when {
                            !updateRefused -> json("""{"id": "b1", "label": "Work"}""")
                            updateReason.isNotEmpty() -> refused(400, updateReason)
                            else -> json("{}").setResponseCode(400)
                        }
                    }
                    "settings/-/user/networks/account/home" -> {
                        order += "home"
                        if (homeRefused) {
                            MockResponse().setResponseCode(400).setBody("""{"error": "The feed is not public"}""").setHeader("Content-Type", "application/json")
                        } else {
                            json("""{"id": "b1", "home": "n"}""")
                        }
                    }
                    "settings/-/user/networks/account/password" -> {
                        order += "password"
                        if (passwordRefused) refused(500, "Not now") else json("""{"password": "s3cret"}""")
                    }
                    "settings/-/user/networks/account/create" -> {
                        accountGate?.await(5, TimeUnit.SECONDS)
                        if (createRefused) {
                            MockResponse().setResponseCode(500).setBody("""{"error": "Not now"}""").setHeader("Content-Type", "application/json")
                        } else {
                            json("""{"id": "b1", "type": "bluesky", "identifier": "alice.a.example"}""")
                        }
                    }
                    "settings/-/user/networks/account/remove" -> {
                        accountGate?.await(5, TimeUnit.SECONDS)
                        json("""{}""")
                    }
                    "settings/-/user/networks/handle/release" -> {
                        releaseGate?.await(5, TimeUnit.SECONDS)
                        json("""{"released": true}""")
                    }
                    "settings/-/user/networks/account/move" -> json("""{"id": "f1", "moved": "https://b.example/users/alice"}""")
                    "settings/-/user/networks/account/keys/replace" ->
                        if (keysReplaceRefused) refused(400, "Keys are locked") else json("""{"replaced": true}""")
                    "_/auth/oauth/exchange" -> json("""{"linked": "l2"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        })
        server.start()
        AppContext.set(context)
        FakeKeystore.install()
        session = SessionManager(context)
        runBlocking { session.signOut(session.occupant().session) }
    }

    // Each test's view model is cleared when it ends. A model left running
    // keeps collecting the link return, and when a later test changes it the
    // model's edit waits on the main thread that test's setup is holding.
    private val models = ViewModelStore()

    @After
    fun end() {
        releaseGate?.countDown()
        accountGate?.countDown()
        models.clear()
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private fun model(): NetworksViewModel {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val stepUp = SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context)))
        val made = NetworksViewModel(retrofit.create(NetworksApi::class.java), session, auth, stepUp)
        return ViewModelProvider(models, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = made as T
        })[NetworksViewModel::class.java]
    }

    /** Waits for [done], running the main looper the server's answers resume on. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun sent(path: String): List<Map<String, String>> = requests.filter { it.first == path }.map { (_, raw) ->
        raw.substringBefore("|").split("&").filter { it.contains("=") }.associate {
            val (k, v) = it.split("=", limit = 2)
            URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
        }
    }

    // A network switch moves when tapped, or for a removal once that is
    // confirmed, not once the server has answered and the list been read
    // again; it goes back when the server refuses.
    @Test
    fun `a network switch moves at once and back when the account cannot be made`() {
        accountGate = CountDownLatch(1)
        createRefused = true
        val model = model()
        until { model.uiState.value.data != null }
        val handle = Handle(name = "alice", domain = "a.example")
        model.create(handle, "bluesky")
        assertEquals(mapOf("a.example/alice/bluesky" to true), model.uiState.value.moving)
        accountGate!!.countDown()
        until { model.uiState.value.moving.isEmpty() }
        assertTrue(model.uiState.value.busy.isEmpty())
    }

    @Test
    fun `a network switched on for one handle leaves the same name on another domain alone`() {
        accountGate = CountDownLatch(1)
        val model = model()
        until { model.uiState.value.data != null }
        val one = Handle(name = "alice", domain = "a.example")
        val two = Handle(name = "alice", domain = "b.example")
        model.create(one, "fediverse")
        // THE POINT: the other domain's alice is neither moved nor busy, and
        // her own switch, tapped meanwhile, is taken and queued.
        assertEquals(setOf(networkKey(one, "fediverse")), model.uiState.value.moving.keys)
        assertFalse(networkKey(two, "fediverse") in model.uiState.value.busy)
        model.create(two, "fediverse")
        assertEquals(setOf(networkKey(one, "fediverse"), networkKey(two, "fediverse")), model.uiState.value.busy)
        accountGate!!.countDown()
        until { sent("settings/-/user/networks/account/create").size == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf("a.example", "b.example"), sent("settings/-/user/networks/account/create").map { it["domain"] })
    }

    @Test
    fun `a second handle's release, proven while the first still runs, is queued behind it and sent`() {
        releaseGate = CountDownLatch(1)
        val model = model()
        until { model.uiState.value.data != null }
        val one = Handle(name = "alice", domain = "a.example")
        val two = Handle(name = "bob", domain = "a.example")
        model.release(one)
        model.stepUp.prove("proof1")
        until { sent("settings/-/user/networks/handle/release").size == 1 }
        model.release(two)
        model.stepUp.prove("proof2")
        until { releaseKey(two) in model.uiState.value.busy }
        // THE POINT: both are busy under their own handle, neither dropped.
        assertEquals(setOf(releaseKey(one), releaseKey(two)), model.uiState.value.busy)
        releaseGate!!.countDown()
        until { sent("settings/-/user/networks/handle/release").size == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf("alice", "bob"), sent("settings/-/user/networks/handle/release").map { it["name"] })
    }

    @Test
    fun `a moved switch holds where it was moved until the list has been read again`() {
        val model = model()
        until { model.uiState.value.data != null }
        dataGate = CountDownLatch(1)
        model.create(Handle(name = "alice", domain = "a.example"), "fediverse")
        until { requests.count { it.first == "settings/-/user/networks/data" } == 2 && model.uiState.value.busy.isEmpty() }
        settle()
        // THE POINT: the account is made, but the list the switch falls back
        // to has not landed, so the switch stays where it was moved.
        assertEquals(mapOf("a.example/alice/fediverse" to true), model.uiState.value.moving)
        dataGate!!.countDown()
        until { model.uiState.value.moving.isEmpty() }
    }

    @Test
    fun `a new Bluesky account opens its keys on the recovery key's question`() {
        val model = model()
        until { model.uiState.value.data != null }
        model.create(Handle(name = "alice", domain = "a.example"), "bluesky")
        until { model.keysDialog.value?.keys != null }
        assertEquals("b1", model.keysDialog.value!!.account.id)
        assertTrue(model.keysDialog.value!!.offer)
    }

    @Test
    fun `a recovery key is made only with a step-up's proof, and held in the view model until its dialog closes`() {
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        model.openKeys(account, offer = true)
        until { model.keysDialog.value?.keys != null }
        model.recovery(account)
        // The key can take the account away, so nothing is sent before the step-up.
        assertTrue(model.stepUp.visible.value)
        assertTrue(sent("settings/-/user/networks/account/keys/recovery").isEmpty())
        model.stepUp.prove("proof")
        until { model.keysDialog.value?.secret?.isNotEmpty() == true }
        assertEquals(mapOf("id" to "b1", "token" to "proof"), sent("settings/-/user/networks/account/keys/recovery").single())
        // THE POINT: the key is the view model's, which outlives the screen,
        // and goes only when the dialog is closed.
        assertEquals("deadbeef", model.keysDialog.value!!.secret)
        assertFalse(model.keysDialog.value!!.offer)
        model.closeKeys()
        assertNull(model.keysDialog.value)
    }

    @Test
    fun `a recovery key the directory did not confirm is kept on show as unconfirmed, until one it confirms`() {
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        model.openKeys(account)
        fun make(answer: Boolean?) {
            confirmed = answer
            val made = sent("settings/-/user/networks/account/keys/recovery").size
            model.recovery(account)
            model.stepUp.prove("proof")
            until { sent("settings/-/user/networks/account/keys/recovery").size > made && model.uiState.value.busy.isEmpty() }
        }
        make(false)
        // THE POINT: the key may be in use, so it is shown all the same.
        assertEquals("deadbeef", model.keysDialog.value!!.secret)
        assertTrue(model.keysDialog.value!!.unconfirmed)
        make(true)
        assertFalse(model.keysDialog.value!!.unconfirmed)
        // A server from before it says neither, and its key was confirmed.
        make(null)
        assertFalse(model.keysDialog.value!!.unconfirmed)
    }

    @Test
    fun `a restored account is moved here onto the handle named, or refused in the server's words with the dialog left open`() {
        val model = model()
        until { model.uiState.value.data != null }
        val said = CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launchCollect(model, said)
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        var closed = 0
        val refusals = CopyOnWriteArrayList<String>()
        // What the change answered: the snackbar's words once moved, the
        // dialog's once refused.
        fun move(name: String): String {
            val spoken = said.size
            val told = refusals.size
            model.handle(account, name, "example.com") { if (it == null) closed++ else refusals += it }
            until { (said.size > spoken || refusals.size > told) && model.uiState.value.busy.isEmpty() }
            return if (refusals.size > told) refusals.last() else said.last()
        }
        assertEquals(context.getString(R.string.networks_moved), move("alicia_y"))
        // THE POINT: the move names the domain the user was shown, so the
        // server can refuse it if the account would now go elsewhere.
        assertEquals(listOf(mapOf("id" to "b1", "handle" to "alicia_y", "domain" to "example.com")), sent("settings/-/user/networks/account/update"))
        assertEquals(1, closed)
        val spoken = said.size
        updateRefused = true
        updateReason = "That handle is no longer free"
        assertEquals("That handle is no longer free", move("zoe"))
        updateReason = ""
        assertEquals(context.getString(R.string.networks_move_failed), move("zoe"))
        // Refused, the dialog stays open and is told why; the snackbar under
        // it is not.
        assertEquals(1, closed)
        assertEquals(spoken, said.size)
        collecting.cancel()
    }

    @Test
    fun `a restored account moves onto the domain the server names, or where it names none the one the user chose`() {
        val model = model()
        until { model.uiState.value.data != null }
        val said = CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launchCollect(model, said)
        fun move(account: NetworkAccount, domain: String) {
            val before = said.size
            model.handle(account, "alice", domain) {}
            until { said.size > before && model.uiState.value.busy.isEmpty() }
        }
        // A Bluesky account the server names its own domain for.
        move(NetworkAccount(id = "b1", type = "bluesky", hosted = true, restoring = NetworkRestoring(name = "alice", domain = "own.example")), "own.example")
        // A fediverse account it names none for, on the domain the user chose.
        move(NetworkAccount(id = "f1", type = "fediverse", hosted = true, restoring = NetworkRestoring(name = "alice")), "b.example")
        // THE POINT: each move names its domain.
        assertEquals(
            listOf(
                mapOf("id" to "b1", "handle" to "alice", "domain" to "own.example"),
                mapOf("id" to "f1", "handle" to "alice", "domain" to "b.example"),
            ),
            sent("settings/-/user/networks/account/update"),
        )
        collecting.cancel()
    }

    @Test
    fun `keys that cannot be read say why, and are read again on a retry`() {
        keysRefused = true
        val model = model()
        until { model.uiState.value.data != null }
        model.openKeys(NetworkAccount(id = "f1", type = "fediverse", hosted = true))
        until { model.keysDialog.value?.failure != null }
        assertEquals("No keys here", model.keysDialog.value!!.failure)
        assertNull(model.keysDialog.value!!.keys)
        keysRefused = false
        model.retryKeys()
        until { model.keysDialog.value?.keys != null }
        assertNull(model.keysDialog.value!!.failure)
        assertEquals(listOf("signing"), model.keysDialog.value!!.keys!!.map { it.kind })
    }

    @Test
    fun `a name whose availability cannot be read is a failure, with the server's reason, not an answer`() {
        val model = model()
        until { model.uiState.value.data != null }
        assertTrue(runBlocking { model.available("alice", "a.example") }.getOrThrow().available)
        availableRefused = true
        val result = runBlocking { model.available("alice", "a.example") }
        assertTrue(result.isFailure)
        assertEquals("Checks are paused", failureText(result.exceptionOrNull()!!, R.string.networks_check_failed))
    }

    @Test
    fun `a hosted account is removed only with a step-up's proof, its switch moving off once that is through`() {
        accountGate = CountDownLatch(1)
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "f1", type = "fediverse", hosted = true, identifier = "@alice@a.example")
        val removal = "settings/-/user/networks/account/remove"
        model.remove(account)
        // What it published and its followers do not come back, so nothing
        // is sent, and the switch does not move, before the step-up.
        assertTrue("a step-up is asked for", model.stepUp.visible.value)
        settle()
        assertTrue("nothing is sent before the step-up", sent(removal).isEmpty())
        assertTrue(model.uiState.value.moving.isEmpty())
        model.stepUp.cancel()
        settle()
        assertTrue("a cancelled step-up sends nothing", sent(removal).isEmpty())
        assertTrue(model.uiState.value.moving.isEmpty())
        model.remove(account)
        model.stepUp.prove("proof")
        // THE POINT: once through, the switch moves off at once, before the
        // server answers, and the removal carries the proof.
        assertEquals(mapOf("f1" to false), model.uiState.value.moving)
        until { sent(removal).isNotEmpty() }
        assertEquals(listOf(mapOf("id" to "f1", "token" to "proof")), sent(removal))
        accountGate!!.countDown()
        until { model.uiState.value.moving.isEmpty() }
    }

    @Test
    fun `a linked account is unlinked with no step-up, and sends no proof`() {
        val model = model()
        until { model.uiState.value.data != null }
        model.remove(NetworkAccount(id = "l1", type = "mastodon", identifier = "@bob@m.example", server = "m.example"))
        // Unlinking leaves what it published on its server.
        assertFalse(model.stepUp.visible.value)
        until { sent("settings/-/user/networks/account/remove").isNotEmpty() && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf(mapOf("id" to "l1")), sent("settings/-/user/networks/account/remove"))
    }

    /**
     * Acts through [act], which a step-up gates: nothing reaches [path] while
     * the step-up is open, nor once it is backed out of; acted on again and
     * verified with "proof", the change goes. Answers what [path] took.
     */
    private fun gated(model: NetworksViewModel, path: String, act: () -> Unit): List<Map<String, String>> {
        act()
        assertTrue("a step-up is asked for", model.stepUp.visible.value)
        settle()
        assertTrue("nothing is sent before the step-up", sent(path).isEmpty())
        model.stepUp.cancel()
        settle()
        assertTrue("a cancelled step-up sends nothing", sent(path).isEmpty())
        act()
        model.stepUp.prove("proof")
        until { sent(path).isNotEmpty() && model.uiState.value.busy.isEmpty() }
        return sent(path)
    }

    @Test
    fun `a handle is released only with a step-up's proof, and a cancelled step-up releases nothing`() {
        val model = model()
        until { model.uiState.value.data != null }
        val released = gated(model, "settings/-/user/networks/handle/release") {
            model.release(Handle(name = "alice", domain = "a.example"))
        }
        // THE POINT: the handle's accounts go with it, so the release carries the proof.
        assertEquals(listOf(mapOf("name" to "alice", "domain" to "a.example", "token" to "proof")), released)
    }

    @Test
    fun `an account is moved only with a step-up's proof, and its dialog closes once it has moved`() {
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "f1", type = "fediverse", hosted = true, identifier = "@alice@a.example")
        var closed = 0
        val moved = gated(model, "settings/-/user/networks/account/move") {
            model.move(account, " @alice@b.example ") { closed++ }
        }
        // THE POINT: the followers are moved for good, so the move carries the proof.
        assertEquals(listOf(mapOf("id" to "f1", "address" to "@alice@b.example", "token" to "proof")), moved)
        assertEquals(1, closed)
    }

    @Test
    fun `keys are replaced only with a step-up's proof, and read again once replaced`() {
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "f1", type = "fediverse", hosted = true)
        model.openKeys(account)
        until { model.keysDialog.value?.keys != null }
        val reads = sent("settings/-/user/networks/account/keys").size
        val replaced = gated(model, "settings/-/user/networks/account/keys/replace") { model.replaceKeys(account) }
        // THE POINT: what the account is known by elsewhere changes, so the replacement carries the proof.
        assertEquals(listOf(mapOf("id" to "f1", "token" to "proof")), replaced)
        until { sent("settings/-/user/networks/account/keys").size > reads && model.keysDialog.value?.keys != null }
    }

    @Test
    fun `an OAuth link names the app's scheme and challenge, keeps the verifier with the nonce, and opens the consent`() {
        val model = model()
        until { model.uiState.value.data != null }
        var linked = false
        model.link("mastodon", mapOf("server" to "mastodon.social"), oauth = true) { linked = true }
        // A link is no way to sign in, so it asks for no step-up.
        assertFalse(model.stepUp.visible.value)
        until { model.launch.value != null }
        val begun = sent("settings/-/user/networks/account/link").single()
        assertNull(begun["token"])
        assertEquals("mastodon", begun["type"])
        assertEquals("mastodon.social", begun["server"])
        assertEquals("mochi", begun["scheme"])
        assertTrue(begun["challenge"].orEmpty().length >= 43)
        assertEquals("https://m.example/oauth/authorize", model.launch.value)
        val ceremony = runBlocking { session.oauthLinkCeremony() }
        assertTrue(ceremony.hasVerifier)
        assertEquals("n1", ceremony.nonce)
        assertTrue(linked)
    }

    @Test
    fun `a form link names no scheme and says the account is linked`() {
        val model = model()
        until { model.uiState.value.data != null }
        val said = CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launchCollect(model, said)
        model.link("lemmy", mapOf("server" to "lemmy.world", "username" to "bob", "password" to "pw"), oauth = false) {}
        assertFalse(model.stepUp.visible.value)
        until { said.isNotEmpty() }
        collecting.cancel()
        val begun = sent("settings/-/user/networks/account/link").single()
        assertNull(begun["token"])
        assertNull(begun["scheme"])
        assertNull(begun["challenge"])
        assertEquals(context.getString(R.string.networks_linked), said.single())
        assertNull(model.launch.value)
    }

    @Test
    fun `the consent's return is landed at the exchange with the verifier and the settings token`() {
        runBlocking {
            session.keepToken("settings", "settings-token", session.moment())
            session.saveOAuthLinkVerifier("v".repeat(43), "n1")
        }
        val model = model()
        until { model.uiState.value.data != null }
        runBlocking { session.setOAuthLinkReturn("code1", null) }
        until { requests.any { it.first == "_/auth/oauth/exchange" } }
        val (_, raw) = requests.first { it.first == "_/auth/oauth/exchange" }
        assertTrue(raw.contains("\"code\":\"code1\""))
        assertTrue(raw.contains("\"verifier\":\"" + "v".repeat(43) + "\""))
        assertTrue(raw.endsWith("|Bearer settings-token"))
        until { runBlocking { !session.oauthLinkCeremony().hasVerifier } }
        assertFalse(model.uiState.value.isLoading)
    }

    @Test
    fun `a refused consent forgets the verifier and lands nothing`() {
        runBlocking {
            session.keepToken("settings", "settings-token", session.moment())
            session.saveOAuthLinkVerifier("v".repeat(43), "n1")
        }
        val model = model()
        until { model.uiState.value.data != null }
        runBlocking { session.setOAuthLinkReturn(null, "access_denied") }
        until { runBlocking { !session.oauthLinkCeremony().hasVerifier } }
        assertFalse(requests.any { it.first == "_/auth/oauth/exchange" })
    }

    @Test
    fun `aliases go up as one JSON list`() {
        val model = model()
        until { model.uiState.value.data != null }
        var saved = false
        model.aliases(NetworkAccount(id = "f1", type = "fediverse", hosted = true), listOf("@a@b.example", "@c@d.example")) { saved = true }
        until { saved }
        val body = sent("settings/-/user/networks/account/aliases").single()
        assertEquals("f1", body["id"])
        assertEquals("""["@a@b.example","@c@d.example"]""", body["aliases"])
    }

    @Test
    fun `a password asked with a home feed saves the home feed first, and a refused one makes no password`() {
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        model.openPassword(account)
        model.password(account, " Phone ", "n")
        // The password never expires, so nothing is sent before the step-up.
        assertTrue(model.stepUp.visible.value)
        settle()
        assertTrue(order.isEmpty())
        model.stepUp.prove("proof")
        until { model.passwordDialog.value?.password?.isNotEmpty() == true }
        // THE POINT: the home feed is saved, then the password made with the proof.
        assertEquals(listOf("home", "password"), order.toList())
        assertEquals(mapOf("id" to "b1", "feed" to "n"), sent("settings/-/user/networks/account/home").single())
        assertEquals(
            mapOf("id" to "b1", "name" to "Phone", "token" to "proof"),
            sent("settings/-/user/networks/account/password").single(),
        )
        // The password is the view model's, which outlives the screen, until the dialog closes.
        assertEquals("s3cret", model.passwordDialog.value!!.password)
        model.closePassword()
        assertNull(model.passwordDialog.value)

        order.clear()
        homeRefused = true
        model.openPassword(account)
        model.password(account, "Phone", NetworksViewModel.HOME_NEW)
        model.stepUp.prove("again")
        until { "password" !in model.uiState.value.busy && order.isNotEmpty() }
        settle()
        // THE POINT: a refused home feed stops there; no password is made.
        assertEquals(listOf("home"), order.toList())
        assertEquals("", model.passwordDialog.value!!.password)
        // And the dialog, still open, says why.
        assertEquals("The feed is not public", model.passwordDialog.value!!.refusal)
    }

    @Test
    fun `a change asked for from a dialog is refused into that dialog, not the snackbar under it`() {
        val model = model()
        until { model.uiState.value.data != null }
        val said = CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launchCollect(model, said)
        updateRefused = true
        updateReason = "That name is too long"
        val answers = CopyOnWriteArrayList<String?>()
        model.rename(NetworkAccount(id = "b1", type = "bluesky", hosted = true), "Work") { answers += it }
        until { answers.isNotEmpty() && model.uiState.value.busy.isEmpty() }
        settle()
        assertEquals(listOf<String?>("That name is too long"), answers)
        assertEquals(emptyList<String>(), said.toList())
        // A change made from the list itself is still said in the snackbar.
        model.toggleProfile(NetworkAccount(id = "b1", type = "bluesky", hosted = true))
        until { said.isNotEmpty() && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf("That name is too long"), said.toList())
        collecting.cancel()
    }

    @Test
    fun `a refused key replacement is said in the open Keys dialog, and cleared when another is asked for`() {
        keysReplaceRefused = true
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "f1", type = "fediverse", hosted = true)
        model.openKeys(account)
        until { model.keysDialog.value?.keys != null }
        model.replaceKeys(account)
        model.stepUp.prove("proof")
        until { model.keysDialog.value?.refusal != null && model.uiState.value.busy.isEmpty() }
        assertEquals("Keys are locked", model.keysDialog.value!!.refusal)
        keysReplaceRefused = false
        model.replaceKeys(account)
        model.stepUp.prove("again")
        until { sent("settings/-/user/networks/account/keys/replace").size == 2 && model.uiState.value.busy.isEmpty() }
        assertNull(model.keysDialog.value!!.refusal)
    }

    @Test
    fun `a password retried after a failed mint saves no second home feed`() {
        passwordRefused = true
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        model.openPassword(account)
        model.password(account, "Phone", NetworksViewModel.HOME_NEW)
        model.stepUp.prove("one")
        until { "password" in order && "password" !in model.uiState.value.busy }
        // A new feed names the home it replaces, none, so the server keeps a
        // home an earlier attempt made rather than making another.
        assertEquals(
            mapOf("id" to "b1", "feed" to "", "create" to "true", "previous" to ""),
            sent("settings/-/user/networks/account/home").single(),
        )
        // THE POINT: the dialog holds the account as the home feed's save
        // answered it, so the retry is not asked for a home feed again.
        val open = model.passwordDialog.value!!
        assertEquals("n", open.account.home)
        // The failed mint is said in the dialog.
        assertEquals("Not now", open.refusal)
        passwordRefused = false
        model.password(open.account, "Phone", null)
        model.stepUp.prove("two")
        until { model.passwordDialog.value?.password?.isNotEmpty() == true }
        assertNull(model.passwordDialog.value!!.refusal)
        assertEquals(1, sent("settings/-/user/networks/account/home").size)
        assertEquals(listOf("one", "two"), sent("settings/-/user/networks/account/password").map { it["token"] })
    }

    @Test
    fun `a new home feed names the home it replaces`() {
        val model = model()
        until { model.uiState.value.data != null }
        var saved = false
        model.home(NetworkAccount(id = "f1", type = "fediverse", hosted = true, home = "old"), NetworksViewModel.HOME_NEW) { saved = true }
        until { saved }
        assertEquals(
            mapOf("id" to "f1", "feed" to "", "create" to "true", "previous" to "old"),
            sent("settings/-/user/networks/account/home").single(),
        )
    }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    @Test
    fun `a change made while another account's test runs waits for it, both showing busy, instead of being dropped`() {
        val gate = CountDownLatch(1)
        testGate = gate
        val model = model()
        until { model.uiState.value.data != null }
        val account = NetworkAccount(id = "b1", type = "bluesky", hosted = true)
        model.test(account)
        until { requests.any { it.first == "settings/-/user/networks/account/test" } }
        var saved = 0
        model.rename(account, "Work") { saved++ }
        model.rename(account, "Work") { saved++ }
        assertEquals(setOf("b1", "profile"), model.uiState.value.busy)
        settle()
        assertTrue(sent("settings/-/user/networks/account/update").isEmpty())
        gate.countDown()
        until { saved > 0 && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf("Work"), sent("settings/-/user/networks/account/update").map { it["label"] })
        assertEquals(1, saved)
        // One at a time, in the order tapped: the change waited for the test's answer.
        assertEquals(listOf("test", "tested", "update"), order)
    }

    private fun kotlinx.coroutines.CoroutineScope.launchCollect(model: NetworksViewModel, into: MutableList<String>) =
        launch { model.messages.collect { into += it } }
}
