// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.domains

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.AppContext
import org.mochios.settings.api.AccountApi
import org.mochios.settings.api.DomainsApi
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * What the Domains screen says when something fails once domains are listed,
 * and what "Verify DNS" found, as the web's toasts say it; and that a
 * domain's deletion and a delegation's creation wait for a step-up, whose
 * proof each carries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DomainsFailuresTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer

    /** The route create's answer. */
    @Volatile private var route: MockResponse = json("{}")

    /** Whether the verification record is found. */
    @Volatile private var verified = false

    /** Holds the verify's answer back until released, when set. */
    @Volatile private var verifyGate: CountDownLatch? = null

    /** Whether the domain's details are refused. */
    @Volatile private var detailsRefused = false

    /** Holds each read of the list after the first back until released, when set. */
    @Volatile private var listGate: CountDownLatch? = null
    private val lists = AtomicInteger()

    private val messages = CopyOnWriteArrayList<String>()
    private var collector: Job? = null

    /** Each deletion and delegation the server took: its path and its form, decoded. */
    private val taken = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

    /** Whether the server refuses a deletion or a delegation. */
    @Volatile private var gatedRefused = false

    /** Whether the list says the viewer is an administrator, rather than a delegate. */
    @Volatile private var admin = true

    /** Whether the user search and the route targets' lists fail. */
    @Volatile private var searchFails = false

    /** The domains the list holds. */
    @Volatile private var held = listOf("a.example")

    /** Each domain whose details were asked for, in order. */
    private val detailReads = CopyOnWriteArrayList<String>()

    private fun form(body: String): Map<String, String> = body.split("&").filter { it.contains("=") }.associate {
        val (key, value) = it.split("=", limit = 2)
        URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
    }

    private fun sent(path: String): List<Map<String, String>> = taken.filter { it.first == path }.map { it.second }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setBody(body).setHeader("Content-Type", "application/json")

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @Before
    fun begin() {
        AppContext.set(context)
        server = MockWebServer()
        server.dispatcher = proving(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (val path = request.path.orEmpty().substringBefore("?").removePrefix("/")) {
                    "settings/-/domains/data" -> {
                        if (lists.incrementAndGet() > 1) listGate?.await(5, TimeUnit.SECONDS)
                        val domains = held.joinToString { name -> """{"domain": "$name", "verified": 0, "token": "t0k3n"}""" }
                        json("""{"domains": [$domains], "count": ${held.size}, "admin": $admin}""")
                    }
                    "settings/-/domains/get" -> {
                        val name = request.requestUrl?.queryParameter("domain").orEmpty()
                        detailReads += name
                        if (detailsRefused || name !in held) {
                            json("""{"error": "Domain not found"}""", if (detailsRefused) 500 else 404)
                        } else {
                            json("""{"domain": {"domain": "$name"}, "routes": [], "delegations": [], "admin": $admin}""")
                        }
                    }
                    "settings/-/domains/route/create" -> {
                        taken += (path to form(request.body.readUtf8()))
                        route
                    }
                    "settings/-/domains/delete", "settings/-/domains/delegation/create", "settings/-/domains/create",
                    "settings/-/domains/route/update", "settings/-/domains/route/delete", "settings/-/domains/delegation/delete" -> {
                        taken += (path to form(request.body.readUtf8()))
                        if (gatedRefused) json("""{"error": "That path is delegated already"}""", 400) else json("""{"ok": true}""")
                    }
                    "settings/-/domains/verify" -> {
                        verifyGate?.await(5, TimeUnit.SECONDS)
                        json("""{"verified": $verified}""")
                    }
                    "settings/-/domains/user/search", "settings/-/domains/apps", "settings/-/domains/entities" ->
                        if (searchFails) json("""{"error": "Search is down"}""", 500) else json("""{"users": [], "apps": [], "entities": []}""")
                    else -> MockResponse().setResponseCode(404)
                }
        })
        server.start()
    }

    @After
    fun end() {
        listGate?.countDown()
        verifyGate?.countDown()
        collector?.cancel()
        server.shutdown()
    }

    private fun model(): DomainsViewModel {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val made = DomainsViewModel(
            retrofit.create(DomainsApi::class.java),
            SettingsStepUpClient(retrofit.create(AccountApi::class.java), PasskeyManager(context, SessionManager(context))),
        )
        collector = CoroutineScope(Dispatchers.Unconfined).launch { made.messages.collect { messages += it } }
        until { !made.uiState.value.isLoading && made.uiState.value.domains.isNotEmpty() }
        return made
    }

    /** A refused route used to close its dialog and change nothing, with no word, once a domain was listed. */
    @Test
    fun `a refused route says the server's reason over the listed domains`() {
        route = json("""{"error": "Path is taken"}""", 400)
        val model = model()
        model.createRoute("a.example", "/x", "app", "feeds", 0)
        model.stepUp.prove("proof")
        until { messages.isNotEmpty() }
        assertEquals(listOf("Path is taken"), messages)
        assertEquals(1, model.uiState.value.domains.size)
        assertNull("the list's own error is for a failed read alone", model.uiState.value.error)
    }

    @Test
    fun `a failure the server gives no reason for is said in the action's own words`() {
        route = json("{}", 500)
        val model = model()
        model.createRoute("a.example", "/x", "app", "feeds", 0)
        model.stepUp.prove("proof")
        until { messages.isNotEmpty() }
        assertEquals(listOf("Failed to create route"), messages)
    }

    /** "Verify DNS" used to drop the answer, so a record not there yet looked like nothing happening. */
    @Test
    fun `verifying says the record was not found, and shows the check running until it answers`() {
        verifyGate = CountDownLatch(1)
        val model = model()
        model.verifyDomain("a.example")
        assertTrue(model.uiState.value.verifying.contains("a.example"))
        verifyGate!!.countDown()
        until { messages.isNotEmpty() }
        assertEquals(listOf("TXT record not found"), messages)
        until { model.uiState.value.verifying.isEmpty() }
    }

    @Test
    fun `verifying says the domain is verified when the record is found`() {
        verified = true
        val model = model()
        model.verifyDomain("a.example")
        until { messages.isNotEmpty() }
        assertEquals(listOf("Domain verified"), messages)
    }

    // A deleted domain's details stayed held, so every later action read them
    // again, was refused, and kept the refusal under a domain no card shows.
    @Test
    fun `a deleted domain's details are not read again, and an action reads its domain's once`() {
        held = listOf("a.example", "b.example")
        val model = model()
        model.loadDetails("a.example")
        model.loadDetails("b.example")
        until { model.uiState.value.details.size == 2 }
        held = listOf("b.example")
        model.deleteDomain("a.example")
        model.stepUp.prove("proof")
        until { model.uiState.value.domains.size == 1 && "a.example" !in model.uiState.value.details }
        settle()
        detailReads.clear()
        model.createRoute("b.example", "/x", "app", "feeds", 0)
        model.stepUp.prove("proof")
        until { sent("settings/-/domains/route/create").isNotEmpty() && detailReads.isNotEmpty() }
        settle()
        assertEquals("THE POINT: the deleted domain is not asked for, and the route's domain once", listOf("b.example"), detailReads.toList())
        assertFalse("no refusal kept under a domain no card shows", model.uiState.value.detailsErrors.containsKey("a.example"))
    }

    /** A domain whose details failed to load used to expand to an empty card. */
    @Test
    fun `a domain whose details cannot be read keeps why`() {
        detailsRefused = true
        val model = model()
        model.loadDetails("a.example")
        until { model.uiState.value.detailsErrors.containsKey("a.example") }
        assertNotNull(model.uiState.value.detailsErrors["a.example"])
        assertFalse(model.uiState.value.loadingDetails.contains("a.example"))
    }

    /** Every action used to blank the list to a spinner while it was read again. */
    @Test
    fun `the list stays while it is read again after an action`() {
        val model = model()
        listGate = CountDownLatch(1)
        model.createDomain("b.example")
        model.stepUp.prove("proof")
        until { lists.get() >= 2 }
        assertFalse(model.uiState.value.isLoading)
        assertEquals(1, model.uiState.value.domains.size)
        listGate!!.countDown()
    }

    /**
     * Acts through [act], which a step-up gates: nothing reaches [path] while
     * the step-up is open, nor once it is backed out of; acted on again and
     * verified with "proof", the change goes and the list is read again.
     * Answers what [path] took.
     */
    private fun gated(model: DomainsViewModel, path: String, act: () -> Unit): List<Map<String, String>> {
        act()
        assertTrue("a step-up is asked for", model.stepUp.visible.value)
        settle()
        assertTrue("nothing is sent before the step-up", sent(path).isEmpty())
        model.stepUp.cancel()
        settle()
        assertTrue("a cancelled step-up sends nothing", sent(path).isEmpty())
        val reads = lists.get()
        act()
        model.stepUp.prove("proof")
        // The list is read again only once the change has gone through.
        until { sent(path).isNotEmpty() && lists.get() > reads }
        return sent(path)
    }

    @Test
    fun `a domain is deleted only with a step-up's proof, and a cancelled step-up deletes nothing`() {
        val model = model()
        val deleted = gated(model, "settings/-/domains/delete") { model.deleteDomain("a.example") }
        // THE POINT: the hostname stops serving every route on it, so the deletion carries the proof.
        assertEquals(listOf(mapOf("domain" to "a.example", "token" to "proof")), deleted)
        assertTrue(messages.isEmpty())
    }

    @Test
    fun `a delegation is made only with a step-up's proof, and a cancelled step-up makes none`() {
        val model = model()
        var created = 0
        val refusals = CopyOnWriteArrayList<String>()
        val answer: (String?) -> Unit = { if (it == null) created++ else refusals += it }
        val made = gated(model, "settings/-/domains/delegation/create") { model.createDelegation("a.example", "/blog", "u2", answer) }
        // THE POINT: a path of the hostname goes to another account, so the delegation carries the proof.
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/blog", "owner" to "u2", "token" to "proof")), made)
        assertTrue(messages.isEmpty())
        // Told it was made once, for the attempt that went through.
        assertEquals(1, created)
        assertTrue(model.uiState.value.delegating.isEmpty())
        // A refusal does not say it was made, so its dialog stays, and the
        // server's reason goes to that dialog, not the snackbar under it.
        gatedRefused = true
        model.createDelegation("a.example", "/blog", "u2", answer)
        model.stepUp.prove("again")
        until { refusals.isNotEmpty() && model.uiState.value.delegating.isEmpty() }
        assertEquals(listOf("That path is delegated already"), refusals)
        assertTrue(messages.isEmpty())
        assertEquals(1, created)
    }

    @Test
    fun `a failed user search and a failed read of the route targets are said in their dialogs`() {
        searchFails = true
        val model = model()
        until { !model.uiState.value.isLoading }
        model.searchUsers("bo")
        until { model.uiState.value.userSearchError != null }
        assertEquals("Search is down", model.uiState.value.userSearchError)
        // A new search, or the dialog closing, takes it away.
        model.clearUserResults()
        assertEquals(null, model.uiState.value.userSearchError)
        model.loadRouteTargets()
        until { model.uiState.value.routeTargetsError != null }
        assertEquals("Search is down", model.uiState.value.routeTargetsError)
        settle()
        assertTrue("THE POINT: not the snackbar under the dialog", messages.isEmpty())
    }

    // #416: what decides which account a hostname serves, or whether it is
    // served at all, waits for a step-up whose proof it carries.

    @Test
    fun `a domain is registered only with a step-up's proof`() {
        val model = model()
        val made = gated(model, "settings/-/domains/create") { model.createDomain("b.example") }
        assertEquals(listOf(mapOf("domain" to "b.example", "token" to "proof")), made)
    }

    @Test
    fun `a delegation is removed only with a step-up's proof`() {
        val model = model()
        val removed = gated(model, "settings/-/domains/delegation/delete") { model.deleteDelegation("a.example", "/blog", "u2") }
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/blog", "owner" to "u2", "token" to "proof")), removed)
    }

    @Test
    fun `an administrator's route is made, changed and removed only with a step-up's proof`() {
        val model = model()
        val made = gated(model, "settings/-/domains/route/create") { model.createRoute("a.example", "/x", "app", "feeds", 0) }
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/x", "method" to "app", "target" to "feeds", "priority" to "0", "token" to "proof")), made)
        val changed = gated(model, "settings/-/domains/route/update") { model.updateRoute("a.example", "/x", "app", "wikis", 1, true) }
        assertEquals(
            listOf(mapOf("domain" to "a.example", "path" to "/x", "method" to "app", "target" to "wikis", "priority" to "1", "enabled" to "true", "token" to "proof")),
            changed,
        )
        val removed = gated(model, "settings/-/domains/route/delete") { model.deleteRoute("a.example", "/x") }
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/x", "token" to "proof")), removed)
    }

    @Test
    fun `a delegate's own routes are made, changed and removed at once, with no step-up`() {
        admin = false
        val model = model()
        model.createRoute("a.example", "/blog/x", "app", "feeds", 0)
        model.updateRoute("a.example", "/blog/x", "app", "wikis", 1, true)
        model.deleteRoute("a.example", "/blog/x")
        assertFalse("no step-up is asked for", model.stepUp.visible.value)
        until { sent("settings/-/domains/route/create").isNotEmpty() && sent("settings/-/domains/route/update").isNotEmpty() && sent("settings/-/domains/route/delete").isNotEmpty() }
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/blog/x", "method" to "app", "target" to "feeds", "priority" to "0")), sent("settings/-/domains/route/create"))
        assertEquals(listOf(mapOf("domain" to "a.example", "path" to "/blog/x")), sent("settings/-/domains/route/delete"))
        assertTrue(sent("settings/-/domains/route/update").none { it.containsKey("token") })
    }
}
