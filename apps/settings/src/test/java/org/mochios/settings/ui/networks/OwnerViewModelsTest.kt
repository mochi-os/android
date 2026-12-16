// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import android.os.Looper
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.settings.R
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.DomainsApi
import org.mochios.settings.api.NetworksApi
import org.mochios.settings.api.SessionsApi
import org.mochios.settings.api.SystemStatusApi
import org.mochios.settings.ui.Hold
import org.mochios.settings.ui.Sent
import org.mochios.settings.ui.handles.GiveRefusal
import org.mochios.settings.ui.handles.SystemHandlesViewModel
import org.mochios.settings.ui.home.SettingsHomeViewModel
import org.mochios.settings.ui.login.SettingsStepUpClient
import org.mochios.settings.ui.login.prove
import org.mochios.settings.ui.login.proving
import org.mochios.settings.ui.sessions.SessionsViewModel
import org.mochios.settings.ui.systemstatus.SystemStatusViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The Sessions screen's sign-ins and the Status screen's other networks,
 * against a server, and the Status screen left as a request waits.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnerViewModelsTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** Whether the server says it offers other networks. */
    @Volatile private var offered = true

    /** How many tokens the sessions answer still lists. */
    @Volatile private var signins = 1

    /** How many handles the registry says the search matches. */
    @Volatile private var matched = 60

    /** Why the server refuses a gift, empty for one it makes. */
    @Volatile private var refusal = ""

    /** The status a refused gift answers: 404 for a user the server does not know. */
    @Volatile private var refusalCode = 400

    /** Whether the handles list says the core gives handles; null leaves the field out, as a settings app before it did. */
    @Volatile private var gives: Boolean? = true

    /** Holds the first handle release back until a test lets it go. */
    @Volatile private var releasing: java.util.concurrent.CountDownLatch? = null

    /** When the server began and finished each change, in order. */
    private val order = CopyOnWriteArrayList<String>()

    /** The query of each registry request, in order. */
    private val registry = CopyOnWriteArrayList<Map<String, String>>()

    /** The request whose answer is held back while the screen is left, if any. */
    @Volatile private var hold: Hold? = null

    /** Every request the client sends, whether or not it reaches the server. */
    private val sent = Sent()

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
                requests += path to request.body.readUtf8()
                hold?.pass(path)
                return when (path) {
                    "settings/-/system/update/install" -> json("""{"ok": true}""")
                    "settings/-/user/account/sessions" -> json(
                        """{"sessions": [], "passwords": [{"hash": "p", "kind": "password", "used": 5}],
                           "signins": [${if (signins > 0) """{"hash": "s", "kind": "signin", "used": 1}""" else ""}]}""",
                    )
                    "settings/-/user/account/token/revoke" -> {
                        signins = 0
                        json("""{"ok": true}""")
                    }
                    "settings/-/system/settings/list" -> json("""{"settings": [], "server": {}}""")
                    "settings/-/system/networks" -> json(
                        """{"development": true, "networks": {"matrix": {"state": "working", "keys": [{"domain": "m.example", "key": "ed25519:a"}]}}}""",
                    )
                    "settings/-/system/networks/key/replace" -> json("""{"key": "ed25519:b"}""")
                    "settings/-/domains/data" -> json("""{"domains": [], "admin": true}""")
                    "settings/-/user/networks/data" -> json("""{"offered": $offered}""")
                    "settings/-/system/handles/release" -> {
                        order += "release"
                        releasing?.let { gate ->
                            releasing = null
                            gate.await(5, TimeUnit.SECONDS)
                        }
                        order += "released"
                        json("{}")
                    }
                    "settings/-/system/handles/give" -> {
                        if (refusal.isEmpty()) {
                            json("""{"given": true, "name": "bob", "domain": "a.example"}""")
                        } else {
                            json("""{"error": "$refusal"}""").setResponseCode(refusalCode)
                        }
                    }
                    "settings/-/system/handles/list" -> {
                        val query = request.requestUrl!!.let { url -> url.queryParameterNames.associateWith { url.queryParameter(it).orEmpty() } }
                        registry += query
                        val offset = query["offset"]!!.toInt()
                        val page = (offset until minOf(offset + query["limit"]!!.toInt(), matched))
                            .joinToString(",") { """{"domain": "a.example", "name": "name$it"}""" }
                        val give = gives?.let { """, "give": $it""" }.orEmpty()
                        json("""{"handles": [$page], "count": $matched, "domains": ["a.example"]$give}""")
                    }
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

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private val retrofit by lazy {
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().addInterceptor(sent).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private fun handlesModel() = SystemHandlesViewModel(
        retrofit.create(NetworksApi::class.java),
        SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))),
    )

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    private fun form(path: String): Map<String, String> = requests.last { it.first == path }.second
        .split("&").filter { it.contains("=") }
        .associate { it.split("=", limit = 2).let { (k, v) -> URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8") } }

    @Test
    fun `the registry is searched and paged on the server, a new search from the first page`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        assertEquals(mapOf("search" to "", "limit" to "25", "offset" to "0"), registry.last())
        assertEquals(60, model.uiState.value.count)
        assertEquals("name0", model.uiState.value.handles.first().name)
        // On the first page there is no previous one to ask for.
        model.previousPage()
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        assertEquals(1, registry.size)
        model.nextPage()
        until { registry.size == 2 && !model.uiState.value.isLoading }
        assertEquals("25", registry.last()["offset"])
        assertEquals("name25", model.uiState.value.handles.first().name)
        model.nextPage()
        until { registry.size == 3 && !model.uiState.value.isLoading }
        assertEquals("50", registry.last()["offset"])
        // The last page: no further.
        model.nextPage()
        model.previousPage()
        until { registry.size == 4 && !model.uiState.value.isLoading }
        assertEquals("25", registry.last()["offset"])
        model.setSearch("ali")
        until { registry.size == 5 && !model.uiState.value.isLoading }
        assertEquals(mapOf("search" to "ali", "limit" to "25", "offset" to "0"), registry.last())
        model.nextPage()
        until { registry.size == 6 && !model.uiState.value.isLoading }
        assertEquals("25", registry.last()["offset"])
        // A new page size starts from the first page.
        model.setLimit(10)
        until { registry.size == 7 && !model.uiState.value.isLoading }
        assertEquals(mapOf("search" to "ali", "limit" to "10", "offset" to "0"), registry.last())
    }

    @Test
    fun `a page left past the end steps back to the last page with handles`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        model.nextPage()
        until { registry.size == 2 && !model.uiState.value.isLoading }
        model.nextPage()
        until { registry.size == 3 && !model.uiState.value.isLoading }
        // The page's handles go, as a release of the last of them leaves it.
        matched = 50
        model.refresh(quiet = true)
        until { registry.size == 5 && model.uiState.value.handles.firstOrNull()?.name == "name25" }
        assertEquals("50", registry[3]["offset"])
        assertEquals("25", registry[4]["offset"])
        assertEquals(25, model.uiState.value.offset)
        assertEquals("name25", model.uiState.value.handles.first().name)
    }

    @Test
    fun `a sign-in is revoked by its hash and the list is read again`() {
        val model = SessionsViewModel(retrofit.create(SessionsApi::class.java))
        until { !model.uiState.value.isLoading }
        assertEquals(listOf("s"), model.uiState.value.signins.map { it.hash })
        assertEquals(listOf("p"), model.uiState.value.passwords.map { it.hash })
        var closed = false
        model.revokeToken("s") { closed = true }
        until { closed && model.uiState.value.signins.isEmpty() && !model.uiState.value.isLoading }
        assertEquals("s", form("settings/-/user/account/token/revoke")["hash"])
    }

    @Test
    fun `a Matrix server key is replaced with the step-up's proof`() {
        val model = SystemStatusViewModel(
            retrofit.create(SystemStatusApi::class.java),
            retrofit.create(NetworksApi::class.java),
            SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))),
        )
        until { !model.uiState.value.isLoading }
        assertEquals("ed25519:a", model.uiState.value.networks?.networks?.get("matrix")?.keys?.single()?.key)
        model.replaceServerKey("m.example")
        assertTrue(model.stepUp.visible.value)
        model.stepUp.prove("proof")
        until { requests.any { it.first == "settings/-/system/networks/key/replace" } && model.uiState.value.replacing == null }
        assertEquals(mapOf("domain" to "m.example", "token" to "proof"), form("settings/-/system/networks/key/replace"))
    }

    private fun statusModel() = SystemStatusViewModel(
        retrofit.create(SystemStatusApi::class.java),
        retrofit.create(NetworksApi::class.java),
        SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))),
    )

    /**
     * The Status screen left as its request for [path] waits, sent as it
     * opens or, with [ask], by what [ask] does once it has opened: what it
     * shows and every request sent, as it is left and once the answer has
     * had time to land.
     */
    private fun statusLeft(path: String, ask: ((SystemStatusViewModel) -> Unit)? = null): Pair<List<Any?>, List<Any?>> {
        val held = Hold(path)
        if (ask == null) hold = held
        val model = statusModel()
        if (ask != null) {
            until { !model.uiState.value.isLoading }
            hold = held
            ask(model)
        }
        return held.leave(model) { listOf(model.uiState.value, sent.paths.toList()) }
    }

    /** An update installed, with the step-up's proof. */
    private fun install(model: SystemStatusViewModel) {
        model.installUpdate()
        model.stepUp.prove("proof")
    }

    /** A Matrix server key replaced, with the step-up's proof. */
    private fun replace(model: SystemStatusViewModel) {
        model.replaceServerKey("m.example")
        model.stepUp.prove("proof")
    }

    // The Status screen left as it reads the server: the catch around each
    // read took the cancellation for the server failing and showed an error,
    // or, around a read the screen can do without, went on to the next read
    // and showed what it had.
    @Test
    fun `a status read left as it reads the settings shows no error`() {
        val (left, after) = statusLeft("settings/-/system/settings/list")
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `a status read left as it reads the update asks nothing more`() {
        val (left, after) = statusLeft("settings/-/system/update")
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `a status read left as it reads the peers asks nothing more`() {
        val (left, after) = statusLeft("settings/-/system/peers")
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `a status read left as it reads the other networks shows nothing`() {
        val (left, after) = statusLeft("settings/-/system/networks")
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `an update install left as it is sent shows no error`() {
        val (left, after) = statusLeft("settings/-/system/update/install", ::install)
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `an update install left as the update is read again shows nothing`() {
        val (left, after) = statusLeft("settings/-/system/update", ::install)
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `a server key replacement left as it is sent shows no error`() {
        val (left, after) = statusLeft("settings/-/system/networks/key/replace", ::replace)
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `a server key replacement left as the networks are read again shows nothing`() {
        val (left, after) = statusLeft("settings/-/system/networks", ::replace)
        assertEquals("THE POINT: nothing written or asked once left", left, after)
    }

    @Test
    fun `home lists Networks where the server offers them, and not where it does not`() {
        val model = SettingsHomeViewModel(retrofit.create(DomainsApi::class.java), retrofit.create(NetworksApi::class.java))
        until { model.state.value.hasNetworks && model.state.value.isAdmin }
        offered = false
        model.refresh()
        until { !model.state.value.hasNetworks }
    }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    @Test
    fun `a handle released while another's release runs waits for it, both showing busy, instead of being dropped`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        releasing = gate
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        val (first, second) = model.uiState.value.handles.take(2)
        model.release(first)
        model.stepUp.prove("one")
        until { requests.any { it.first == "settings/-/system/handles/release" } }
        model.release(second)
        model.stepUp.prove("two")
        until { model.uiState.value.busy.size == 2 }
        assertEquals(setOf("a.example/name0", "a.example/name1"), model.uiState.value.busy)
        settle()
        assertEquals(1, requests.count { it.first == "settings/-/system/handles/release" })
        gate.countDown()
        until { requests.count { it.first == "settings/-/system/handles/release" } == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("name" to "name1", "domain" to "a.example", "token" to "two"), form("settings/-/system/handles/release"))
        // One at a time, in the order tapped: the second waited for the first's answer.
        assertEquals(listOf("release", "released", "release", "released"), order)
    }

    @Test
    fun `a handle is released only with a step-up's proof, which the release carries`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        model.release(model.uiState.value.handles.first())
        // THE POINT: nothing is sent before the step-up, and the release carries its proof.
        assertTrue(model.stepUp.visible.value)
        settle()
        assertTrue(requests.none { it.first == "settings/-/system/handles/release" })
        model.stepUp.prove("proof")
        until { requests.any { it.first == "settings/-/system/handles/release" } && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("name" to "name0", "domain" to "a.example", "token" to "proof"), form("settings/-/system/handles/release"))
    }

    @Test
    fun `a handle is given to the user named and the list read again, or refused in the server's words with the dialog left open`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        val said = CopyOnWriteArrayList<String>()
        val collecting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            model.messages.collect { said += it }
        }
        // Subscribed before the first gift: a message emitted with no
        // collector yet is dropped.
        shadowOf(Looper.getMainLooper()).idle()
        var closed = 0
        val refusals = CopyOnWriteArrayList<GiveRefusal>()
        fun give(username: String, name: String): String {
            val before = said.size
            model.give(username, name, "a.example") { if (it == null) closed++ else refusals += it }
            until { said.size > before && model.uiState.value.busy.isEmpty() }
            return said.last()
        }
        val reads = registry.size
        assertEquals(context.getString(R.string.handles_given), give("bob@example.com", "bob"))
        // THE POINT: the gift names the user, the handle and its domain.
        assertEquals(mapOf("username" to "bob@example.com", "name" to "bob", "domain" to "a.example"), form("settings/-/system/handles/give"))
        assertEquals(1, closed)
        // The registry is read again, to show the handle given.
        until { registry.size > reads }
        // Refused, the dialog stays open and is told why; the snackbar under
        // it is not.
        refusal = "That user is suspended"
        val before = said.size
        model.give("carol@example.com", "carol", "a.example") { if (it == null) closed++ else refusals += it }
        until { refusals.isNotEmpty() && model.uiState.value.busy.isEmpty() }
        assertEquals(listOf(GiveRefusal("That user is suspended", user = false)), refusals)
        assertEquals("carol@example.com", form("settings/-/system/handles/give")["username"])
        assertEquals(1, closed)
        assertEquals(before, said.size)
        // A user the server does not know is the user field's to say.
        refusal = "User not found"
        refusalCode = 404
        model.give("dave@example.com", "dave", "a.example") { if (it == null) closed++ else refusals += it }
        until { refusals.size == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals(GiveRefusal("User not found", user = true), refusals.last())
        collecting.cancel()
    }

    @Test
    fun `a gift is offered only where the server's core gives handles`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        assertTrue(model.uiState.value.offering)
        // THE POINT: a core without mochi.handle.give, and a settings app
        // that predates the field: no gift offered, the domains still listed.
        for (answer in listOf(false, null)) {
            gives = answer
            val older = handlesModel()
            until { !older.uiState.value.isLoading }
            assertTrue("offered with give=$answer", !older.uiState.value.offering)
            assertEquals(listOf("a.example"), older.uiState.value.domains)
        }
    }

    @Test
    fun `a name the registry cannot check is a failure, not an answer`() {
        val model = handlesModel()
        until { !model.uiState.value.isLoading }
        // The server here has no availability check, so the check fails.
        assertTrue(kotlinx.coroutines.runBlocking { model.available("alice", "a.example") }.isFailure)
    }
}
