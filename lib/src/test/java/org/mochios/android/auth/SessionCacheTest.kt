// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import android.accounts.AccountManager
import android.graphics.Bitmap
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.memory.MemoryCache
import coil3.request.Options
import coil3.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.account.MochiAccount
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.ui.auth.NetworkStore
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.android.ui.components.RevalidatingCacheStrategy
import org.mochios.android.ui.components.imageFetcher
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * What the session costs per request and what it leaves behind: the server
 * re-sends the session cookie on every request to extend it, and the image
 * cache serves what it holds without asking the server who is looking.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionCacheTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var client: OkHttpClient
    private lateinit var images: ImageLoader

    /** The server's origin, as the session manager holds it. */
    private fun origin() = server.url("/").toString().trimEnd('/')

    /** [identity] on the server, as [SessionManager.account] names it. */
    private fun account(identity: String) = "$identity ${origin()}"

    /** Each account [session] took off the phone, in order, as its listener heard it. */
    private val removed = ConcurrentLinkedQueue<String>()

    @Before
    fun begin() {
        FakeKeystore.install()
        server = MockWebServer()
        server.start()
        session = SessionManager(context) { identity -> removed += identity }
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(server.url("/").toString())
            session.saveSession("first", origin = origin())
        }
        removed.clear()
        client = OkHttpClient.Builder().cookieJar(session.cookieJar).build()
        images = ImageLoader.Builder(context)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(1 shl 20).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, "images-test").toOkioPath())
                    .maxSizeBytes(1L shl 20)
                    .build()
            }
            .build()
        SingletonImageLoader.setUnsafe(images)
    }

    @After
    fun end() {
        server.shutdown()
        SingletonImageLoader.reset()
    }

    private fun renewed(value: String) {
        server.enqueue(MockResponse().addHeader("Set-Cookie", "session=$value; Path=/; Max-Age=31536000"))
        client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
    }

    @Test
    fun `the server sending the session again writes nothing`() {
        // Every write to the credential store is a new emission of it: a
        // re-sealed session differs from the stored one even when its value
        // does not.
        val writes = AtomicInteger()
        val watch = CoroutineScope(Dispatchers.IO).launch { session.isAuthenticated.collect { writes.incrementAndGet() } }
        try {
            val deadline = System.currentTimeMillis() + 5_000
            while (writes.get() == 0) {
                check(System.currentTimeMillis() < deadline) { "the store never emitted" }
                Thread.sleep(10)
            }
            val before = writes.get()
            repeat(3) { renewed("first") }
            Thread.sleep(300)
            assertEquals(before, writes.get())
        } finally {
            watch.cancel()
        }
        assertEquals("first", runBlocking { session.currentToken.first() })
    }

    // Older cores sent the session again with every answer: one to a request
    // sent before an account switch carries the last account's.
    @Test
    fun `a session an answer sets is neither kept nor sent`() {
        runBlocking { session.saveSession("second", "bob", origin()) }
        renewed("first")
        assertEquals("THE POINT: not kept", "second", runBlocking { session.currentToken.first() })
        server.enqueue(MockResponse())
        client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
        server.takeRequest()
        assertEquals("THE POINT: nor sent", "session=second", server.takeRequest().getHeader("Cookie"))
    }

    // Core reads this name before the plain one: one an answer left in the
    // jar would ride every request across an account switch.
    @Test
    fun `a hosted session an answer sets is not sent`() {
        server.enqueue(MockResponse().addHeader("Set-Cookie", "__Host-session=other; Path=/"))
        client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
        server.enqueue(MockResponse())
        client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
        server.takeRequest()
        assertEquals("THE POINT", "session=first", server.takeRequest().getHeader("Cookie"))
    }

    // Two accounts on two servers taken up at once: one's session was kept
    // after the other's server was chosen, and sent there.
    @Test
    fun `a session minted on another server is neither kept nor sent`() {
        runBlocking { session.saveSession("s1", "alice", origin()) }
        assertEquals(false, runBlocking { session.saveSession("foreign", "mallory", "https://elsewhere.example") })
        assertEquals("THE POINT: not kept", "s1", runBlocking { session.currentToken.first() })
        assertEquals("the account held stays named", account("alice"), session.account.value)
        server.enqueue(MockResponse())
        client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
        assertEquals("THE POINT: nor sent", "session=s1", server.takeRequest().getHeader("Cookie"))
        assertEquals("the server's own, however written", true, runBlocking { session.saveSession("s2", "bob", server.url("/feeds").toString()) })
    }

    // A store edit that throws (a full disk, a key that will not seal)
    // leaves the store as it was, and the account it held was left unnamed
    // for the rest of the process: its own images uncached, its downloads
    // filed under none.
    @Test
    fun `a session that cannot be kept leaves the account held named`() {
        var refusing = false
        val vault = object : Vault {
            private val keystore = Keystore("mochi.credentials")

            override fun key(): javax.crypto.SecretKey {
                if (refusing) throw java.security.ProviderException("the keystore refused")
                return keystore.key()
            }
        }
        val sessions = SessionManager(context, vault) {}
        runBlocking { sessions.saveSession("s1", "alice", origin()) }
        refusing = true
        val kept = runCatching { runBlocking { sessions.saveSession("s2", "bob", origin()) } }
        assertTrue("the edit threw", kept.exceptionOrNull() is java.security.ProviderException)
        assertEquals("THE POINT", account("alice"), sessions.account.value)
        refusing = false
        assertEquals("the store kept the session before", "s1", runBlocking { sessions.currentToken.first() })
    }

    // The sign-in went out to one server, and another was chosen before the
    // answer came back.
    @Test
    fun `a sign-in answered after another server was chosen is not kept`() {
        val other = MockWebServer().apply { start() }
        try {
            other.enqueue(MockResponse().addHeader("Set-Cookie", "session=foreign; Path=/").setBody("""{"has_identity": true}"""))
            val retrofit = Retrofit.Builder()
                .baseUrl(other.url("/"))
                .client(OkHttpClient.Builder().cookieJar(session.cookieJar).build())
                .addConverterFactory(GsonConverterFactory.create())
                .build()
            val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
            val failure = runCatching { runBlocking { auth.verifyCode("123456") } }.exceptionOrNull()
            assertTrue("THE POINT: it fails", failure is AuthRepository.Moved)
            assertTrue("as a server not reached", failure!!.toMochiError() is MochiError.NetworkError)
            assertEquals("THE POINT: not kept", "first", runBlocking { session.currentToken.first() })
            server.enqueue(MockResponse())
            client.newCall(Request.Builder().url(server.url("/feeds/-/info")).build()).execute().close()
            assertEquals("THE POINT: nor sent", "session=first", server.takeRequest().getHeader("Cookie"))
            // An image a peer names on the server that answered.
            other.enqueue(MockResponse())
            OkHttpClient.Builder().cookieJar(session.cookieJar).build()
                .newCall(Request.Builder().url(other.url("/people/p/-/avatar")).build()).execute().close()
            other.takeRequest()
            assertNull("THE POINT: nor sent to the server that answered", other.takeRequest().getHeader("Cookie"))
        } finally {
            other.shutdown()
        }
    }

    // A fetch of an app's token running as the session is replaced brings a
    // token the server minted for either account.
    @Test
    fun `a token minted under a session since replaced is not kept`() {
        val before = runBlocking { session.moment() }
        runBlocking { session.saveSession("s1", "alice", origin()) }
        assertEquals(false, runBlocking { session.keepToken("feeds", "token-s0", before) })
        assertNull("THE POINT", runBlocking { session.getToken("feeds") })
        val held = runBlocking { session.moment() }
        assertEquals(true, runBlocking { session.keepToken("feeds", "token-s1", held) })
        assertEquals("token-s1", runBlocking { session.getToken("feeds") })
        // Switched away and back: the session reads as it did, and the
        // account switched to may have been the one the server minted for.
        runBlocking {
            session.saveSession("s2", "bob", origin())
            session.saveSession("s1", "alice", origin())
        }
        assertEquals("THE POINT: not the same session", false, runBlocking { session.keepToken("feeds", "token-either", held) })
        assertNull(runBlocking { session.getToken("feeds") })
    }

    /**
     * Runs [change] on a dispatcher that runs what is dispatched to it only
     * when asked, until [landed] says its edit of the store has been written:
     * what follows the write is queued only once the write has landed, and is
     * left queued. Returns what lets the rest run. With [cancel], the change's
     * caller is cancelled there, as one waiting on the write would be.
     */
    private fun midway(change: suspend () -> Unit, cancel: Boolean = false, landed: () -> Boolean): () -> Unit {
        val queue = ConcurrentLinkedQueue<Runnable>()
        val paused = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.add(block)
            }
        }
        val job = CoroutineScope(paused).launch { change() }
        val deadline = System.currentTimeMillis() + 5_000
        while (!landed()) {
            check(System.currentTimeMillis() < deadline) { "the change never wrote" }
            if (queue.peek() != null && !landed()) queue.poll()!!.run() else Thread.sleep(1)
        }
        if (cancel) job.cancel()
        return {
            val finish = System.currentTimeMillis() + 15_000
            while (!job.isCompleted) {
                check(System.currentTimeMillis() < finish) { "the change never finished" }
                queue.poll()?.run() ?: Thread.sleep(1)
            }
        }
    }

    // The generation moved on inside the store's edit, which goes on handing
    // out the session before until its write lands: a mint sent with that
    // session in between, read under the generation after, was kept as the
    // next account's.
    @Test
    fun `a token minted under the session before is not kept as the next one's is written`() {
        fun race(change: suspend () -> Unit, after: String?) {
            val before = runBlocking { session.moment() }
            val rest = midway(change) { runBlocking { session.currentToken.first() } == after }
            try {
                assertEquals("THE POINT: the generation waits for the write", before.generation, session.generation)
                assertEquals("THE POINT: kept for neither", false, runBlocking { session.keepToken("feeds", "token-before", before) })
            } finally {
                rest()
            }
            assertNotEquals("moved once written", before.generation, session.generation)
            assertNull(runBlocking { session.getToken("feeds") })
        }
        race({ session.saveSession("second", "bob", origin()) }, "second")
        race({ session.setServerUrl("https://elsewhere.example") }, null)
    }

    // The store can take an edit and still hand a caller cancelled as it
    // waited the cancellation: the session was replaced in the store, but the
    // generation stayed, and the account went unnamed.
    @Test
    fun `a session change whose caller is cancelled as it is written still moves the generation`() {
        fun race(change: suspend () -> Unit, after: String?) {
            val before = session.generation
            val rest = midway(change, cancel = true) { runBlocking { session.currentToken.first() } == after }
            rest()
            assertNotEquals("THE POINT: the generation moved", before, session.generation)
        }
        race({ session.saveSession("second", "bob", origin()) }, "second")
        assertEquals("THE POINT: and the account is named", account("bob"), session.account.value)
        race({ session.setServerUrl("https://elsewhere.example") }, null)
        assertEquals("THE POINT: and the server held", "https://elsewhere.example", session.server.value)
        assertNull(session.account.value)
    }

    // A moment is kept with what was asked under it, the asset tokens and the
    // identity read, which signing out does not empty: it held the session
    // cookie itself.
    @Test
    fun `a moment holds no session`() {
        val cookie = "plain-session-cookie"
        runBlocking { session.saveSession(cookie, "alice", origin()) }
        val moment = runBlocking { session.moment() }
        for (field in SessionManager.Moment::class.java.declaredFields) {
            field.isAccessible = true
            assertFalse("THE POINT: ${field.name}", field.get(moment).toString().contains(cookie))
        }
        assertFalse(moment.toString().contains(cookie))
        assertTrue("it stands for the session", runBlocking { session.current(moment) })
        runBlocking { session.saveSession("other", "alice", origin()) }
        assertFalse("and for no other", runBlocking { session.current(moment) })
    }

    // The sign-in went out, and another account on the same server was taken
    // up before its answer came back.
    @Test
    fun `a sign-in answered after another account was taken up is not kept`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                runBlocking { session.saveSession("adopted", "bob", origin()) }
                return MockResponse().addHeader("Set-Cookie", "session=late; Path=/").setBody("""{"has_identity": true}""")
            }
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().cookieJar(session.cookieJar).build())
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        val failure = runCatching { runBlocking { auth.verifyCode("123456") } }.exceptionOrNull()
        assertTrue("it fails", failure is AuthRepository.Moved)
        assertEquals("THE POINT: the account taken up keeps its session", "adopted", runBlocking { session.currentToken.first() })
        assertEquals(account("bob"), session.account.value)
    }

    // A sign-in ceremony left in the browser, finished after another account
    // was taken up or signed in, would sign in over it.
    @Test
    fun `a session kept ends the sign-in ceremony waiting on the browser`() {
        runBlocking { session.saveOAuthVerifier("verifier", "nonce") }
        assertEquals(true, runBlocking { session.oauthCeremony() }.hasVerifier)
        runBlocking { session.saveSession("adopted", "bob", origin()) }
        assertEquals("THE POINT: an account taken up", SessionManager.OAuthCeremony(false, null), runBlocking { session.oauthCeremony() })
        runBlocking {
            session.saveOAuthVerifier("verifier", "nonce")
            session.saveSession("signed", origin = origin())
        }
        assertEquals("a sign-in", SessionManager.OAuthCeremony(false, null), runBlocking { session.oauthCeremony() })
        runBlocking {
            session.saveOAuthVerifier("verifier", "nonce")
            session.saveSession("foreign", "mallory", "https://elsewhere.example")
        }
        assertEquals("a session not kept leaves it", SessionManager.OAuthCeremony(true, "nonce"), runBlocking { session.oauthCeremony() })
    }

    // A 401 judged for one session, cleared as another account's is held,
    // signed that account out, its row and synced contacts and calendars too.
    @Test
    fun `a sign-out for a session no longer held does nothing`() {
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        runBlocking {
            session.saveSession("s2", "bob", origin())
            session.setBoundAccount("bob")
        }
        MochiAccount.upsert(context, "bob", "Bob", "", origin(), null, "s2")
        assertEquals(false, runBlocking { session.clearIfHeld("first") })
        assertEquals("THE POINT", "s2", runBlocking { session.currentToken.first() })
        assertEquals("bob", runBlocking { session.getBoundIdentity() })
        assertNotNull(MochiAccount.byIdentity(context, "bob"))
        assertEquals(true, runBlocking { session.clearIfHeld("s2") })
        assertNull(runBlocking { session.currentToken.first() })
        assertNull("the session held is signed out with its account", MochiAccount.byIdentity(context, "bob"))
    }

    // Leaving the app part way through a sign-out cancels it: the store
    // emptied, the account's row and sealed session stayed for the next
    // start to sign in with.
    @Test
    fun `a sign-out cancelled as it runs still removes the account`() {
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        runBlocking {
            session.saveSession("s2", "bob", origin())
            session.setBoundAccount("bob")
        }
        MochiAccount.upsert(context, "bob", "Bob", "", origin(), null, "s2")
        // Runs what is dispatched to it only when asked, so the sign-out can
        // be cancelled once its edit of the store has landed.
        val queue = ConcurrentLinkedQueue<Runnable>()
        val paused = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.add(block)
            }
        }
        val signing = CoroutineScope(paused).launch { session.signOut(session.occupant().session) }
        val deadline = System.currentTimeMillis() + 5_000
        while (runBlocking { session.currentToken.first() } != null) {
            check(System.currentTimeMillis() < deadline) { "the sign-out never wrote" }
            queue.poll()?.run() ?: Thread.sleep(5)
        }
        signing.cancel()
        val finish = System.currentTimeMillis() + 15_000
        while (!signing.isCompleted) {
            check(System.currentTimeMillis() < finish) { "the sign-out never finished" }
            queue.poll()?.run() ?: Thread.sleep(5)
        }
        assertNull("THE POINT", MochiAccount.byIdentity(context, "bob"))
        assertNull(runBlocking { session.getBoundIdentity() })
    }

    /** Bob signed in and bound, with his account on the phone. */
    private fun bob() {
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        runBlocking {
            session.saveSession("s2", "bob", origin())
            session.setBoundAccount("bob")
        }
        MochiAccount.upsert(context, "bob", "Bob", "", origin(), null, "s2")
    }

    // A sign-in whose identity read failed is held beside the binding of the
    // account before it: signing it out took that account off the phone.
    @Test
    fun `a sign-out of a session whose account is unknown leaves the account bound`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals("bob", runBlocking { session.getBoundIdentity() })
        val gone = runBlocking { session.signOut("s3") }
        assertNull(runBlocking { session.currentToken.first() })
        assertEquals("THE POINT", "s2", MochiAccount.byIdentity(context, "bob")?.session)
        assertEquals("none signed out with it", emptySet<String>(), gone)
    }

    // An account signed out while a session not yet known to be its own was
    // held stayed on the phone, its sealed session live, once that session
    // turned out to be another's.
    @Test
    fun `an account signed out as an unknown session is held goes once it is another's`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals("it may be bob's", false, runBlocking { session.dropAccount("bob") })
        assertNotNull(MochiAccount.byIdentity(context, "bob"))
        assertTrue("not yet gone", removed.isEmpty())
        assertEquals(true, runBlocking { session.bindSession("s3", "carol") })
        assertNull("THE POINT", MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT: the listener hears it", listOf("bob"), removed.toList())
        assertNull("and its binding", runBlocking { session.getBoundIdentity() })
        assertEquals("s3", runBlocking { session.currentToken.first() })
    }

    @Test
    fun `an account signed out as an unknown session is held stays once it is its own`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        assertEquals(true, runBlocking { session.bindSession("s3", "bob") })
        assertEquals("THE POINT: signed in again", "s2", MochiAccount.byIdentity(context, "bob")?.session)
        assertTrue(removed.isEmpty())
        // Remembered no longer: a later session of another's leaves it.
        runBlocking { session.saveSession("s4", origin = origin()) }
        assertEquals(true, runBlocking { session.bindSession("s4", "carol") })
        assertNotNull("THE POINT: forgotten once bob signed in again", MochiAccount.byIdentity(context, "bob"))
    }

    @Test
    fun `an account signed out as an unknown session is held goes with that session`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        assertEquals("THE POINT", setOf("bob"), runBlocking { session.signOut("s3") })
        assertNull(MochiAccount.byIdentity(context, "bob"))
    }

    // Another app signed the account bound out, and the sign-out it heard of
    // cleared whatever session was held by then.
    @Test
    fun `a sign-out elsewhere leaves another account's session`() {
        // Bob's session kept as he is taken up, the binding not yet moved.
        runBlocking {
            session.setBoundAccount("alice")
            session.saveSession("s2", "bob", origin())
        }
        assertEquals("THE POINT", false, runBlocking { session.clearIfBound("alice") })
        assertEquals("s2", runBlocking { session.currentToken.first() })
        runBlocking { session.saveSession("s3", "alice", origin()) }
        assertEquals("the account's own goes", true, runBlocking { session.clearIfBound("alice") })
        assertNull(runBlocking { session.currentToken.first() })
    }

    @Test
    fun `a sign-out elsewhere leaves the session once another account is bound`() {
        // A session not yet known, beside another account's binding.
        runBlocking {
            session.saveSession("s3", origin = origin())
            session.setBoundAccount("bob")
        }
        assertEquals("THE POINT", false, runBlocking { session.clearIfBound("alice") })
        assertEquals("s3", runBlocking { session.currentToken.first() })
        runBlocking { session.setBoundAccount("alice") }
        assertEquals("one not known to be another's goes", true, runBlocking { session.clearIfBound("alice") })
        assertNull(runBlocking { session.currentToken.first() })
    }

    // A sign-out that waited to learn whose the session held was left the
    // binding naming the account signed out: once that session was dropped,
    // a start finding none took the account up again with its sealed session.
    @Test
    fun `an account signed out as an unknown session is held is no longer bound`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals("it may be bob's", false, runBlocking { session.dropAccount("bob") })
        assertNull("THE POINT", runBlocking { session.getBoundIdentity() })
        assertEquals("its row waits", "s2", MochiAccount.byIdentity(context, "bob")?.session)
    }

    // A sign-in refused before it was bound dropped its session alone: the
    // account signed out as it was held stayed on the phone, its sealed
    // session live, for the next start to sign in with again.
    @Test
    fun `an account signed out as an unknown session is held goes when that session is dropped`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        assertEquals(true, runBlocking { session.dropSession("s3") })
        assertNull("THE POINT", MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT: the listener hears it", listOf("bob"), removed.toList())
        // Listed no longer: bob, signed in on the phone again, stays as another account is bound.
        MochiAccount.upsert(context, "bob", "Bob", "", origin(), null, "s5")
        runBlocking { session.saveSession("s4", origin = origin()) }
        assertEquals(true, runBlocking { session.bindSession("s4", "carol") })
        assertEquals("THE POINT: forgotten once gone", "s5", MochiAccount.byIdentity(context, "bob")?.session)
    }

    // An account signed out as an unknown session was held, then taken up
    // again, was still listed as leaving: the next binding of another
    // account took it off the phone, though it had been signed in again.
    @Test
    fun `an account taken up again is no longer leaving`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        // Bob picked again: taking an account up keeps its session, naming it.
        runBlocking { session.saveSession("s2", "bob", origin()) }
        // Then another signs in, and is bound.
        runBlocking { session.saveSession("s4", origin = origin()) }
        assertEquals(true, runBlocking { session.bindSession("s4", "carol") })
        assertEquals("THE POINT", "s2", MochiAccount.byIdentity(context, "bob")?.session)
        assertTrue(removed.isEmpty())
    }

    // Only the app's own sign-out retired the UnifiedPush registration of an
    // account it took off the phone: a 401, a sign-out elsewhere or any other
    // took the account and left its registration with the distributor, which
    // went on showing what the account's server pushed.
    @Test
    fun `a sign-out on a 401 tells the listener of each account it takes`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        assertEquals(true, runBlocking { session.clearIfHeld("s3") })
        assertNull(MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT", listOf("bob"), removed.toList())
    }

    @Test
    fun `a sign-out elsewhere tells the listener of the account it takes`() {
        bob()
        assertEquals(true, runBlocking { session.clearIfBound("bob") })
        assertNull(MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT", listOf("bob"), removed.toList())
    }

    // The account bound left the phone (its row removed in the system's
    // settings) while a session not yet known to be its was held: the
    // sign-out took the session but told no one of the account, so its
    // UnifiedPush registration stayed with the distributor.
    @Test
    fun `a sign-out elsewhere tells the listener of the account bound though the session held is not known to be its`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        MochiAccount.remove(context, "bob")
        assertEquals(true, runBlocking { session.clearIfBound("bob") })
        assertEquals("THE POINT", listOf("bob"), removed.toList())
    }

    // An account signed out as an unknown session was held stayed listed
    // when another server was chosen, which dropped that session: its row
    // and sealed session stayed, to be offered and signed in with again.
    @Test
    fun `an account signed out as an unknown session is held goes when another server is chosen`() {
        bob()
        runBlocking { session.saveSession("s3", origin = origin()) }
        assertEquals(false, runBlocking { session.dropAccount("bob") })
        runBlocking { session.setServerUrl("https://elsewhere.example") }
        assertNull("THE POINT", MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT: the listener hears it", listOf("bob"), removed.toList())
    }

    @Test
    fun `a sign-out of whatever is held tells the listener of the account it takes`() {
        bob()
        runBlocking { session.signOut(session.occupant().session) }
        assertNull(MochiAccount.byIdentity(context, "bob"))
        assertEquals("THE POINT", listOf("bob"), removed.toList())
    }

    // A session kept by a release that recorded no identity with it, signed
    // out before its identity was read: no account went with it, and the one
    // it signs in stayed on the phone, offered to be signed in with again.
    @Test
    fun `a session kept before identities were recorded signs its account out`() {
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        // As an earlier release left it: the session, the binding, and the
        // account's row holding the session, with no identity recorded.
        runBlocking {
            session.saveSession("s2", origin = origin())
            session.setBoundAccount("bob")
        }
        MochiAccount.upsert(context, "bob", "Bob", "", origin(), null, "s2")
        assertEquals("THE POINT: whose it is", "bob", runBlocking { session.occupant().identity })
        assertEquals("THE POINT", setOf("bob"), runBlocking { session.signOut("s2") })
        assertNull(MochiAccount.byIdentity(context, "bob"))
        assertEquals(listOf("bob"), removed.toList())
    }

    // Push's teardown waits for a configure in flight, whose requests and
    // Firebase calls can take minutes, and every session kept waited for all
    // of it: a sign-in could be neither cancelled nor move the screen on.
    @Test
    fun `a session is kept once vacant's work has had its time, and the work goes on`() {
        runBlocking { session.signOut(session.occupant().session) }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val vacating = CoroutineScope(Dispatchers.IO).async {
            session.vacant(patience = 300) {
                started.complete(Unit)
                release.await()
                finished.complete(Unit)
            }
        }
        try {
            runBlocking { withTimeout(5_000) { started.await() } }
            // Waited for apart: a session kept cannot be cancelled.
            val keeping = CoroutineScope(Dispatchers.IO).async { session.saveSession("s2", origin = origin()) }
            val kept = runBlocking { withTimeoutOrNull(10_000) { keeping.await() } }
            assertEquals("THE POINT: kept as the work goes on", true, kept)
            assertFalse(finished.isCompleted)
            assertEquals(true, runBlocking { withTimeout(5_000) { vacating.await() } })
        } finally {
            release.complete(Unit)
        }
        runBlocking { withTimeoutOrNull(5_000) { finished.await() } }
        assertTrue("THE POINT: the work, let go, goes on to its end", finished.isCompleted)
    }

    // Started on a dispatcher of its own, vacant's work could still be
    // waiting to run when the wait ended, and whatever it was to queue for,
    // a sign-in let through then could queue for first.
    @Test
    fun `vacant's work starts on the caller's thread before the wait`() {
        runBlocking { session.signOut(session.occupant().session) }
        val ran = AtomicReference<Thread?>()
        val release = CompletableDeferred<Unit>()
        try {
            val caller = runBlocking {
                session.vacant(patience = 0) {
                    ran.set(Thread.currentThread())
                    release.await()
                }
                Thread.currentThread()
            }
            assertSame("THE POINT", caller, ran.get())
        } finally {
            release.complete(Unit)
        }
    }

    // Started on the caller's thread in a scope already on IO, the work's own
    // move to IO was taken as made: push's teardown ran its file and Firebase
    // calls on the main thread a sign-out runs on.
    @Test
    fun `vacant's work that moves to IO leaves the caller's thread`() {
        runBlocking { session.signOut(session.occupant().session) }
        val ran = AtomicReference<Thread?>()
        val caller = runBlocking {
            session.vacant(patience = 10_000) {
                withContext(Dispatchers.IO) { ran.set(Thread.currentThread()) }
            }
            Thread.currentThread()
        }
        assertNotNull(ran.get())
        assertNotSame("THE POINT", caller, ran.get())
    }

    // The store can take an edit and still hand a caller cancelled as it
    // waited the cancellation: what follows the edit was skipped.
    @Test
    fun `a binding whose caller is cancelled as it is written forgets what the account before held`() {
        runBlocking { session.setBoundAccount("first-identity") }
        LastViewedStore.set(context, "feeds", "feed1")
        midway({ session.setBoundAccount("second-identity") }, cancel = true) { runBlocking { session.getBoundIdentity() } == "second-identity" }()
        assertNull("THE POINT", LastViewedStore.get(context, "feeds"))
    }

    @Test
    fun `a binding undone whose caller is cancelled as it is written forgets what was held`() {
        runBlocking { session.setBoundAccount("second-identity") }
        LastViewedStore.set(context, "feeds", "feed2")
        midway({ session.unbind("second-identity", "first-identity") }, cancel = true) { runBlocking { session.getBoundIdentity() } == "first-identity" }()
        assertNull("THE POINT", LastViewedStore.get(context, "feeds"))
    }

    @Test
    fun `a session bound whose caller is cancelled as it is written names its account`() {
        runBlocking { session.saveSession("s1", origin = origin()) }
        midway({ session.bindSession("s1", "alice") }, cancel = true) { SessionManager(context).account.value == account("alice") }()
        assertEquals("THE POINT", account("alice"), session.account.value)
    }

    @Test
    fun `the key is found in the keystore once and then held`() {
        val vault = Keystore("mochi.test.held")
        val first = vault.key()
        // Gone from the keystore, a key looked up afresh would be a new one.
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("mochi.test.held")
        assertSame(first, vault.key())
    }

    // The session and each push store build their own over one alias. Two that
    // each made a key would leave one of them sealing with a replaced key.
    @Test
    fun `a second keystore over the same alias uses the key the first holds`() {
        val first = Keystore("mochi.test.shared").key()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("mochi.test.shared")
        assertSame(first, Keystore("mochi.test.shared").key())
    }

    private fun hold() {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        images.memoryCache!![MemoryCache.Key("avatar")] = MemoryCache.Value(bitmap.asImage())
        val editor = images.diskCache!!.openEditor("avatar")!!
        images.diskCache!!.fileSystem.write(editor.data) { writeUtf8("bytes") }
        editor.commit()
    }

    private fun held(): Boolean {
        val memory = images.memoryCache!![MemoryCache.Key("avatar")] != null
        val disk = images.diskCache!!.openSnapshot("avatar")?.also { it.close() } != null
        assertEquals("memory and disk agree", memory, disk)
        return memory
    }

    @Test
    fun `signing out empties the image cache`() {
        hold()
        assertNotNull(images.memoryCache!![MemoryCache.Key("avatar")])
        runBlocking { session.signOut(session.occupant().session) }
        assertEquals(false, held())
    }

    @Test
    fun `another account taking the binding empties the image cache`() {
        runBlocking { session.setBoundAccount("first-identity") }
        hold()
        runBlocking { session.setBoundAccount("first-identity") }
        assertEquals("the same account keeps its images", true, held())
        runBlocking { session.setBoundAccount("second-identity") }
        assertEquals(false, held())
    }

    // An avatar its owner had made private to the account signed in before:
    // the next account, which may see it, was refused it as well, without
    // its server being asked, by the image loader's note of the refusal.
    @Test
    fun `a refusal given to the account before does not fail the next account's load`() {
        // A clock that stands still, its answers stamped on it, so the next
        // account's load comes in the moment in which loads take a refusal
        // just given, however long the test runs.
        val clock = 400_000L
        val fetcher = imageFetcher(now = { clock }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder().sentRequestAtMillis(clock).receivedResponseAtMillis(clock).build()
                }
                .build()
        }
        val address = server.url("/people/p/-/avatar").toString().toUri()
        // Off the main thread, on which the image loader refuses to fetch.
        fun load(): Result<String> = runBlocking(Dispatchers.IO) {
            runCatching {
                val fetched = fetcher.create(address, Options(context), images)!!.fetch() as SourceFetchResult
                fetched.source.use { source -> source.source().readUtf8() }
            }
        }
        runBlocking { session.setBoundAccount("first-identity") }
        val before = server.requestCount
        server.enqueue(MockResponse().setResponseCode(403))
        assertTrue("refused to the first account", RevalidatingCacheStrategy.refusal(load().exceptionOrNull()))
        runBlocking { session.setBoundAccount("second-identity") }
        server.enqueue(MockResponse().setBody("avatar"))
        assertEquals("THE POINT: asked, and drawn", "avatar", load().getOrNull())
        assertEquals("both accounts' loads asked the server", 2, server.requestCount - before)
    }

    // An image asked for for the account signed out, answered as the image
    // cache was emptied: stored once it had been, the account before's image
    // stayed on the phone for the next.
    @Test
    fun `an image answered as the account changes is not stored`() {
        runBlocking { session.setBoundAccount("first-identity") }
        val reached = CountDownLatch(1)
        val emptied = CountDownLatch(1)
        val loaded = CountDownLatch(1)
        val real = DiskCache.Builder()
            .directory(File(context.cacheDir, "images-change-test").also { directory -> directory.deleteRecursively() }.toOkioPath())
            .maxSizeBytes(1L shl 20)
            .build()
        // Answered once the cache is emptied, which waits for the load.
        val disk = object : DiskCache by real {
            override fun clear() {
                real.clear()
                emptied.countDown()
                loaded.await(15_000, TimeUnit.MILLISECONDS)
            }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                reached.countDown()
                emptied.await(15_000, TimeUnit.MILLISECONDS)
                return MockResponse().setBody("avatar").addHeader("Cache-Control", "max-age=300")
            }
        }
        val loader = ImageLoader.Builder(context).diskCache { disk }.build()
        SingletonImageLoader.setUnsafe(loader)
        val fetcher = imageFetcher { OkHttpClient() }
        val address = server.url("/people/p/-/avatar").toString()
        val loading = CoroutineScope(Dispatchers.IO).async {
            try {
                runCatching {
                    val fetched = fetcher.create(address.toUri(), Options(context), loader)!!.fetch() as SourceFetchResult
                    fetched.source.use { source -> source.source().readUtf8() }
                }
            } finally {
                loaded.countDown()
            }
        }
        assertTrue(reached.await(15_000, TimeUnit.MILLISECONDS))
        runBlocking { session.setBoundAccount("second-identity") }
        assertEquals("the load begun before is given its image", "avatar", runBlocking { loading.await() }.getOrNull())
        assertNull("THE POINT: nothing of it is stored", disk.openSnapshot(address)?.also { snapshot -> snapshot.close() })
    }

    @Test
    fun `another server empties the image cache`() {
        hold()
        runBlocking { session.setServerUrl("https://elsewhere.example") }
        assertEquals(false, held())
        assertNull(runBlocking { session.currentToken.first() })
    }

    // Each app reopens the item it last had open, which another account, or
    // the same name on another server, cannot find.
    @Test
    fun `signing out forgets the items the apps last had open`() {
        LastViewedStore.set(context, "feeds", "feed1")
        runBlocking { session.signOut(session.occupant().session) }
        assertNull(LastViewedStore.get(context, "feeds"))
    }

    @Test
    fun `another account taking the binding forgets the items the apps last had open`() {
        runBlocking { session.setBoundAccount("first-identity") }
        LastViewedStore.set(context, "forums", "forum1")
        runBlocking { session.setBoundAccount("first-identity") }
        assertEquals("the same account keeps them", "forum1", LastViewedStore.get(context, "forums"))
        runBlocking { session.setBoundAccount("second-identity") }
        assertNull(LastViewedStore.get(context, "forums"))
    }

    // An account that was never bound - its account read failed - leaves
    // what it had open as surely as one that was.
    @Test
    fun `an account taking the binding from none forgets the items the apps last had open`() {
        LastViewedStore.set(context, "forums", "forum1")
        runBlocking { session.setBoundAccount("first-identity") }
        assertNull("THE POINT", LastViewedStore.get(context, "forums"))
    }

    // Core takes an app's token only for the user its session signs in.
    @Test
    fun `another account's session drops the apps' tokens and the same account's keeps them`() {
        runBlocking {
            session.saveSession("s1", "alice", origin())
            session.keepToken("feeds", "alice-token", session.moment())
            session.saveSession("s1-again", "alice", origin())
        }
        assertEquals("the same account's", "alice-token", runBlocking { session.getToken("feeds") })
        runBlocking { session.saveSession("s2", "bob", origin()) }
        assertNull("THE POINT: not given to another account's requests", runBlocking { session.getToken("feeds") })
        runBlocking {
            session.keepToken("feeds", "bob-token", session.moment())
            session.saveSession("s3", origin = origin())
        }
        assertNull("nor to a session whose account is not yet known", runBlocking { session.getToken("feeds") })
    }

    // A host whose images both accounts load would see one cookie for both.
    @Test
    fun `a new session drops other hosts' cookies and keeps the server's own`() {
        val elsewhere = "https://cdn.example/".toHttpUrl()
        val own = server.url("/")
        session.cookieJar.saveFromResponse(elsewhere, listOf(Cookie.parse(elsewhere, "track=1")!!))
        session.cookieJar.saveFromResponse(own, listOf(Cookie.parse(own, "lang=fi")!!))
        runBlocking { session.saveSession("second", "bob", origin()) }
        assertTrue("THE POINT", session.cookieJar.loadForRequest(elsewhere).isEmpty())
        assertEquals(listOf("lang", "session"), session.cookieJar.loadForRequest(own).map { cookie -> cookie.name }.sorted())
    }

    // A request made for the account held is sent with its credential only
    // while that account is named: it is unnamed before its session goes, and
    // the next is named only once its own is held.
    @Test
    fun `the account is unnamed before another's session is kept`() {
        val still = SessionManager(context)
        runBlocking { still.saveSession("first", "alice", origin()) }
        // Each account named, with the session stored as it was named: the
        // collector runs as the name is set, and reads the store before the
        // change goes on.
        val named = mutableListOf<Pair<String?, String?>>()
        val watching = CoroutineScope(Dispatchers.Unconfined).launch {
            still.account.collect { account -> named += account to runBlocking { still.currentToken.first() } }
        }
        try {
            runBlocking { still.saveSession("second", "bob", origin()) }
        } finally {
            watching.cancel()
        }
        assertEquals(account("alice") to "first", named.first())
        assertEquals("THE POINT: unnamed before the second account's session is stored", null to "first", named[1])
        assertEquals("THE POINT: the second account named only beside its own session", account("bob") to "second", named[2])
        assertEquals(3, named.size)
    }

    // The account a session is bound to is named as that session's: were it
    // named after the binding's write, another account's session kept in
    // between would be held beside the first account's name.
    @Test
    fun `an account bound as another's session is kept is not named beside it`() {
        runBlocking { session.saveSession("s1", origin = origin()) }
        // Runs what is dispatched to it only when asked, so the binding can be
        // held between its write and what follows it.
        val queue = ConcurrentLinkedQueue<Runnable>()
        val paused = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.add(block)
            }
        }
        fun drain() {
            while (true) queue.poll()?.run() ?: return
        }
        // The account the store holds, read afresh.
        fun stored() = SessionManager(context).account.value
        val binding = CoroutineScope(paused).async { session.bindSession("s1", "alice") }
        // The binding runs up to its write, which runs its change here too,
        // and no further: what is asked for once the write has landed is what
        // follows it.
        val deadline = System.currentTimeMillis() + 5_000
        while (stored() == null) {
            check(System.currentTimeMillis() < deadline) { "the binding never wrote" }
            if (queue.peek() != null && stored() == null) queue.poll()!!.run() else Thread.sleep(5)
        }
        val saving = CoroutineScope(Dispatchers.IO).async { session.saveSession("s2", "bob", origin()) }
        // Unserialised, the save runs to its end here; serialised, it waits
        // for the binding.
        runBlocking { withTimeoutOrNull(2_000) { saving.await() } }
        val finish = System.currentTimeMillis() + 15_000
        while (!binding.isCompleted) {
            check(System.currentTimeMillis() < finish) { "the binding never finished" }
            drain()
            Thread.sleep(10)
        }
        assertEquals(true, runBlocking { binding.await() })
        assertEquals(true, runBlocking { withTimeout(15_000) { saving.await() } })
        assertEquals("s2", runBlocking { session.currentToken.first() })
        assertEquals("THE POINT", account("bob"), session.account.value)
    }

    // The address is where the app points, not part of the session: emptied,
    // the next sign-in went to mochi-os.org with nothing saying so.
    @Test
    fun `signing out keeps the server address and its theme`() {
        runBlocking {
            session.saveTheme(1f, 2f, 3f)
            session.keepToken("feeds", "token", session.moment())
            session.setBoundAccount("first-identity")
            session.signOut(session.occupant().session)
        }
        val origin = server.url("/").toString().trimEnd('/')
        assertEquals(origin, runBlocking { session.serverUrl.first() })
        assertEquals(origin, session.server.value)
        assertEquals(SessionManager.ThemeAnchors(1f, 2f, 3f), runBlocking { session.themeAnchors.first() })
        assertNull(runBlocking { session.currentToken.first() })
        assertNull(runBlocking { session.getToken("feeds") })
        assertNull(runBlocking { session.getBoundIdentity() })
    }

    @Test
    fun `signing out deletes the downloaded attachments`() {
        val held = File(File(context.cacheDir, "attachments"), "1_report.pdf").apply {
            parentFile!!.mkdirs()
            writeText("x")
        }
        runBlocking { session.signOut(session.occupant().session) }
        assertEquals(false, held.exists())
    }

    // A save's or an upload's copy is deleted when its transfer ends, but a
    // process that ended with the transfer left it, after the sign-out too.
    @Test
    fun `signing out deletes what a save or an upload staged`() {
        val staged = listOf("downloads/download1.tmp", "picked/report.pdf").map { name ->
            File(context.cacheDir, name).apply {
                parentFile!!.mkdirs()
                writeText("x")
            }
        }
        runBlocking { session.signOut(session.occupant().session) }
        assertEquals("THE POINT", listOf(false, false), staged.map { file -> file.exists() })
    }

    // A pasted page's address kept its path in every address built from it:
    // the socket, the images and push all went to /login/...
    @Test
    fun `the server is stored as its origin`() {
        runBlocking { session.setServerUrl("https://example.org:8443/login?next=1#top") }
        assertEquals("https://example.org:8443", runBlocking { session.serverUrl.first() })
        assertEquals("held in memory at once", "https://example.org:8443", session.server.value)
        runBlocking { session.setServerUrl("https://example.org:443/") }
        assertEquals("https://example.org", session.server.value)
    }

    // Requests are retargeted from the address held in memory: a write that
    // left it to the store's next emission would send the first requests
    // after it to the server before.
    @Test
    fun `the address is held in memory as it is written`() {
        val still = SessionManager(context)
        runBlocking { still.setServerUrl("https://written.example/login") }
        assertEquals("https://written.example", still.server.value)
    }

    @Test
    fun `an address carrying a user name is refused`() {
        val refused = runCatching { runBlocking { session.setServerUrl("https://user:secret@example.org") } }
        assertEquals(IllegalArgumentException::class.java, refused.exceptionOrNull()?.javaClass)
        assertEquals(server.url("/").toString().trimEnd('/'), session.server.value)
    }

    // The sign-in screen offers the Mastodon server or Bluesky handle a
    // network sign-in last began with, which would name the account to
    // whoever signs in next: the tap that asks for a sign-out forgets it
    // (AppBootstrapViewModel.logout), before the wait on the server. The
    // sign-out itself, after that wait, would forget late and take what the
    // next person typed on the sign-in screen meanwhile.
    @Test
    fun `a sign-out leaves the server or handle a network sign-in began with to the tap that asked for it`() {
        NetworkStore.set(context, origin(), "mastodon", "next.example")
        assertNotNull(runBlocking { session.signOut("first") })
        assertEquals("THE POINT: what the next person typed stays", "next.example", NetworkStore.get(context, origin(), "mastodon"))
    }

    // As the web keeps them through a logout the session forced: the user
    // signs in again on their own phone, and is offered what they began with.
    @Test
    fun `a session the server ended keeps the server or handle a network sign-in began with`() {
        NetworkStore.set(context, origin(), "bluesky", "alice.bsky.social")
        assertTrue(runBlocking { session.clearIfHeld("first") })
        assertEquals("THE POINT: a 401 is no sign-out by the user", "alice.bsky.social", NetworkStore.get(context, origin(), "bluesky"))
        assertNull("the session itself goes all the same", runBlocking { session.occupant().session })
    }

    // A 401 to another request while the user's sign-out waited on the
    // server cleared the session first; the next person then began a network
    // sign-in on the screen the sign-out left up.
    @Test
    fun `a sign-out that finds its session gone leaves the server or handle the next person typed`() {
        assertTrue(runBlocking { session.clearIfHeld("first") })
        NetworkStore.set(context, origin(), "mastodon", "next.example")
        assertNull("nothing left to sign out", runBlocking { session.signOut("first") })
        assertEquals("THE POINT", "next.example", NetworkStore.get(context, origin(), "mastodon"))
    }

    @Test
    fun `a sign-out whose session another has taken the place of keeps the server or handle`() {
        runBlocking { session.saveSession("s2", "bob", origin()) }
        NetworkStore.set(context, origin(), "mastodon", "mastodon.example")
        assertNull(runBlocking { session.signOut("first") })
        assertEquals("CONTROL: the next account's", "mastodon.example", NetworkStore.get(context, origin(), "mastodon"))
    }

    @Test
    fun `an account taken off the phone forgets the server or handle a network sign-in began with`() {
        runBlocking {
            session.saveSession("s2", "alice", origin())
            session.setBoundAccount("alice")
        }
        NetworkStore.set(context, origin(), "mastodon", "mastodon.example")
        assertTrue(runBlocking { session.clearIfBound("alice") })
        assertEquals("THE POINT", "", NetworkStore.get(context, origin(), "mastodon"))
    }

    @Test
    fun `another server keeps the server or handle a network sign-in began with`() {
        NetworkStore.set(context, origin(), "mastodon", "mastodon.example")
        val here = origin()
        runBlocking { session.setServerUrl("https://elsewhere.example") }
        assertEquals("CONTROL: a change of server signs nobody out", "mastodon.example", NetworkStore.get(context, here, "mastodon"))
    }

    @Test
    fun `another server forgets the items the apps last had open`() {
        LastViewedStore.set(context, "wikis", "wiki1")
        runBlocking { session.setServerUrl(server.url("/").toString()) }
        assertEquals("the same server keeps them", "wiki1", LastViewedStore.get(context, "wikis"))
        runBlocking { session.setServerUrl("https://elsewhere.example") }
        assertNull(LastViewedStore.get(context, "wikis"))
    }

    // The image loader files what it fetches with the session's credential
    // under this: it must name the account whose session is kept, as soon as
    // that session is.
    @Test
    fun `the account is held in memory as the session naming it is kept`() {
        val still = SessionManager(context)
        runBlocking { still.saveSession("s1", "alice", origin()) }
        assertEquals(account("alice"), still.account.value)
        runBlocking { still.saveSession("s2", origin = origin()) }
        assertNull("a session whose account is not yet known names none", still.account.value)
        runBlocking { still.bindSession("s2", "bob") }
        assertEquals(account("bob"), still.account.value)
        runBlocking { still.bindSession("s1", "carol") }
        assertEquals("a session no longer kept binds nothing", account("bob"), still.account.value)
        assertEquals("read again as the app starts", account("bob"), SessionManager(context).account.value)
        runBlocking { still.setServerUrl("https://elsewhere.example") }
        assertNull(still.account.value)
        runBlocking { still.saveSession("s3", "dave", "https://elsewhere.example") }
        assertEquals("named with the server it signs in to", "dave https://elsewhere.example", still.account.value)
        runBlocking { still.signOut(still.occupant().session) }
        assertNull(still.account.value)
    }

    // A server the user also holds an account on can answer the identity read
    // with another account's identity: what it serves is then filed apart
    // from what that account's own server serves.
    @Test
    fun `the same identity on another server is another account`() {
        val still = SessionManager(context)
        runBlocking { still.saveSession("s1", "alice", origin()) }
        val honest = still.account.value
        runBlocking {
            still.setServerUrl("https://elsewhere.example")
            still.saveSession("s2", "alice", "https://elsewhere.example")
        }
        assertNotNull(still.account.value)
        assertNotEquals("THE POINT", honest, still.account.value)
    }
}
