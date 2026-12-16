// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.ui.networks

import android.content.Intent
import android.os.Looper
import androidx.core.content.IntentCompat
import androidx.lifecycle.SavedStateHandle
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.PasskeyManager
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.share.EXTRA_ADDRESS
import org.mochios.android.share.EXTRA_WORDS
import org.mochios.android.share.Shared
import org.mochios.android.share.share
import org.mochios.android.websocket.MochiWebSocket
import org.mochios.android.websocket.SocketSession
import org.mochios.forums.R
import org.mochios.forums.api.ForumsApi
import org.mochios.forums.model.Destination
import org.mochios.forums.repository.ForumsRepository
import org.mochios.forums.repository.SavedRepository
import org.mochios.forums.ui.find.CommunitiesEvent
import org.mochios.forums.ui.find.CommunitiesViewModel
import org.mochios.forums.ui.find.CommunityLookup
import org.mochios.forums.ui.find.answers
import org.mochios.forums.ui.find.communityJoined
import org.mochios.forums.ui.forum.ForumEvent
import org.mochios.forums.ui.forum.ForumViewModel
import org.mochios.forums.ui.newpost.NewPostViewModel
import org.mochios.forums.ui.post.PostViewModel
import org.mochios.forums.ui.settings.CommunityEvent
import org.mochios.forums.ui.settings.CommunityViewModel
import org.mochios.forums.ui.settings.ForumsStepUpClient
import org.mochios.forums.ui.settings.StepUpController
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The forums view models against a stand-in server, for posts and communities from other networks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForumsNetworksViewModelsTest {

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var api: ForumsApi
    private lateinit var repository: ForumsRepository
    private lateinit var session: SessionManager
    private lateinit var socket: MochiWebSocket

    private val requests = ConcurrentLinkedQueue<Pair<String, String>>()

    /** Whether the sensitive mark is refused. */
    @Volatile private var refuseSensitive = false

    /** Holds the sensitive mark's answer back while it is set. */
    @Volatile private var sensitiveGate: CountDownLatch? = null

    /** Whether a community's join is refused. */
    @Volatile private var joinRefused = false

    /** Holds a Lemmy account's add back until a test lets it go. */
    @Volatile private var addGate: CountDownLatch? = null

    /** The addresses communities were looked up by, in order. */
    private val lookups = ConcurrentLinkedQueue<String>()

    /** When the server began and finished each change, in order. */
    private val order = java.util.concurrent.CopyOnWriteArrayList<String>()

    private val post = """{"id": "p1", "forum": "f1", "title": "Linked", "body": "Text", "member": "https://lemmy.example/u/someone",
        "url": "https://there.example/a", "sensitive": 1, "language": "fr"}"""

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().substringBefore("?")
                val body = request.body.readUtf8()
                requests.add(path to body)
                return when (path) {
                    "/forums/-/post/create" -> ok("""{"id": "p9", "forum": "f1"}""")
                    "/forums/f1/-/p1" -> ok("""{"forum": {"id": "f1"}, "post": $post, "comments": []}""")
                    "/forums/f1/-/p1/edit" -> ok("""{"success": true}""")
                    "/forums/-/blocks/add" -> ok("{}")
                    "/forums/c2/-/information" -> ok("""{"forum": {"id": "https://lemmy.example/c/books", "name": "Books", "account": "l1", "handle": "books@lemmy.example",
                        "destination": {"community": "!books@lemmy.example", "account": "@me@lemmy.example"}}, "permissions": {}}""")
                    "/forums/c2/-/p2" -> ok("""{"forum": {"id": "https://lemmy.example/c/books", "account": "l1",
                        "destination": {"community": "!books@lemmy.example", "account": "@me@lemmy.example"}}, "post": {"id": "p2", "forum": "c2", "title": "Linked", "body": "Text"}, "comments": []}""")
                    "/forums/f1/-/share" -> ok("""{"link": "mochi://12D3KooWPeer/f1"}""")
                    "/forums/f1/-/information" -> ok("""{"forum": {"id": "f1", "name": "Books", "account": "l1", "address": "!books@lemmy.example"}, "permissions": {}}""")
                    "/forums/f1/-/posts" -> ok("""{"forum": {"id": "f1", "fingerprint": "fp1", "name": "Books", "account": "l1", "address": "!books@lemmy.example"}, "posts": []}""")
                    "/forums/-/accounts/list" -> raw("""[{"id": "h2", "type": "fediverse", "identifier": "zed@here.example", "hosted": true},
                        {"id": "h1", "type": "fediverse", "identifier": "amy@here.example", "hosted": true},
                        {"id": "l1", "type": "lemmy", "identifier": "me@lemmy.example", "hosted": false},
                        {"id": "m1", "type": "mastodon", "identifier": "me@social.example", "hosted": false}]""")
                    "/forums/-/communities/join" -> if (joinRefused) {
                        MockResponse().setResponseCode(404).setBody("""{"error": "Community not found"}""")
                    } else order.add("join").let { ok("""{"id": "c1", "fingerprint": "cfp", "name": "Books", "already_subscribed": false}""") }
                    "/forums/-/communities/lookup" -> {
                        val address = request.requestUrl?.queryParameter("address").orEmpty()
                        lookups += address
                        if (address.startsWith("!none@")) MockResponse().setResponseCode(404).setBody("""{"error": "Community not found"}""")
                        else ok("""{"id": "https://lemmy.world/c/technology", "name": "Technology", "handle": "technology@lemmy.world", "avatar": ""}""")
                    }
                    "/forums/-/communities/add" -> {
                        order += "add"
                        addGate?.await(5, TimeUnit.SECONDS)
                        order += "added"
                        raw("""{"added": 3, "communities": 3, "posts": 9}""")
                    }
                    "/forums/-/communities/import" -> raw("""{"communities": 2, "blocks": 1, "saved": 4, "more": true}""")
                    "/forums/f1/-/publish" -> ok("""{"published": false, "domains": ["b.example", "a.example"], "handles": []}""")
                    "/forums/f1/-/publish/set" -> ok("""{"published": true, "address": "https://a.example/c/books", "identifier": "!books@a.example", "domains": []}""")
                    "/forums/f1/-/publish/clear" -> ok("""{"published": false, "domains": ["a.example"]}""")
                    // An emailed step-up code is answered with a proof named as the code is.
                    "/forums/-/reauthentication/code/verify" ->
                        ok("""{"token": "${URLDecoder.decode(body.substringAfter("code="), "UTF-8")}"}""")
                    "/forums/f1/-/sensitive/set" -> {
                        sensitiveGate?.await(5, TimeUnit.SECONDS)
                        if (refuseSensitive) MockResponse().setResponseCode(403).setBody("""{"error": "forbidden", "message": "No"}""")
                        else ok("""{"sensitive": 1}""")
                    }
                    "/_/websocket" -> MockResponse().setResponseCode(404)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        api = Retrofit.Builder()
            .baseUrl(server.url("/forums/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ForumsApi::class.java)
        repository = ForumsRepository(api, FileStore(context), context, SessionManager(context))
        session = SessionManager(context)
        val base = server.url("/").toString().trimEnd('/')
        runBlocking { session.setServerUrl(base) }
        socket = MochiWebSocket(OkHttpClient(), Gson(), object : SocketSession {
            override suspend fun serverUrl(): String = base
            override suspend fun token(app: String): String? = null
            override suspend fun invalidate(app: String) {}
        })
    }

    @After
    fun end() {
        socket.disconnectAll()
        server.shutdown()
    }

    private fun ok(data: String) = MockResponse().setBody("""{"data": $data}""")

    private fun raw(body: String) = MockResponse().setBody(body)

    private fun until(what: String, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what; requests ${requests.map { it.first }}" }
            Thread.sleep(10)
        }
    }

    private fun sent(path: String): String? = requests.lastOrNull { it.first == path }?.second

    private fun part(body: String, name: String): String? =
        Regex("name=\"$name\"\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r]*)\\r\\n").find(body)?.groupValues?.get(1)

    @Test
    fun `a new post carries its link, its sensitive mark and its language, and an unmarked one none`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        model.setTitle("Title")
        model.setBody("Body")
        model.setLink(" https://there.example/a ")
        model.setSensitive(true)
        model.setLanguage("fr")
        model.submit()
        until("the post") { model.uiState.value.postSuccess }
        val body = sent("/forums/-/post/create")!!
        assertEquals("https://there.example/a", part(body, "url"))
        assertEquals("1", part(body, "sensitive"))
        assertEquals("fr", part(body, "language"))

        requests.clear()
        val plain = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        plain.setTitle("Title")
        plain.setBody("Body")
        plain.submit()
        until("the plain post") { plain.uiState.value.postSuccess }
        val second = sent("/forums/-/post/create")!!
        assertNull(part(second, "url"))
        assertNull(part(second, "sensitive"))
        assertNull(part(second, "language"))
    }

    // A post or comment written in a community goes to its server as the
    // linked account, so the composers are told where and as whom; a forum of
    // ours, whose information names none, gets no line.
    @Test
    fun `a new post in a community learns where it goes, and one in a forum of ours learns nothing`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "c2")), repository)
        until("the destination") { model.destination.value != null }
        assertEquals(Destination("!books@lemmy.example", "@me@lemmy.example"), model.destination.value)

        val ours = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        until("the information asked for") { requests.any { it.first == "/forums/f1/-/information" } }
        repeat(5) { shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS); Thread.sleep(10) }
        assertNull(ours.destination.value)
    }

    @Test
    fun `a post in a community carries where its comments go`() {
        val model = PostViewModel(SavedStateHandle(mapOf("forumId" to "c2", "postId" to "p2")), repository, session, socket)
        until("the post") { model.uiState.value.post.id == "p2" }
        assertEquals(Destination("!books@lemmy.example", "@me@lemmy.example"), model.uiState.value.forum.destination)
    }

    @Test
    fun `a link that is not a web address is not sent`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository)
        model.setTitle("Title")
        model.setBody("Body")
        model.setLink("there.example")
        model.submit()
        repeat(10) { shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS); Thread.sleep(10) }
        assertNull(sent("/forums/-/post/create"))
    }

    @Test
    fun `an edit loads the post's marks and sends each as it stands, so clearing one reaches the server`() {
        val model = NewPostViewModel(SavedStateHandle(mapOf("forumId" to "f1", "postId" to "p1")), repository)
        until("the post") { model.link.value.isNotEmpty() }
        assertTrue(model.sensitive.value)
        assertEquals("fr", model.language.value)
        model.setLink("")
        model.setSensitive(false)
        model.setLanguage("")
        model.submit()
        until("the edit") { model.uiState.value.postSuccess }
        val body = sent("/forums/f1/-/p1/edit")!!
        assertEquals("", part(body, "url"))
        assertEquals("0", part(body, "sensitive"))
        assertEquals("", part(body, "language"))
    }

    @Test
    fun `an author from another network is blocked by their page, and their server by its domain`() {
        val model = PostViewModel(SavedStateHandle(mapOf("forumId" to "f1", "postId" to "p1")), repository, session, socket)
        until("the post") { model.uiState.value.post.id == "p1" }
        model.block("https://lemmy.example/u/someone")
        until("the block") { model.uiState.value.done == R.string.forums_blocked }
        assertEquals("target=https%3A%2F%2Flemmy.example%2Fu%2Fsomeone", sent("/forums/-/blocks/add"))
    }

    @Test
    fun `a community read through a linked account is blocked by its address, and the screen leaves it`() {
        val model = ForumViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository, SavedRepository(api, Gson(), session), socket, session)
        val events = mutableListOf<ForumEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        until("the forum") { model.uiState.value.forum.address.isNotEmpty() }
        model.blockCommunity()
        until("the block") { events.any { it is ForumEvent.Unsubscribed } }
        assertEquals("target=%21books%40lemmy.example", sent("/forums/-/blocks/add"))
        job.cancel()
    }

    @Test
    fun `a forum's Share hands other apps the link it is joined by, and Mochi the forum by name and address`() {
        val model = ForumViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository, SavedRepository(api, Gson(), session), socket, session)
        until("the forum") { model.uiState.value.forum.fingerprint == "fp1" }
        var shared: Shared? = null
        val job = CoroutineScope(Dispatchers.Main).launch { model.shares.collect { shared = it } }
        model.share()
        until("the share") { shared != null }
        job.cancel()
        assertTrue(requests.any { it.first == "/forums/f1/-/share" })
        // The sheet the screen's ShareSheet opens with it.
        share(context, shared!!)
        val chooser = shadowOf(context).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals("mochi://12D3KooWPeer/f1", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Books", send.getStringExtra(EXTRA_WORDS))
        assertEquals(server.url("/").toString().trimEnd('/') + "/forums/fp1", send.getStringExtra(EXTRA_ADDRESS))
    }

    @Test
    fun `a community is joined as the first hosted account by address, and a Lemmy account's communities are read in`() {
        val model = CommunitiesViewModel(repository)
        val events = mutableListOf<CommunitiesEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        until("the accounts") { model.hosted.value.isNotEmpty() && model.lemmy.value.isNotEmpty() }
        assertEquals(listOf("h1", "h2"), model.hosted.value.map { it.id })
        assertEquals(listOf("l1"), model.lemmy.value.map { it.id })
        model.join("  !books@lemmy.example ", "")
        until("the join") { events.any { it is CommunitiesEvent.Joined } }
        assertEquals("address=%21books%40lemmy.example&account=h1", sent("/forums/-/communities/join"))
        assertEquals(CommunitiesEvent.Joined("cfp", false), events.first { it is CommunitiesEvent.Joined })
        model.add(model.lemmy.value.first())
        until("the add") { events.any { it is CommunitiesEvent.Added } }
        model.import(model.lemmy.value.first())
        until("the import") { events.any { it is CommunitiesEvent.Imported } }
        assertTrue((events.first { it is CommunitiesEvent.Imported } as CommunitiesEvent.Imported).answer.more)
        assertEquals("account=l1", sent("/forums/-/communities/import"))
        job.cancel()
    }

    // A snackbar keeps its caller waiting while it shows: the forum must not
    // wait behind one.
    @Test
    fun `a joined community's forum opens at once, and only a join with no forum says so in words`() {
        var opened = ""
        runBlocking {
            withTimeout(2_000) {
                communityJoined(CommunitiesEvent.Joined("cfp", false), { opened = it }, { awaitCancellation() }) { "Joined" }
            }
        }
        assertEquals("cfp", opened)
        val said = mutableListOf<String>()
        runBlocking {
            communityJoined(CommunitiesEvent.Joined("", true), { opened = "none" }, { said.add(it) }) { already -> if (already) "Already" else "Joined" }
        }
        assertEquals(listOf("Already"), said)
        assertEquals("cfp", opened)
    }

    /** The forums step-up client against the stand-in server, which answers an emailed code with a proof named as the code is. */
    private fun stepUpClient() = ForumsStepUpClient(api, PasskeyManager(context, SessionManager(context)))

    private fun community() = CommunityViewModel(SavedStateHandle(mapOf("forumId" to "f1")), repository, stepUpClient())

    /** Prove the step-up [controller] waits on with an emailed code, as the dialog does, and hand the proof over. */
    private fun prove(controller: StepUpController, token: String) {
        val proof = runBlocking { withTimeout(5_000) { controller.client.verifyEmail(token) } }.token
        controller.onVerified(checkNotNull(proof) { "the server answered no proof" })
    }

    @Test
    fun `a forum is published as a community on the domain chosen, and withdrawn once the user confirms it is them`() {
        val model = community()
        val events = mutableListOf<CommunityEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        model.load(sensitive = false)
        until("the state") { model.state.value != null }
        assertEquals(listOf("a.example", "b.example"), model.domains(model.state.value))
        model.publish(" Books ", "a.example")
        until("the publish") { model.state.value?.published == true }
        assertEquals("forum=f1&name=books&domain=a.example", sent("/forums/f1/-/publish/set"))
        assertTrue(events.contains(CommunityEvent.Done(R.string.forums_community_published)))
        model.withdraw()
        assertTrue("THE POINT: withdrawing asks for the step-up", model.stepUp.visible.value)
        assertNull("THE POINT: nothing is sent before the user confirms it is them", sent("/forums/f1/-/publish/clear"))
        prove(model.stepUp, "proof1")
        until("the withdrawal") { model.state.value?.published == false }
        assertEquals("THE POINT: the withdrawal carries the proof", "forum=f1&token=proof1", sent("/forums/f1/-/publish/clear"))
        job.cancel()
    }

    @Test
    fun `a step-up backed out of withdraws nothing`() {
        val model = community()
        model.load(sensitive = false)
        until("the state") { model.state.value != null }
        model.withdraw()
        assertTrue(model.stepUp.visible.value)
        model.stepUp.cancel()
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertNull("THE POINT: no withdrawal goes without the step-up", sent("/forums/f1/-/publish/clear"))
        assertFalse(model.busy.value)
    }

    // The switch keeps its look while its change goes, so a tap meanwhile
    // must not move it or send a second change.
    @Test
    fun `the sensitive mark takes no second tap while its change goes`() {
        val gate = CountDownLatch(1)
        sensitiveGate = gate
        val model = community()
        model.load(sensitive = false)
        model.setSensitive(true)
        until("the change sent") { requests.any { it.first == "/forums/f1/-/sensitive/set" } }
        model.setSensitive(false)
        assertTrue(model.sensitive.value)
        sensitiveGate = null
        gate.countDown()
        until("the mark") { !model.busy.value }
        assertTrue(model.sensitive.value)
        assertEquals(1, requests.count { it.first == "/forums/f1/-/sensitive/set" })
    }

    @Test
    fun `the sensitive mark is saved, and put back when the server refuses it`() {
        val model = community()
        model.load(sensitive = false)
        model.setSensitive(true)
        until("the mark") { sent("/forums/f1/-/sensitive/set") != null && !model.busy.value }
        assertEquals("forum=f1&sensitive=1", sent("/forums/f1/-/sensitive/set"))
        assertTrue(model.sensitive.value)

        refuseSensitive = true
        requests.clear()
        model.setSensitive(false)
        until("the refusal") { sent("/forums/f1/-/sensitive/set") != null && !model.busy.value }
        assertTrue(model.sensitive.value)
        assertFalse(sent("/forums/f1/-/sensitive/set").isNullOrEmpty())
    }

    /** Lets a request already on its way reach the server: one sent alongside would have by now. */
    private fun settle() = repeat(30) {
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.MILLISECONDS)
        Thread.sleep(10)
    }

    @Test
    fun `a join tapped while a Lemmy account's add runs waits for it, both showing busy, instead of being dropped`() {
        val gate = CountDownLatch(1)
        addGate = gate
        val model = CommunitiesViewModel(repository)
        val events = mutableListOf<CommunitiesEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        until("the accounts") { model.hosted.value.isNotEmpty() && model.lemmy.value.isNotEmpty() }
        model.add(model.lemmy.value.first())
        until("the add") { sent("/forums/-/communities/add") != null }
        model.join("!books@lemmy.example", "")
        model.join("!books@lemmy.example", "")
        assertEquals(setOf("add/l1", "join"), model.busy.value)
        settle()
        assertNull(sent("/forums/-/communities/join"))
        gate.countDown()
        until("the join") { events.any { it is CommunitiesEvent.Joined } && model.busy.value.isEmpty() }
        assertEquals(1, requests.count { it.first == "/forums/-/communities/join" })
        // One at a time, in the order tapped: the join waited for the add's answer.
        assertEquals(listOf("add", "added", "join"), order)
        job.cancel()
    }

    @Test
    fun `a refused join says so, and joins nothing`() {
        val model = CommunitiesViewModel(repository)
        val events = mutableListOf<CommunitiesEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch { model.events.collect { events.add(it) } }
        until("the accounts") { model.hosted.value.isNotEmpty() }
        joinRefused = true
        model.join("!none@lemmy.example", "")
        until("the refusal") { events.any { it is CommunitiesEvent.Failure } && model.busy.value.isEmpty() }
        assertFalse(events.any { it is CommunitiesEvent.Joined })
        job.cancel()
    }

    @Test
    fun `the community a search names is looked up once typing pauses`() {
        val model = CommunitiesViewModel(repository)
        until("the accounts") { model.hosted.value.isNotEmpty() }
        model.look("!b@lemmy.world")
        // A pause between keys, shorter than typing's pause, with time for an answer.
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            Thread.sleep(100)
        }
        model.look(" !technology@lemmy.world ")
        until("the community") { model.found.value.community != null }
        val found = model.found.value
        assertEquals("!technology@lemmy.world", found.query)
        assertEquals("Technology", found.community?.name)
        assertEquals("technology@lemmy.world", found.community?.handle)
        assertTrue(found.answers("!technology@lemmy.world"))
        // THE POINT: what was typed while typing went on is not looked up.
        assertEquals(listOf("!technology@lemmy.world"), lookups.toList())
        // The same search again asks nothing more.
        model.look("!technology@lemmy.world")
        settle()
        assertEquals(1, lookups.size)
    }

    @Test
    fun `a community typed before the hosted accounts are known is looked up once they are`() {
        val model = CommunitiesViewModel(repository)
        model.look("!technology@lemmy.world")
        until("the community") { model.found.value.community != null }
        assertEquals(listOf("!technology@lemmy.world"), lookups.toList())
    }

    @Test
    fun `a search that names no community, or one nothing answers to, shows nothing from elsewhere`() {
        val model = CommunitiesViewModel(repository)
        until("the accounts") { model.hosted.value.isNotEmpty() }
        model.look("technology")
        assertEquals(CommunityLookup(), model.found.value)
        assertFalse(model.found.value.answers("technology"))
        model.look("!none@lemmy.example")
        assertTrue("the lookup on its way stands in for no forums found", model.found.value.answers("!none@lemmy.example"))
        until("the answer") { !model.found.value.loading }
        assertNull(model.found.value.community)
        assertFalse(model.found.value.answers("!none@lemmy.example"))
        settle()
        assertEquals(listOf("!none@lemmy.example"), lookups.toList())
    }
}
