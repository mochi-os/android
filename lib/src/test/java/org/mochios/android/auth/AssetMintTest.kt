// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.ApiException
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/**
 * The asset token a mint answers beside the app's own: kept in memory, used
 * while it has life left and was minted for the session held, and minted
 * again otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssetMintTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var session: SessionManager
    private lateinit var auth: AuthRepository

    private fun origin() = server.url("/").toString()

    /** A JWT whose `exp` is [seconds] from now; [mark] tells two apart. */
    private fun jwt(seconds: Long, mark: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val payload = """{"exp": ${System.currentTimeMillis() / 1000 + seconds}, "mark": "$mark"}"""
        return encoder.encodeToString("{}".toByteArray()) + "." + encoder.encodeToString(payload.toByteArray()) + ".sig"
    }

    private fun minted(asset: String?) {
        val body = if (asset == null) """{"token": "${jwt(365L * 86400, "app")}"}""" else """{"token": "${jwt(365L * 86400, "app")}", "asset": "$asset"}"""
        server.enqueue(MockResponse().setBody(body))
    }

    @Before
    fun begin() {
        FakeKeystore.install()
        server = MockWebServer().apply { start() }
        session = SessionManager(context)
        runBlocking {
            session.signOut(session.occupant().session)
            session.setServerUrl(server.url("/").toString())
            session.saveSession("s1", origin = origin())
        }
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        auth = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
    }

    @After
    fun end() = server.shutdown()

    @Test
    fun `an asset token is minted once and then held`() {
        val asset = jwt(30 * 60, "first")
        minted(asset)
        assertEquals(asset, runBlocking { auth.asset("feeds") })
        assertEquals(asset, runBlocking { auth.asset("feeds") })
        assertEquals(1, server.requestCount)
        assertEquals("""{"app":"feeds"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun `the app token's mint holds its asset token too`() {
        val asset = jwt(30 * 60, "first")
        minted(asset)
        runBlocking { auth.fetchToken("feeds", fresh = true) }
        assertEquals(asset, runBlocking { auth.asset("feeds") })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `one near its end is minted again`() {
        minted(jwt(60, "ending"))
        val fresh = jwt(30 * 60, "fresh")
        minted(fresh)
        runBlocking { auth.asset("feeds") }
        assertEquals(fresh, runBlocking { auth.asset("feeds") })
    }

    /** A JWT issued [issued] seconds from now on the server's clock, to end [lasts] seconds later. */
    private fun skewed(issued: Long, lasts: Long, mark: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val now = System.currentTimeMillis() / 1000
        val payload = """{"exp": ${now + issued + lasts}, "iat": ${now + issued}, "mark": "$mark"}"""
        return encoder.encodeToString("{}".toByteArray()) + "." + encoder.encodeToString(payload.toByteArray()) + ".sig"
    }

    // The server's clock is 50 minutes behind the phone's: its `exp` is 20
    // minutes past on the phone's clock, which read the token as ended on
    // arrival and minted again for every image.
    @Test
    fun `a token is held for its own life whatever the phone's clock reads`() {
        val behind = skewed(-50 * 60, 30 * 60, "behind")
        minted(behind)
        assertEquals("THE POINT", behind, runBlocking { auth.asset("feeds") })
        assertEquals(behind, runBlocking { auth.asset("feeds") })
        assertEquals("asked once", 1, server.requestCount)
    }

    @Test
    fun `a refused token is minted again, and a refusal of one held before is not`() {
        val first = jwt(30 * 60, "first")
        val second = jwt(30 * 60, "second")
        minted(first)
        minted(second)
        assertEquals(first, runBlocking { auth.asset("feeds") })
        auth.refused("feeds", first)
        assertEquals("THE POINT: minted again", second, runBlocking { auth.asset("feeds") })
        auth.refused("feeds", first)
        assertEquals("the one held since stays", second, runBlocking { auth.asset("feeds") })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `one minted for another session is minted again`() {
        minted(jwt(30 * 60, "first"))
        val second = jwt(30 * 60, "second")
        minted(second)
        runBlocking { auth.asset("feeds") }
        runBlocking { session.saveSession("s2", origin = origin()) }
        assertEquals(second, runBlocking { auth.asset("feeds") })
    }

    @Test
    fun `no asset token from a server that issues none, nor from a failed mint`() {
        minted(null)
        assertNull(runBlocking { auth.asset("feeds") })
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error": "x"}"""))
        assertNull(runBlocking { auth.asset("forums") })
    }

    /** Every owned image asks: were the answer not held, each would wait on a mint of its own. */
    @Test
    fun `a server's answer of none is held like a token`() {
        minted(null)
        minted(null)
        assertNull(runBlocking { auth.asset("feeds") })
        assertNull(runBlocking { auth.asset("feeds") })
        assertEquals("THE POINT: asked once", 1, server.requestCount)
    }

    /**
     * Answers each mint with a fresh token marked [mark]; the first replaces
     * the session as it is answered, and with [back] puts the one it replaced
     * back again, as switching to another account and back does.
     */
    private fun switching(mark: String, back: Boolean = false) {
        var first = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (first) runBlocking {
                    session.saveSession("s2", origin = origin())
                    if (back) session.saveSession("s1", origin = origin())
                }
                first = false
                return MockResponse().setBody("""{"token": "${jwt(365L * 86400, mark)}", "asset": "${jwt(30 * 60, mark)}"}""")
            }
        }
    }

    // The mint went out as another account's session replaced the one it was
    // asked for: the token it brings may be either account's.
    @Test
    fun `an asset token minted as the session was replaced is kept for neither`() {
        switching("minted")
        assertNull("THE POINT: not given to the load that asked", runBlocking { auth.asset("feeds") })
        runBlocking { session.saveSession("s1", origin = origin()) }
        assertNotNull(runBlocking { auth.asset("feeds") })
        assertEquals("nor held for the session it was asked for", 2, server.requestCount)
    }

    // Push registration, the websocket and the preferences use the token a
    // fetch hands back as it is: handed back, it does the other account's work.
    @Test
    fun `an app token minted as the session was replaced is neither kept nor handed back`() {
        switching("minted")
        val fetched = runBlocking { auth.fetchToken("feeds", fresh = true) }
        assertTrue("THE POINT: not handed back", fetched.exceptionOrNull() is AuthRepository.Replaced)
        assertNull("THE POINT", runBlocking { session.getToken("feeds") })
        runBlocking { session.saveSession("s1", origin = origin()) }
        runBlocking { auth.asset("feeds") }
        assertEquals("nor its asset token", 2, server.requestCount)
    }

    // Switched to another account and back as the mint was answered: the
    // session reads as the one it was asked under, and the token may be the
    // other account's, which across servers would go to this one's server.
    @Test
    fun `an asset token minted as another session came and went is kept for neither`() {
        switching("minted", back = true)
        assertNull("THE POINT: not given to the load that asked", runBlocking { auth.asset("feeds") })
        assertNotNull(runBlocking { auth.asset("feeds") })
        assertEquals("nor held for the session it was asked for", 2, server.requestCount)
    }

    @Test
    fun `an app token minted as another session came and went is neither kept nor handed back`() {
        switching("minted", back = true)
        val fetched = runBlocking { auth.fetchToken("feeds", fresh = true) }
        assertTrue("THE POINT: not handed back", fetched.exceptionOrNull() is AuthRepository.Replaced)
        assertNull("THE POINT", runBlocking { session.getToken("feeds") })
    }

    // The identity read is answered from the last for the same session: one
    // read as another account came and went may be that account's.
    @Test
    fun `an identity read as another session came and went is not held`() {
        var first = true
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (first) runBlocking {
                    session.saveSession("s2", origin = origin())
                    session.saveSession("s1", origin = origin())
                }
                first = false
                return MockResponse().setBody("""{"user": {"email": "", "status": "active"}, "identity": {"id": "A", "name": "A", "fingerprint": "fp"}}""")
            }
        }
        runBlocking { auth.getIdentityInfo() }
        runBlocking { auth.getIdentityInfo() }
        assertEquals("THE POINT: asked again", 2, server.requestCount)
        runBlocking { auth.getIdentityInfo() }
        assertEquals("then held", 2, server.requestCount)
    }

    /**
     * Runs [change] on a dispatcher that runs what is dispatched to it only
     * when asked, until [landed] says its edit of the store has been written:
     * what follows the write, the generation moving on among it, is queued
     * only once the write has landed, and is left queued. Returns what lets
     * the rest run.
     */
    private fun midway(change: suspend () -> Unit, landed: () -> Boolean): () -> Unit {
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
        return {
            val finish = System.currentTimeMillis() + 15_000
            while (!job.isCompleted) {
                check(System.currentTimeMillis() < finish) { "the change never finished" }
                queue.poll()?.run() ?: Thread.sleep(1)
            }
        }
    }

    /** The session the store hands out now. */
    private fun stored(): String? = runBlocking { session.currentToken.first() }

    /**
     * An [AuthRepository] whose requests carry the session the store hands
     * out as they are sent, after [sending] has run.
     */
    private fun sent(sending: () -> Unit): AuthRepository {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                sending()
                chain.proceed(chain.request())
            }
            .cookieJar(session.cookieJar)
            .build()
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        return AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
    }

    /** Puts [change] [midway] as the first request is sent; [rest] lets it finish. */
    private class Racing(private val change: () -> () -> Unit) {
        private val held = AtomicReference<() -> Unit>()

        fun sending() {
            if (held.get() == null) held.set(change())
        }

        fun rest() {
            held.get()?.invoke()
        }
    }

    private fun replacing() = Racing { midway({ session.saveSession("s2", origin = origin()) }) { stored() == "s2" } }

    private fun moving() = Racing { midway({ session.setServerUrl("https://elsewhere.example") }) { stored() == null } }

    // The session replaced as an image load's mint went out: written, the
    // next session is sent before the generation moves on, and the token
    // answered is that session's account's.
    @Test
    fun `an asset token asked for as the next session is written is not handed to a load under the last`() {
        val race = replacing()
        val auth = sent(race::sending)
        minted(jwt(30 * 60, "next"))
        try {
            assertNull("THE POINT", runBlocking { auth.asset("feeds") })
            assertEquals("sent with the next session", "session=s2", server.takeRequest().getHeader("Cookie"))
        } finally {
            race.rest()
        }
    }

    @Test
    fun `an app token asked for as the next session is written is not kept`() {
        val race = replacing()
        val auth = sent(race::sending)
        minted(jwt(30 * 60, "next"))
        try {
            val fetched = runBlocking { auth.fetchToken("feeds", fresh = true) }
            assertTrue("THE POINT: not handed back", fetched.exceptionOrNull() is AuthRepository.Replaced)
            assertNull("THE POINT: nor kept", runBlocking { session.getToken("feeds") })
        } finally {
            race.rest()
        }
    }

    @Test
    fun `an app token asked for as another server is written is not kept`() {
        val race = moving()
        val auth = sent(race::sending)
        minted(jwt(30 * 60, "next"))
        try {
            val fetched = runBlocking { auth.fetchToken("feeds", fresh = true) }
            assertTrue("THE POINT: not handed back", fetched.exceptionOrNull() is AuthRepository.Replaced)
            assertNull("THE POINT: nor kept", runBlocking { session.getToken("feeds") })
        } finally {
            race.rest()
        }
    }

    // Held by its generation alone, what was minted under the last session
    // went to a load under the next one read before the generation moved on.
    @Test
    fun `a load under the next session, before the generation moves, is not handed the last session's asset token`() {
        val last = jwt(30 * 60, "last")
        val next = jwt(30 * 60, "next")
        minted(last)
        minted(next)
        assertEquals(last, runBlocking { auth.asset("feeds") })
        val rest = midway({ session.saveSession("s2", origin = origin()) }) { stored() == "s2" }
        try {
            assertEquals("THE POINT: its own", next, runBlocking { auth.asset("feeds") })
        } finally {
            rest()
        }
    }

    @Test
    fun `an identity read under the last session is not given to a read under the next before the generation moves`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"user": {"email": "", "status": "active"}, "identity": {"id": "A", "name": "A", "fingerprint": "fp"}}""")
        }
        runBlocking { auth.getIdentityInfo() }
        val rest = midway({ session.saveSession("s2", origin = origin()) }) { stored() == "s2" }
        try {
            runBlocking { auth.getIdentityInfo() }
            assertEquals("THE POINT: asked again", 2, server.requestCount)
        } finally {
            rest()
        }
    }

    @Test
    fun `no asset token without a session`() {
        runBlocking { session.signOut(session.occupant().session) }
        assertNull(runBlocking { auth.asset("feeds") })
        assertEquals(0, server.requestCount)
    }

    // Handed back as a failure, a mint whose caller was cancelled read as a
    // server not reached, and the caller went on as though it had not been
    // cancelled: a start to its cached token and a retry, push to the
    // transport it last held.
    @Test
    fun `a mint whose caller is cancelled ends in the cancellation, not in a failure handed back`() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                return MockResponse().setBody("""{"token": "${jwt(365L * 86400, "app")}"}""")
            }
        }
        try {
            val handed = AtomicReference<Result<String>>()
            val minting = CoroutineScope(Dispatchers.IO).launch { handed.set(auth.fetchToken("feeds", fresh = true)) }
            check(asked.await(5, TimeUnit.SECONDS)) { "the mint was never asked" }
            runBlocking { withTimeout(5_000) { minting.cancelAndJoin() } }
            assertNull("THE POINT: nothing handed back", handed.get())
        } finally {
            answer.countDown()
        }
    }

    /** How [mint] ended: a token, a failure handed back by its kind, or thrown. */
    private fun ended(mint: suspend () -> Result<String>): String =
        try {
            when (runBlocking { mint() }.exceptionOrNull()) {
                null -> "a token"
                is ApiException -> "a refusal handed back"
                is IOException -> "a server not reached handed back"
                else -> "another failure handed back"
            }
        } catch (_: Exception) {
            "thrown"
        }

    // CONTROL: a mint that fails otherwise is handed back as a failure, as
    // its callers go on without the token.
    @Test
    fun `a mint that fails is handed back as a failure`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error": "x"}"""))
        val closed = MockWebServer().apply { start() }
        val nowhere = closed.url("/")
        closed.shutdown()
        val retrofit = Retrofit.Builder()
            .baseUrl(nowhere)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
        val unreached = AuthRepository(retrofit.create(AuthApi::class.java), retrofit.create(TokenApi::class.java), session)
        assertEquals(
            listOf("a refusal handed back", "a server not reached handed back"),
            listOf(ended { auth.fetchToken("feeds", fresh = true) }, ended { unreached.fetchToken("feeds", fresh = true) }),
        )
    }
}
