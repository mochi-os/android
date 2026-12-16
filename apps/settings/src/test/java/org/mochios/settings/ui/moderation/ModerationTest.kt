// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.moderation

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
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
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.BlockedDomain
import org.mochios.settings.api.BlockedPerson
import org.mochios.settings.api.FediverseHost
import org.mochios.settings.api.ModerationApi
import org.mochios.settings.api.Report
import org.mochios.settings.api.ReportAccount
import org.mochios.settings.api.ReportParty
import org.mochios.settings.api.SystemBlocks
import org.mochios.settings.api.SystemHosts
import org.mochios.settings.api.XmppHealth
import org.mochios.settings.api.XmppLink
import org.mochios.settings.ui.Hold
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
import java.util.concurrent.TimeUnit

/** The owner's Reports, Blocks and Federation screens (the federation plan, phase 40). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModerationTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()

    /** Holds the hosts' answer while it is set. */
    @Volatile private var hold: java.util.concurrent.CountDownLatch? = null

    /** Holds a block's add back while it is set. */
    @Volatile private var adding: java.util.concurrent.CountDownLatch? = null

    /** When the server began and finished each change, in order. */
    private val order = CopyOnWriteArrayList<String>()

    /** Holds the next report's resolve back while it is set, and whether a second report is listed. */
    @Volatile private var resolving: java.util.concurrent.CountDownLatch? = null
    @Volatile private var second = false

    /** The request whose answer is held back while the screen is left, if any. */
    @Volatile private var leaving: Hold? = null

    /** What collects each view model's messages, cancelled as the test ends. */
    private val collectors = CopyOnWriteArrayList<Job>()

    private val flag = Report(
        id = "r1",
        network = "fediverse",
        reporter = ReportParty(id = "https://remote.example/actor", name = "remote.example", blockable = true, host = "remote.example"),
        person = ReportParty(id = "https://example.com/~f1", name = "@alice@example.com", blockable = false, host = ""),
        user = "u-alice",
        account = ReportAccount(username = "alice@example.com", status = "active"),
    )

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().removePrefix("/")
                requests += path to request.body.readUtf8()
                leaving?.pass(path.substringBefore("?"))
                return when (path.substringBefore("?")) {
                    "settings/-/system/reports/list" -> json(
                        """{"reports": [{"id": "r1", "network": "fediverse", "reporter": {"id": "https://remote.example/actor", "name": "remote.example", "blockable": true, "host": "remote.example"},
                           "person": null, "room": {"id": "!r:remote.example", "name": "Lobby"}, "objects": [], "created": 1700000000, "resolved": 0, "outcome": ""}""" +
                            (if (second) """, {"id": "r2", "network": "fediverse", "reporter": null, "person": null, "room": null, "objects": [], "created": 1700000001, "resolved": 0, "outcome": ""}""" else "") + "]}",
                    )
                    "settings/-/system/reports/resolve" -> {
                        order += "resolve"
                        resolving?.let { gate ->
                            resolving = null
                            gate.await(5, TimeUnit.SECONDS)
                        }
                        order += "resolved"
                        json("""{"resolved": true}""")
                    }
                    "settings/-/system/blocks/list" -> json("""{"domains": [{"domain": "spam.example", "created": 1}], "people": []}""")
                    "settings/-/system/blocks/add", "settings/-/system/blocks/remove" -> {
                        order += path.substringAfterLast("/")
                        if (path == "settings/-/system/blocks/add") adding?.await(5, TimeUnit.SECONDS)
                        order += path.substringAfterLast("/") + "d"
                        json(
                            """{"domains": [{"domain": "spam.example", "created": 1}], "people": [{"actor": "xmpp:troll@chat.example", "created": 2}]}""",
                        )
                    }
                    "settings/-/system/hosts" -> hold?.await(5, TimeUnit.SECONDS).let { json(
                        """{"fediverse": [{"host": "z.example", "limited": true}, {"host": "a.example"}], "matrix": [],
                           "xmpp": {"links": [], "sessions": {"clients": 3, "accounts": 1}}}""",
                    ) }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        })
        server.start()
    }

    @After
    fun end() {
        collectors.forEach { collector -> collector.cancel() }
        leaving?.release()
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private val retrofit by lazy {
        Retrofit.Builder().baseUrl(server.url("/")).addConverterFactory(GsonConverterFactory.create()).build()
    }

    private val api by lazy { retrofit.create(ModerationApi::class.java) }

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
    fun `a report offers the reporter's server and a suspension, never a block of someone here`() {
        assertEquals(
            listOf(ReportAction.Server("remote.example"), ReportAction.Suspend("alice@example.com")),
            reportActions(flag),
        )
    }

    @Test
    fun `a report about someone elsewhere offers them and their server, a suspended user no suspension`() {
        val remote = flag.copy(
            reporter = ReportParty(id = "https://example.com/~f1", name = "@alice@example.com"),
            person = ReportParty(id = "https://spam.example/u/bot", name = "@bot@spam.example", blockable = true, host = "spam.example"),
            account = ReportAccount(username = "bot", status = "suspended"),
        )
        assertEquals(
            listOf(ReportAction.Person("https://spam.example/u/bot", "@bot@spam.example"), ReportAction.Server("spam.example")),
            reportActions(remote),
        )
        // One server, both parties on it, is offered once.
        assertEquals(
            listOf(ReportAction.Server("remote.example")),
            reportActions(flag.copy(person = flag.reporter.copy(blockable = false), account = null)),
        )
    }

    @Test
    fun `blocks list servers and people by what they name, an XMPP address shown without its scheme`() {
        val rows = blockRows(SystemBlocks(domains = listOf(BlockedDomain("spam.example", 1)), people = listOf(BlockedPerson("xmpp:troll@chat.example", 2), BlockedPerson("@bot:matrix.example", 3))))
        assertEquals(listOf("@bot:matrix.example", "spam.example", "xmpp:troll@chat.example"), rows.map { it.key })
        assertEquals(listOf(true, false, true), rows.map { it.person })
        assertEquals("troll@chat.example", rows.last().label)
    }

    @Test
    fun `a blocked person is shown by their name with their address beneath, or their address alone`() {
        val rows = blockRows(
            SystemBlocks(
                domains = listOf(BlockedDomain("m.example", 1)),
                people = listOf(
                    BlockedPerson("https://a.example/users/zed", name = "Zed", address = "@zed@a.example", created = 2),
                    BlockedPerson("https://b.example/users/amy", address = "@amy@b.example", created = 3),
                    BlockedPerson("xmpp:troll@chat.example", created = 4),
                ),
            ),
        )
        // Sorted by what is shown, not by the id the server keeps.
        assertEquals(listOf("@amy@b.example", "m.example", "troll@chat.example", "Zed"), rows.map { it.label })
        assertEquals(listOf("", "", "", "@zed@a.example"), rows.map { it.address })
        // Unblocking still names the person as the server keeps them.
        assertEquals("https://a.example/users/zed", rows.last().key)
    }

    @Test
    fun `servers are listed by name`() {
        val hosts = hostsOrdered(SystemHosts(fediverse = listOf(FediverseHost("z.example"), FediverseHost("a.example")), xmpp = XmppHealth(links = listOf(XmppLink("b.example", "x.example"), XmppLink("b.example", "a.example")))))
        assertEquals(listOf("a.example", "z.example"), hosts.fediverse.map { it.host })
        assertEquals(listOf("a.example", "x.example"), hosts.xmpp.links.map { it.domain })
    }

    @Test
    fun `reports are read by state, dismissed, blocked by their server and suspended with the step-up's proof`() {
        val model = SystemReportsViewModel(api, SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))))
        until { !model.uiState.value.isLoading }
        assertEquals("Lobby", model.uiState.value.reports.single().room?.name)
        assertTrue(requests.any { it.first == "settings/-/system/reports/list?state=open" })
        model.show(ReportState.RESOLVED)
        until { requests.any { it.first == "settings/-/system/reports/list?state=resolved" } && !model.uiState.value.isLoading }

        model.dismiss(flag)
        until { requests.any { it.first == "settings/-/system/reports/resolve" } && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("id" to "r1", "outcome" to "dismissed"), form("settings/-/system/reports/resolve"))

        model.act(flag, ReportAction.Server("remote.example"))
        until { requests.count { it.first == "settings/-/system/reports/resolve" } == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("id" to "r1", "outcome" to "blocked", "target" to "remote.example"), form("settings/-/system/reports/resolve"))

        model.act(flag, ReportAction.Suspend("alice@example.com"))
        assertTrue(model.stepUp.visible.value)
        assertEquals(2, requests.count { it.first == "settings/-/system/reports/resolve" })
        model.stepUp.prove("proof")
        until { requests.count { it.first == "settings/-/system/reports/resolve" } == 3 && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("id" to "r1", "outcome" to "suspended", "token" to "proof"), form("settings/-/system/reports/resolve"))
    }

    @Test
    fun `a block is added and lifted by its full address, and the list is the server's answer`() {
        val model = SystemBlocksViewModel(api)
        until { !model.uiState.value.isLoading }
        assertEquals(listOf("spam.example"), model.uiState.value.rows.map { it.key })
        var cleared = false
        model.block(" troll@chat.example ") { cleared = true }
        until { cleared }
        assertEquals(mapOf("target" to "troll@chat.example"), form("settings/-/system/blocks/add"))
        assertEquals(listOf("spam.example", "xmpp:troll@chat.example"), model.uiState.value.rows.map { it.key })
        model.unblock(model.uiState.value.rows.last())
        until { requests.any { it.first == "settings/-/system/blocks/remove" } && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("target" to "xmpp:troll@chat.example"), form("settings/-/system/blocks/remove"))
    }

    @Test
    fun `federation reads the servers in order`() {
        val model = SystemFederationViewModel(api)
        // The screen runs the poll while it is started.
        val poll = CoroutineScope(Dispatchers.Main).launch { model.poll() }
        until { model.uiState.value.hosts != null }
        poll.cancel()
        val hosts = model.uiState.value.hosts!!
        assertEquals(listOf("a.example", "z.example"), hosts.fediverse.map { it.host })
        assertTrue(hosts.fediverse.last().limited)
        assertEquals(3L, hosts.xmpp.sessions.clients)
    }

    @Test
    fun `a poll stopped mid-read shows no error on return`() {
        hold = java.util.concurrent.CountDownLatch(1)
        val model = SystemFederationViewModel(api)
        val poll = CoroutineScope(Dispatchers.Main).launch { model.poll() }
        until { requests.any { it.first == "settings/-/system/hosts" } }
        // The screen goes to the background with the read under way.
        poll.cancel()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        hold?.countDown()
        assertNull(model.uiState.value.error)
    }

    @Test
    fun `federation asks nothing until the screen runs its poll`() {
        SystemFederationViewModel(api)
        repeat(40) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        assertTrue(requests.none { it.first == "settings/-/system/hosts" })
    }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    @Test
    fun `a block lifted while another is being added waits for it, both showing busy, instead of being dropped`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        adding = gate
        val model = SystemBlocksViewModel(api)
        until { !model.uiState.value.isLoading }
        val spam = model.uiState.value.rows.single()
        var cleared = false
        model.block("troll@chat.example") { cleared = true }
        until { requests.any { it.first == "settings/-/system/blocks/add" } }
        model.unblock(spam)
        assertEquals(setOf("add", spam.key), model.uiState.value.busy)
        settle()
        assertTrue(requests.none { it.first == "settings/-/system/blocks/remove" })
        gate.countDown()
        until { cleared && requests.any { it.first == "settings/-/system/blocks/remove" } && model.uiState.value.busy.isEmpty() }
        assertEquals(mapOf("target" to "spam.example"), form("settings/-/system/blocks/remove"))
        // One at a time, in the order tapped: the unblock waited for the add's answer.
        assertEquals(listOf("add", "addd", "remove", "removed"), order)
    }

    @Test
    fun `a report dismissed while another's is resolved waits for it, both showing busy, instead of being dropped`() {
        second = true
        val gate = java.util.concurrent.CountDownLatch(1)
        resolving = gate
        val model = SystemReportsViewModel(api, SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))))
        until { !model.uiState.value.isLoading }
        val (first, other) = model.uiState.value.reports
        model.dismiss(first)
        until { requests.any { it.first == "settings/-/system/reports/resolve" } }
        model.dismiss(other)
        assertEquals(setOf("r1", "r2"), model.uiState.value.busy)
        settle()
        assertEquals(1, requests.count { it.first == "settings/-/system/reports/resolve" })
        gate.countDown()
        until { requests.count { it.first == "settings/-/system/reports/resolve" } == 2 && model.uiState.value.busy.isEmpty() }
        assertEquals("r2", form("settings/-/system/reports/resolve")["id"])
        // One at a time, in the order tapped: the second waited for the first's answer.
        assertEquals(listOf("resolve", "resolved", "resolve", "resolved"), order)
    }

    private fun reportsModel() =
        SystemReportsViewModel(api, SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))))

    /** What [messages] tells from now on, until the test ends. */
    private fun told(messages: SharedFlow<String>): List<String> {
        val out = CopyOnWriteArrayList<String>()
        collectors += CoroutineScope(Dispatchers.Unconfined).launch { messages.collect { message -> out += message } }
        return out
    }

    // The screen left as it reads the server or a change goes: the catch
    // around the request took the cancellation for the server failing, and
    // showed an error or told the change failed.
    @Test
    fun `blocks read as the screen is left show no error`() {
        val held = Hold("settings/-/system/blocks/list").also { leaving = it }
        val model = SystemBlocksViewModel(api)
        val (left, after) = held.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `a block added as the screen is left tells nothing`() {
        val model = SystemBlocksViewModel(api)
        until { !model.uiState.value.isLoading }
        val said = told(model.messages)
        val held = Hold("settings/-/system/blocks/add").also { leaving = it }
        model.block("troll@chat.example")
        val (left, after) = held.leave(model) { said.toList() }
        assertEquals("THE POINT: nothing told once left", left, after)
    }

    @Test
    fun `reports read as the screen is left show no error`() {
        val held = Hold("settings/-/system/reports/list").also { leaving = it }
        val model = reportsModel()
        val (left, after) = held.leave(model) { model.uiState.value }
        assertEquals("THE POINT: nothing written once left, no error least of all", left, after)
    }

    @Test
    fun `a report dismissed as the screen is left tells nothing`() {
        val model = reportsModel()
        until { !model.uiState.value.isLoading }
        val said = told(model.messages)
        val held = Hold("settings/-/system/reports/resolve").also { leaving = it }
        model.dismiss(flag)
        val (left, after) = held.leave(model) { said.toList() }
        assertEquals("THE POINT: nothing told once left", left, after)
    }
}
