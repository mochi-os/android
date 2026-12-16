// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.networks

import android.os.Looper
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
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
import org.mochios.settings.api.NetworkAccount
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Networks opened by an app's Set up: a network the server only links opens
 * the link dialog on its provider once the screen has loaded; one it hosts,
 * or none asked for, opens the screen as usual. A restored account moved here
 * from its menu. And the screen recreated, with a secret shown once on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NetworksArrivalTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private val models = ViewModelStore()

    /** The networks the server hosts accounts on. */
    @Volatile private var networks = "[]"

    /** The handles, accounts and domains the server lists, as further fields of its answer. */
    @Volatile private var listed = ""

    /** The account changes the server took. */
    private val updates = CopyOnWriteArrayList<String>()

    /** What the server lists after refusing the next account change, which it refuses only when set. */
    @Volatile private var refusing: String? = null

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/user/networks/account/update" -> {
                        updates += request.body.readUtf8()
                        val after = refusing
                        if (after != null) {
                            refusing = null
                            listed = after
                            MockResponse().setResponseCode(409).setHeader("Content-Type", "application/json")
                                .setBody("""{"error": "The account now moves onto another domain"}""")
                        } else {
                            json("""{"id": "b1"}""")
                        }
                    }
                    "settings/-/user/networks/data" -> MockResponse().setHeader("Content-Type", "application/json").setBody(
                        """{"offered": true, "networks": $networks, $listed "providers": [
                            {"type": "lemmy", "link": {"flow": "form", "fields": [{"name": "server", "label": "Lemmy server", "required": true}]}},
                            {"type": "mastodon", "link": {"flow": "oauth", "fields": [{"name": "server", "label": "Mastodon server", "required": true}]}}]}""",
                    )
                    "settings/-/user/networks/account/keys" -> json("[]")
                    "settings/-/user/networks/account/keys/recovery" -> json("""{"public": "did:key:z", "private": "deadbeef"}""")
                    "settings/-/user/networks/account/password" -> json("""{"password": "s3cret"}""")
                    else -> MockResponse().setResponseCode(404)
                }
        })
        server.start()
        AppContext.set(context)
        FakeKeystore.install()
        session = SessionManager(context)
        runBlocking { session.signOut(session.occupant().session) }
    }

    @After
    fun end() {
        models.clear()
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun model(): NetworksViewModel {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val stepUp = SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context)))
        val made = NetworksViewModel(retrofit.create(NetworksApi::class.java), session, auth, stepUp)
        val model = ViewModelProvider(models, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = made as T
        })[NetworksViewModel::class.java]
        val deadline = System.currentTimeMillis() + 5_000
        while (model.uiState.value.data == null) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
        return model
    }

    private fun open(network: String?) {
        val model = model()
        rule.setContent { NetworksScreen(onBack = {}, network = network, viewModel = model) }
        rule.waitForIdle()
    }

    @Test
    fun `sent to set up the fediverse where the server only links it, the link dialog opens on Mastodon`() {
        open("fediverse")
        rule.onNodeWithText("Mastodon server").assertExists()
    }

    @Test
    fun `sent to set up a network the server hosts, the screen opens as usual`() {
        networks = """["fediverse"]"""
        open("fediverse")
        rule.onNodeWithText("Mastodon server").assertDoesNotExist()
        rule.onNodeWithText("Lemmy server").assertDoesNotExist()
    }

    @Test
    fun `opened with no network, the screen opens as usual`() {
        open(null)
        rule.onNodeWithText("Mastodon server").assertDoesNotExist()
        rule.onNodeWithText("Lemmy server").assertDoesNotExist()
    }

    @Test
    fun `a restored Bluesky account is moved here from its menu onto one of the user's own handles`() {
        networks = """["bluesky"]"""
        listed = """"domains": ["other.example"],
            "handles": {"limit": 1, "counted": 1, "handles": [{"domain": "a.example", "name": "zoe", "kind": "handle", "addresses": {"bluesky": "zoe.a.example"}}]},
            "accounts": [{"id": "b1", "type": "bluesky", "hosted": true, "identifier": "alice.old.example", "recovery": true,
                "restoring": {"name": "alice", "domain": "a.example"}}],"""
        open(null)
        rule.onNodeWithText(context.getString(R.string.networks_restoring)).assertExists()
        rule.onNodeWithContentDescription(context.getString(R.string.networks_account_actions)).performClick()
        rule.onNodeWithText(context.getString(R.string.networks_move_here)).performScrollTo().performClick()
        // Opened on the handle it would take.
        rule.onNode(hasSetTextAction() and hasText("alice") and hasAnyAncestor(isDialog())).assertExists()
        // On the domain the account moves onto, whichever the server lists first.
        rule.onNode(hasText("zoe") and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performScrollTo().performClick()
        rule.onNode(hasText(context.getString(R.string.networks_move_here)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(5000) { updates.isNotEmpty() && rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("id=b1&handle=zoe&domain=a.example"), updates.toList())
    }

    /** The server's list with the restored account moving onto [domain], where the user holds zoe. */
    private fun moving(domain: String) = """"domains": ["a.example", "b.example"],
        "handles": {"limit": 2, "counted": 2, "handles": [
            {"domain": "a.example", "name": "zoe", "kind": "handle", "addresses": {"bluesky": "zoe.a.example"}},
            {"domain": "b.example", "name": "zoe", "kind": "handle", "addresses": {"bluesky": "zoe.b.example"}}]},
        "accounts": [{"id": "b1", "type": "bluesky", "hosted": true, "identifier": "alice.old.example", "recovery": true,
            "restoring": {"name": "alice", "domain": "$domain"}}],"""

    @Test
    fun `a move refused because the account now goes onto another domain is tried again on the domain the list then shows`() {
        networks = """["bluesky"]"""
        listed = moving("a.example")
        refusing = moving("b.example")
        val model = model()
        rule.setContent { NetworksScreen(onBack = {}, viewModel = model) }
        rule.waitForIdle()
        // Below the two handles' cards.
        val actions = context.getString(R.string.networks_account_actions)
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(actions))
        rule.onNodeWithContentDescription(actions).performClick()
        rule.onNodeWithText(context.getString(R.string.networks_move_here)).performScrollTo().performClick()
        // The dialog says where the account moves onto.
        rule.onNode(hasText("@a.example") and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertExists()
        rule.onNode(hasText("zoe") and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performScrollTo().performClick()
        rule.onNode(hasText(context.getString(R.string.networks_move_here)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        // Refused, the dialog stays open on the list the server now gives.
        rule.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            "handle" !in model.uiState.value.busy && model.uiState.value.data?.accounts?.firstOrNull()?.restoring?.domain == "b.example"
        }
        rule.onNode(isDialog()).assertExists()
        // THE POINT: and shows the domain it now moves onto.
        rule.onNode(hasText("@b.example") and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertExists()
        rule.onNode(hasText("@a.example") and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertDoesNotExist()
        rule.onNode(hasText(context.getString(R.string.networks_move_here)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(5000) { updates.size == 2 && rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("id=b1&handle=zoe&domain=a.example", "id=b1&handle=zoe&domain=b.example"), updates.toList())
    }

    @Test
    fun `an account a server lists with no domain for its move moves onto the domain the user may reserve on`() {
        // The server names no domain for a fediverse account's move: the
        // user's own domain to reserve on is the one it moves onto, and their
        // handle there is offered.
        networks = """["fediverse"]"""
        listed = """"domains": ["a.example"],
            "handles": {"limit": 1, "counted": 1, "handles": [{"domain": "a.example", "name": "zoe", "kind": "handle", "addresses": {"fediverse": "@zoe@a.example"}}]},
            "accounts": [{"id": "f1", "type": "fediverse", "hosted": true, "identifier": "@alice@old.example",
                "restoring": {"name": "alice", "domain": ""}}],"""
        open(null)
        val actions = context.getString(R.string.networks_account_actions)
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(actions))
        rule.onNodeWithContentDescription(actions).performClick()
        rule.onNodeWithText(context.getString(R.string.networks_move_here)).performScrollTo().performClick()
        rule.onNode(hasText("@a.example") and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertExists()
        rule.onNode(hasText("zoe") and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performScrollTo().performClick()
        rule.onNode(hasText(context.getString(R.string.networks_move_here)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(5000) { updates.isNotEmpty() && rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        // THE POINT: the move names the domain it goes onto.
        assertEquals(listOf("id=f1&handle=zoe&domain=a.example"), updates.toList())
    }

    /** Opens Move here on the restored account, has the server refuse it and then list [after], and waits for the list. */
    private fun refusedInto(after: String): NetworksViewModel {
        networks = """["bluesky"]"""
        listed = moving("a.example")
        refusing = after
        val model = model()
        rule.setContent { NetworksScreen(onBack = {}, viewModel = model) }
        rule.waitForIdle()
        val actions = context.getString(R.string.networks_account_actions)
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(actions))
        rule.onNodeWithContentDescription(actions).performClick()
        rule.onNodeWithText(context.getString(R.string.networks_move_here)).performScrollTo().performClick()
        rule.onNode(hasText("zoe") and hasAnyAncestor(isDialog()) and !hasSetTextAction()).performScrollTo().performClick()
        rule.onNode(hasText(context.getString(R.string.networks_move_here)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            "handle" !in model.uiState.value.busy && refusing == null &&
                model.uiState.value.data?.accounts?.none { it.restoring?.domain == "a.example" } == true
        }
        return model
    }

    @Test
    fun `a Move here dialog closes once the list shows the account moved here meanwhile`() {
        refusedInto(moving("a.example").replace(""",
            "restoring": {"name": "alice", "domain": "a.example"}""", ""))
        // THE POINT: nothing is left to move, so the dialog goes.
        rule.waitUntil(5000) { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, updates.size)
    }

    @Test
    fun `a Move here dialog closes once the list no longer has the account`() {
        refusedInto(moving("a.example").replace(Regex(""""accounts": \[.*\],""", RegexOption.DOT_MATCHES_ALL), """"accounts": [],"""))
        // THE POINT: the account is gone, and the dialog with it.
        rule.waitUntil(5000) { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        assertEquals(1, updates.size)
    }

    // Turning the phone, or a theme, font or language change, recreates the
    // screen; a secret shown once must still be there afterwards.
    @Test
    fun `a recovery key and a minted password outlive the screen being recreated`() {
        val model = model()
        val restoration = StateRestorationTester(rule)
        restoration.setContent { NetworksScreen(onBack = {}, viewModel = model) }
        val bluesky = NetworkAccount(id = "b1", type = "bluesky", hosted = true, identifier = "alice.a.example")
        model.openKeys(bluesky)
        model.recovery(bluesky)
        model.stepUp.prove("proof")
        rule.waitUntil(5000) { rule.onAllNodesWithText("deadbeef").fetchSemanticsNodes().isNotEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        // THE POINT: the dialog is open again on the same key.
        rule.onNodeWithText("deadbeef").assertExists()
        model.closeKeys()

        val xmpp = NetworkAccount(id = "x1", type = "xmpp", hosted = true, identifier = "alice@a.example", domain = "a.example")
        model.openPassword(xmpp)
        model.password(xmpp, "Phone", null)
        model.stepUp.prove("proof")
        rule.waitUntil(5000) { rule.onAllNodesWithText("s3cret").fetchSemanticsNodes().isNotEmpty() }
        restoration.emulateSavedInstanceStateRestore()
        rule.onNodeWithText("s3cret").assertExists()
    }
}
