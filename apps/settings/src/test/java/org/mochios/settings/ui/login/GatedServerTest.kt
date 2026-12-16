// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.login

import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.mochios.android.api.ApiClient
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.auth.AuthApi
import org.mochios.android.auth.AuthRepository
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.auth.TokenApi
import org.mochios.android.files.Downloads
import org.mochios.android.files.FileStore
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.ConnectedAccount
import org.mochios.settings.api.DomainsApi
import org.mochios.settings.api.Handle
import org.mochios.settings.api.ModerationApi
import org.mochios.settings.api.NetworkAccount
import org.mochios.settings.api.NetworksApi
import org.mochios.settings.api.RegistryAccount
import org.mochios.settings.api.RegistryHandle
import org.mochios.settings.api.Report
import org.mochios.settings.api.SystemDocumentsApi
import org.mochios.settings.api.SystemSettingsApi
import org.mochios.settings.api.SystemStatusApi
import org.mochios.settings.api.SystemUser
import org.mochios.settings.api.SystemUsersApi
import org.mochios.settings.ui.account.AccountViewModel
import org.mochios.settings.ui.accounts.ConnectedAccountsViewModel
import org.mochios.settings.ui.domains.DomainsViewModel
import org.mochios.settings.ui.handles.SystemHandlesViewModel
import org.mochios.settings.ui.moderation.ReportAction
import org.mochios.settings.ui.moderation.SystemReportsViewModel
import org.mochios.settings.ui.networks.FakeKeystore
import org.mochios.settings.ui.networks.NetworksViewModel
import org.mochios.settings.ui.systemdocuments.SystemDocumentsViewModel
import org.mochios.settings.ui.systemsettings.SystemSettingsViewModel
import org.mochios.settings.ui.systemstatus.SystemStatusViewModel
import org.mochios.settings.ui.systemusers.SystemUsersViewModel
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Every change a step-up gates beyond the Login screen (Networks, Account,
 * Domains, and the administrator's Users, Status, Reports, Handles, Documents
 * and Settings) sends its proof to the server that issued it or to none, as
 * the Login screen's do ([PasskeyServerTest]): another server chosen once the
 * step-up is proven is sent nothing, and the user is told the server changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GatedServerTest {

    private val context = RuntimeEnvironment.getApplication()

    // Two servers on two sites: one reached as localhost, the other as
    // 127.0.0.1, both listening on the loopback.
    private lateinit var near: MockWebServer
    private lateinit var far: MockWebServer
    private lateinit var session: SessionManager

    // Each change's view model is cleared before the next is built, and
    // every one when the test ends.
    private val models = ViewModelStore()

    /** What collects each view model's messages, cancelled with it. */
    private val collectors = CopyOnWriteArrayList<Job>()

    /** Each server's POSTs, as `here:path` or `there:path`. */
    private val posts = CopyOnWriteArrayList<String>()

    /** What a change asked for from a dialog told that dialog, which says it in place of the screen. */
    private val refused = CopyOnWriteArrayList<String>()

    /** Hears a dialog's change end: why it failed, kept for [Asked.told]. */
    private val dialog: (String?) -> Unit = { reason -> reason?.let(refused::add) }

    /** What a change refused unsent, as another server was chosen, tells the user. */
    private val changed by lazy { MochiError.Local(org.mochios.android.R.string.error_server_changed).userMessage() }

    private fun json(body: String) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    private fun answering(name: String) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty().substringBefore("?").removePrefix("/")
            if (request.method == "POST") posts += "$name:$path"
            return when (path) {
                CODE_VERIFY -> json("""{"token": "proof-$name"}""")
                "settings/-/user/networks/data" -> json("""{"offered": true}""")
                "settings/-/user/networks/account/move" -> json("""{"id": "f1"}""")
                "settings/-/user/networks/account/keys" -> json("[]")
                "settings/-/user/networks/account/keys/recovery" -> json("""{"public": "did:key:z", "private": "deadbeef"}""")
                "settings/-/user/networks/account/home" -> json("""{"id": "b1", "home": "n"}""")
                "settings/-/user/networks/account/password" -> json("""{"password": "s3cret"}""")
                "settings/-/system/users/list" -> json("""{"users": [], "count": 0}""")
                "settings/-/system/users/create" -> json("""{"uid": "u2", "username": "bob", "role": "administrator"}""")
                "settings/-/user/account/identity" -> json(
                    """{"entity": "e1", "fingerprint": "f1", "username": "ada@example.com", "name": "Ada", "privacy": "public", "role": "user"}""",
                )
                "settings/-/user/account/close" -> json("""{"purge": 1}""")
                "settings/-/user/account/export" -> json("""{"state": "building", "file": ""}""")
                "settings/-/domains/data" -> json("""{"domains": [{"domain": "a.example", "verified": 1, "tls": 1, "automatic": true}], "count": 1, "admin": true}""")
                "settings/-/accounts/providers", "settings/-/accounts/list", "settings/-/notifications/devices" -> json("[]")
                "settings/-/domains/get" -> json("""{"domain": {"domain": "a.example"}, "routes": [], "delegations": [], "admin": true}""")
                "settings/-/system/settings/list" -> json(
                    """{"settings": [{"name": "signup_enabled", "value": "true", "default": "true", "pattern": "^(true|false)$"}], "server": {}}""",
                )
                "settings/-/system/networks/key/replace" -> json("""{"key": "ed25519:b"}""")
                "settings/-/system/reports/list" -> json("""{"reports": []}""")
                "settings/-/system/handles/list" -> json("""{"handles": [], "count": 0, "domains": []}""")
                "settings/-/system/documents/list" -> json("""{"documents": []}""")
                "settings/-/system/document/get" -> json("""{"name": "terms", "language": "en", "body": "Body"}""")
                "settings/-/user/networks/handle/release",
                "settings/-/user/networks/account/remove",
                "settings/-/user/networks/account/keys/replace",
                "settings/-/system/users/update",
                "settings/-/system/users/delete",
                "settings/-/system/users/suspend",
                "settings/-/system/users/activate",
                "settings/-/domains/delete",
                "settings/-/domains/delegation/create",
                "settings/-/domains/create",
                "settings/-/domains/update",
                "settings/-/domains/route/create",
                "settings/-/domains/route/update",
                "settings/-/domains/route/delete",
                "settings/-/domains/delegation/delete",
                "settings/-/accounts/remove",
                "settings/-/system/update/install",
                "settings/-/system/reports/resolve",
                "settings/-/system/handles/release",
                "settings/-/system/document/set",
                "settings/-/system/settings/set" -> json("""{"ok": true}""")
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
        collectors.forEach { collector -> collector.cancel() }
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

    /** The app's client, with its own server interceptor. */
    private val retrofit by lazy {
        Retrofit.Builder()
            .baseUrl(here() + "/")
            .client(OkHttpClient.Builder().addInterceptor(ApiClient.provideServerInterceptor(session)).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    private inline fun <reified T> api(): T = retrofit.create(T::class.java)

    private fun stepUpClient() = SettingsStepUpClient(api<AccountApi>(), PasskeyManager(context, SessionManager(context)))

    private fun auth() = AuthRepository(api<AuthApi>(), api<TokenApi>(), session)

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** [made], held in [models] so it is cleared with them. */
    private inline fun <reified T : ViewModel> held(made: T): T = ViewModelProvider(models, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <V : ViewModel> create(modelClass: Class<V>): V = made as V
    })[T::class.java]

    /** What [messages] says from now on. */
    private fun said(messages: SharedFlow<String>): List<String> {
        val out = CopyOnWriteArrayList<String>()
        collectors += CoroutineScope(Dispatchers.Unconfined).launch { messages.collect { message -> out += message } }
        return out
    }

    /** A screen with a gated change asked for: its step-up, and what it has told the user. */
    private class Asked(val stepUp: StepUpController, val told: () -> List<String>)

    private fun networks(ask: (NetworksViewModel) -> Unit): Asked {
        val model = held(NetworksViewModel(api(), session, auth(), stepUpClient()))
        until { model.uiState.value.data != null }
        val out = said(model.messages)
        ask(model)
        return Asked(model.stepUp) {
            out + refused + listOfNotNull(model.keysDialog.value?.refusal, model.passwordDialog.value?.refusal)
        }
    }

    private fun users(ask: (SystemUsersViewModel) -> Unit): Asked {
        val model = held(SystemUsersViewModel(api<SystemUsersApi>(), stepUpClient(), auth()))
        until { !model.uiState.value.isLoading }
        val out = said(model.messages)
        ask(model)
        return Asked(model.stepUp) { out + refused }
    }

    private fun account(ask: (AccountViewModel) -> Unit): Asked {
        val model = held(AccountViewModel(api(), stepUpClient(), Downloads(context, FileStore(context))))
        until { !model.uiState.value.isLoading }
        ask(model)
        return Asked(model.stepUp) { listOfNotNull(model.uiState.value.error?.userMessage()) }
    }

    private fun domains(ask: (DomainsViewModel) -> Unit): Asked {
        val model = held(DomainsViewModel(api<DomainsApi>(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        val out = said(model.messages)
        ask(model)
        return Asked(model.stepUp) { out + refused }
    }

    private fun connected(ask: (ConnectedAccountsViewModel) -> Unit): Asked {
        val model = held(ConnectedAccountsViewModel(api(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        ask(model)
        return Asked(model.stepUp) { listOfNotNull(model.uiState.value.error?.userMessage()) }
    }

    private fun status(ask: (SystemStatusViewModel) -> Unit): Asked {
        val model = held(SystemStatusViewModel(api<SystemStatusApi>(), api<NetworksApi>(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        val out = said(model.messages)
        ask(model)
        return Asked(model.stepUp) { out + listOfNotNull(model.uiState.value.installError?.userMessage()) }
    }

    private fun reports(ask: (SystemReportsViewModel) -> Unit): Asked {
        val model = held(SystemReportsViewModel(api<ModerationApi>(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        val out = said(model.messages)
        ask(model)
        // A proof refused as it is handed over fails the step-up, which this
        // screen tells as its error.
        return Asked(model.stepUp) { out + listOfNotNull(model.uiState.value.error?.userMessage()) }
    }

    private fun handles(ask: (SystemHandlesViewModel) -> Unit): Asked {
        val model = held(SystemHandlesViewModel(api<NetworksApi>(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        val out = said(model.messages)
        ask(model)
        return Asked(model.stepUp) { out }
    }

    private fun documents(ask: (SystemDocumentsViewModel) -> Unit): Asked {
        val model = held(SystemDocumentsViewModel(api<SystemDocumentsApi>(), stepUpClient()))
        until { !model.uiState.value.isLoading }
        ask(model)
        return Asked(model.stepUp) { listOfNotNull(model.uiState.value.saveError?.userMessage()) }
    }

    private fun settings(ask: (SystemSettingsViewModel) -> Unit): Asked {
        val model = held(SystemSettingsViewModel(api<SystemSettingsApi>(), stepUpClient(), FileStore(context)))
        until { !model.uiState.value.isLoading }
        ask(model)
        return Asked(model.stepUp) { listOfNotNull(model.uiState.value.error?.userMessage()) }
    }

    /**
     * A change a step-up gates: what it is, the changes it sends in order
     * (the last carrying the proof), and how its screen asks for it.
     */
    private class Gated(val name: String, val paths: List<String>, val ask: () -> Asked)

    private val fediverse = NetworkAccount(id = "f1", type = "fediverse", hosted = true, identifier = "@alice@a.example")
    private val bluesky = NetworkAccount(id = "b1", type = "bluesky", hosted = true, identifier = "alice.a.example")

    private val gated = listOf(
        Gated("a handle released", listOf("settings/-/user/networks/handle/release")) {
            networks { model -> model.release(Handle(name = "alice", domain = "a.example")) }
        },
        Gated("a hosted account removed", listOf("settings/-/user/networks/account/remove")) {
            networks { model -> model.remove(fediverse) }
        },
        Gated("an account moved", listOf("settings/-/user/networks/account/move")) {
            networks { model -> model.move(fediverse, "@alice@b.example", dialog) }
        },
        Gated("an account's keys replaced", listOf("settings/-/user/networks/account/keys/replace")) {
            networks { model -> model.replaceKeys(fediverse) }
        },
        Gated("a recovery key made", listOf("settings/-/user/networks/account/keys/recovery")) {
            networks { model -> model.recovery(bluesky) }
        },
        Gated("a password minted, its home feed saved first", listOf("settings/-/user/networks/account/home", "settings/-/user/networks/account/password")) {
            networks { model ->
                model.openPassword(bluesky)
                model.password(bluesky, "Phone", "n")
            }
        },
        Gated("an administrator created", listOf("settings/-/system/users/create")) {
            users { model -> model.create("bob", "administrator", dialog) }
        },
        Gated("a user changed", listOf("settings/-/system/users/update")) {
            users { model -> model.update("u2", "bob", "administrator", dialog) }
        },
        Gated("a user deleted", listOf("settings/-/system/users/delete")) {
            users { model -> model.delete("u2", dialog) }
        },
        Gated("a user suspended", listOf("settings/-/system/users/suspend")) {
            users { model -> model.toggleStatus(SystemUser(uid = "u2", status = "active")) {} }
        },
        Gated("a user's suspension removed", listOf("settings/-/system/users/activate")) {
            users { model -> model.toggleStatus(SystemUser(uid = "u2", status = "suspended")) {} }
        },
        Gated("the account closed", listOf("settings/-/user/account/close")) {
            account { model -> model.closeAccount() }
        },
        Gated("a data export begun", listOf("settings/-/user/account/export")) {
            account { model -> model.exportData("correct horse battery staple") }
        },
        Gated("a domain deleted", listOf("settings/-/domains/delete")) {
            domains { model -> model.deleteDomain("a.example") }
        },
        Gated("a path delegated", listOf("settings/-/domains/delegation/create")) {
            domains { model -> model.createDelegation("a.example", "/blog", "u2", dialog) }
        },
        Gated("a domain registered", listOf("settings/-/domains/create")) {
            domains { model -> model.createDomain("b.example") }
        },
        Gated("a domain's certificates changed", listOf("settings/-/domains/update")) {
            domains { model -> model.setTls("a.example", false) }
        },
        Gated("a domain opened to everyone's handles", listOf("settings/-/domains/update")) {
            domains { model -> model.setAutomatic("a.example", false) }
        },
        Gated("an administrator's route made", listOf("settings/-/domains/route/create")) {
            domains { model -> model.createRoute("a.example", "/x", "app", "feeds", 0) }
        },
        Gated("an administrator's route changed", listOf("settings/-/domains/route/update")) {
            domains { model -> model.updateRoute("a.example", "/x", "app", "feeds", 0, true) }
        },
        Gated("an administrator's route removed", listOf("settings/-/domains/route/delete")) {
            domains { model -> model.deleteRoute("a.example", "/x") }
        },
        Gated("a path's delegation removed", listOf("settings/-/domains/delegation/delete")) {
            domains { model -> model.deleteDelegation("a.example", "/blog", "u2") }
        },
        Gated("a hosted account removed from Connected accounts", listOf("settings/-/accounts/remove")) {
            connected { model -> model.remove(ConnectedAccount(id = "f1", type = "fediverse", hosted = true)) }
        },
        Gated("an update installed", listOf("settings/-/system/update/install")) {
            status { model -> model.installUpdate() }
        },
        Gated("a Matrix server key replaced", listOf("settings/-/system/networks/key/replace")) {
            status { model -> model.replaceServerKey("m.example") }
        },
        Gated("a reported user suspended", listOf("settings/-/system/reports/resolve")) {
            reports { model -> model.act(Report(id = "r1"), ReportAction.Suspend("alice@example.com")) }
        },
        Gated("any user's handle released", listOf("settings/-/system/handles/release")) {
            handles { model -> model.release(RegistryHandle(domain = "a.example", name = "alice")) }
        },
        Gated("a server document saved", listOf("settings/-/system/document/set")) {
            documents { model -> model.save("terms", "en", "Body") }
        },
        Gated("a server setting saved", listOf("settings/-/system/settings/set")) {
            settings { model -> model.setValue("signup_enabled", "false") }
        },
    )

    /** Every change any gated action sends. */
    private val changes = gated.flatMap { change -> change.paths }.toSet()

    /** What a gated change ended with once its proof was handed over: whether the user was told the server changed, and the changes each server was sent. */
    private data class Sent(val changed: Boolean, val here: List<String>, val there: List<String>)

    /**
     * Asks for [change] on a fresh view model, on [here], and proves the
     * step-up with an emailed code there, as the dialog would; runs [proven]
     * once the proof is in, and hands it over, or hands over [proof] in place
     * of any step-up, a proof this client was never answered with.
     */
    private fun attempt(change: Gated, proven: () -> Unit = {}, proof: String? = null): Sent {
        collectors.forEach { collector -> collector.cancel() }
        models.clear()
        refused.clear()
        back()
        val asked = change.ask()
        assertTrue("${change.name}: a step-up is asked for", asked.stepUp.visible.value)
        val handed = proof ?: runBlocking { withTimeout(5_000) { asked.stepUp.client.verifyEmail("123456") } }.token!!
        proven()
        val from = posts.size
        asked.stepUp.onVerified(handed)
        // A change sent to either server ends the wait, so one sent where it
        // should not be is told by the assertions, not by a timeout.
        until { changed in asked.told() || posts.drop(from).any { post -> post.endsWith(":${change.paths.last()}") } }
        val sent = posts.drop(from).filter { post -> post.substringAfter(':') in changes }
        return Sent(
            changed in asked.told(),
            sent.filter { post -> post.startsWith("here:") }.map { post -> post.substringAfter(':') },
            sent.filter { post -> post.startsWith("there:") }.map { post -> post.substringAfter(':') },
        )
    }

    // CONTROL: nothing switches, and each change reaches the server that
    // issued its proof.
    @Test
    fun `a change a step-up gates is sent to the server that issued the proof`() {
        val sent = gated.associate { change -> change.name to attempt(change) }
        assertEquals(gated.associate { change -> change.name to Sent(false, change.paths, emptyList()) }, sent)
    }

    // Another server chosen once the step-up was proven: each change went to
    // it, with the first server's proof.
    @Test
    fun `a change a step-up gates sends no server another's proof`() {
        val sent = gated.associate { change -> change.name to attempt(change, proven = { move() }) }
        assertEquals(
            "THE POINT: neither server is sent the change, and the user is told the server changed",
            gated.associate { change -> change.name to Sent(true, emptyList(), emptyList()) },
            sent,
        )
    }

    @Test
    fun `a change a step-up gates sends a proof whose issuer is not known nowhere`() {
        val sent = gated.associate { change -> change.name to attempt(change, proof = "forged") }
        assertEquals(
            "THE POINT: neither server is sent the change, and the user is told the server changed",
            gated.associate { change -> change.name to Sent(true, emptyList(), emptyList()) },
            sent,
        )
    }

    /** Lets through the change holding its screen's queue ([holding]): a new one for each attempt. */
    @Volatile private var hold = CountDownLatch(0)

    /**
     * [inner], with each emailed code proven by a proof named as the code is
     * ([proving]), and a change whose body names "held" answered only once
     * [hold] lets it through, and not recorded: it holds its screen's queue.
     */
    private fun holding(inner: Dispatcher): Dispatcher = proving(object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.method == "POST" && "held" in request.body.clone().readUtf8()) {
                hold.await(10, TimeUnit.SECONDS)
                return json("""{"ok": true}""")
            }
            return inner.dispatch(request)
        }
    })

    /**
     * The changes a step-up gates that wait their turn behind a change under
     * way: each asked for once a change holding its screen's queue is.
     */
    private val queued = listOf(
        Gated("a handle released", listOf("settings/-/user/networks/handle/release")) {
            networks { model ->
                model.block("held@b.example") {}
                model.release(Handle(name = "alice", domain = "a.example"))
            }
        },
        Gated("a hosted account removed", listOf("settings/-/user/networks/account/remove")) {
            networks { model ->
                model.block("held@b.example") {}
                model.remove(fediverse)
            }
        },
        Gated("an account moved", listOf("settings/-/user/networks/account/move")) {
            networks { model ->
                model.block("held@b.example") {}
                model.move(fediverse, "@alice@b.example", dialog)
            }
        },
        Gated("an account's keys replaced", listOf("settings/-/user/networks/account/keys/replace")) {
            networks { model ->
                model.block("held@b.example") {}
                model.replaceKeys(fediverse)
            }
        },
        Gated("a recovery key made", listOf("settings/-/user/networks/account/keys/recovery")) {
            networks { model ->
                model.block("held@b.example") {}
                model.recovery(bluesky)
            }
        },
        Gated("a password minted, its home feed saved first", listOf("settings/-/user/networks/account/home", "settings/-/user/networks/account/password")) {
            networks { model ->
                model.block("held@b.example") {}
                model.openPassword(bluesky)
                model.password(bluesky, "Phone", "n")
            }
        },
        Gated("any user's handle released", listOf("settings/-/system/handles/release")) {
            handles { model ->
                model.takedown(RegistryAccount(id = "held", did = "held"), true)
                model.release(RegistryHandle(domain = "a.example", name = "alice"))
            }
        },
        Gated("a reported user suspended", listOf("settings/-/system/reports/resolve")) {
            reports { model ->
                model.dismiss(Report(id = "held"))
                model.act(Report(id = "r1"), ReportAction.Suspend("alice@example.com"))
            }
        },
    )

    /**
     * Asks for [change] on a fresh view model, on [here], behind a change
     * holding its screen's queue; proves the step-up with an emailed code and
     * hands the proof over, as the dialog would; runs [meanwhile] while the
     * change waits its turn; then lets the held change through.
     */
    private fun waited(change: Gated, meanwhile: (StepUpController) -> Unit): Sent {
        collectors.forEach { collector -> collector.cancel() }
        models.clear()
        refused.clear()
        back()
        near.dispatcher = holding(answering("here"))
        far.dispatcher = holding(answering("there"))
        hold = CountDownLatch(1)
        try {
            val asked = change.ask()
            assertTrue("${change.name}: a step-up is asked for", asked.stepUp.visible.value)
            val handed = runBlocking { withTimeout(5_000) { asked.stepUp.client.verifyEmail("first") } }.token!!
            val from = posts.size
            asked.stepUp.onVerified(handed)
            meanwhile(asked.stepUp)
            hold.countDown()
            until { changed in asked.told() || posts.drop(from).any { post -> post.endsWith(":${change.paths.last()}") } }
            val sent = posts.drop(from).filter { post -> post.substringAfter(':') in changes }
            return Sent(
                changed in asked.told(),
                sent.filter { post -> post.startsWith("here:") }.map { post -> post.substringAfter(':') },
                sent.filter { post -> post.startsWith("there:") }.map { post -> post.substringAfter(':') },
            )
        } finally {
            hold.countDown()
        }
    }

    // Another change's step-up proven while this one waited its turn: the
    // client knows only the latest proof, and the change, pinned only once
    // its turn came, was refused as though the server had changed.
    @Test
    fun `a change a step-up gates waiting its turn is sent though another step-up is proven meanwhile`() {
        val sent = queued.associate { change ->
            change.name to waited(change) { stepUp -> runBlocking { withTimeout(5_000) { stepUp.client.verifyEmail("second") } } }
        }
        assertEquals(
            "THE POINT: each change reaches the server that issued its proof, and nothing is said of the server changing",
            queued.associate { change -> change.name to Sent(false, change.paths, emptyList()) },
            sent,
        )
    }

    // Pinned as the proof is handed over, a change waiting its turn is still
    // held to the server that issued it.
    @Test
    fun `a change a step-up gates waiting its turn sends no server chosen meanwhile the proof`() {
        val sent = queued.associate { change -> change.name to waited(change) { move() } }
        assertEquals(
            "THE POINT: neither server is sent the change, and the user is told the server changed",
            queued.associate { change -> change.name to Sent(true, emptyList(), emptyList()) },
            sent,
        )
    }
}
