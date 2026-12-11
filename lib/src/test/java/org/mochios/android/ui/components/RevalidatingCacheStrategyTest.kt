// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import coil3.ImageLoader
import coil3.Uri
import coil3.disk.DiskCache
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.network.NetworkFetcher
import coil3.network.okhttp.asNetworkClient
import coil3.request.CachePolicy
import coil3.request.Options
import coil3.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.ForwardingSource
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.RevalidatingCacheStrategy.Reading
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The image loader's network fetch, with its disk cache, as the app builds it:
 * an avatar keeps its address when its owner changes it, so the held copy is
 * served only for the lifetime the server gave it and then asked after again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RevalidatingCacheStrategyTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var loader: ImageLoader
    @Volatile private var offset = 0L

    /** Run as the server answers each request. */
    @Volatile private var answering: () -> Unit = {}
    private val answers = java.util.Collections.synchronizedList(mutableListOf<MockResponse>())
    private val seen = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Requests that reached the server still carrying the strategy's mark. */
    private val leaked = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Requests handed to the client, whether or not they reached the server. */
    private val calls = AtomicInteger()

    @Before
    fun begin() {
        server = MockWebServer()
        // Answers in the order enqueued, and records every request, so one the
        // cache should have answered shows as a failure rather than a wait: a
        // refusal, which a failing server's stand-in does not cover.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += "${request.path} ${request.getHeader("If-None-Match") ?: "-"}"
                if (request.getHeader(REVALIDATION) != null) leaked += request.path.orEmpty()
                answering()
                return answers.removeFirstOrNull() ?: MockResponse().setResponseCode(410)
            }
        }
        server.start()
        val directory = File(context.cacheDir, "revalidate-test").also { it.deleteRecursively() }
        loader = ImageLoader.Builder(context)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(1L shl 24).build() }
            .build()
    }

    @After
    fun end() {
        server.shutdown()
        assertTrue("the mark never leaves the phone", leaked.isEmpty())
    }

    // As the app builds it. No second try on a dropped connection, so one
    // answer meets one request.
    private val factory by lazy {
        imageFetcher(now = { System.currentTimeMillis() + offset }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor { chain -> calls.incrementAndGet(); chain.proceed(chain.request()) }
                .build()
        }
    }

    /** The clock [frozen] reads, which moves only when a test moves it. */
    @Volatile private var clock = 0L

    /**
     * A fetcher on [clock], its answers stamped on it too, a failing server's
     * stand-ins among them: however long a load takes, no time passes.
     */
    private val frozen by lazy {
        imageFetcher(now = { clock }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder().sentRequestAtMillis(clock).receivedResponseAtMillis(clock).build()
                }
                .build()
        }
    }

    /** An own avatar's disk cache key: filed under the account that fetched it, not its address. */
    private val owned = "Mochi-Owned alice /people/p/-/avatar"

    /**
     * [block] off the main thread, which Coil refuses a network fetch on, and
     * failed rather than left waiting: loads that wait on each other for good
     * are a defect to report, not a run to hang.
     */
    private fun <T> bounded(block: suspend CoroutineScope.() -> T): T =
        runBlocking(Dispatchers.IO) { withTimeout(BOUND) { block() } }

    // Coil refuses a network fetch on the main thread, which the test's is.
    private fun fetch(path: String, online: Boolean = true, held: Boolean = false, key: String? = null): String =
        bounded { load(path, online, if (held) Reading() else null, key = key) }

    private suspend fun load(
        path: String,
        online: Boolean = true,
        reading: Reading? = null,
        through: Fetcher.Factory<Uri> = factory,
        key: String? = null,
    ): String =
        // Closed as a decoder closes it: an open source may hold its cache
        // entry, which the next answer could not then be written over.
        open(path, online, reading, through, key).source.use { it.source().readUtf8() }

    /** What a load of [path], filed under [key] or else its address, finds, not yet decoded. */
    private suspend fun open(
        path: String,
        online: Boolean = true,
        reading: Reading? = null,
        through: Fetcher.Factory<Uri> = factory,
        key: String? = null,
    ): SourceFetchResult {
        // Offline the loader may not use the network, and asks for the held
        // copy alone; so does a load drawing the held copy before the server
        // is asked, whose fetch runs as the image loader runs it, in its
        // reading.
        val network = if (reading != null || !online) CachePolicy.DISABLED else CachePolicy.ENABLED
        val options = Options(context, diskCacheKey = key, networkCachePolicy = network)
        val fetcher = through.create(server.url(path).toString().toUri(), options, loader)!!
        return withContext(reading ?: EmptyCoroutineContext) { fetcher.fetch() } as SourceFetchResult
    }

    private fun answer(body: String, etag: String, control: String? = "private, max-age=300") =
        MockResponse().setBody(body).addHeader("ETag", etag).apply {
            if (control != null) addHeader("Cache-Control", control)
        }

    @Test
    fun `a held image is served within its lifetime and asked after once it passes`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        assertEquals(listOf("/people/p/-/avatar -"), seen.toList())

        // Each answer is stamped with the real time it came; the offset is how
        // long after the last one each fetch happens.
        offset = 100_000
        assertEquals("first", fetch("/people/p/-/avatar"))
        assertEquals("within max-age nothing is asked", 1, seen.size)

        offset = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("a 304 keeps the held bytes", "first", fetch("/people/p/-/avatar"))
        assertEquals("/people/p/-/avatar \"a\"", seen.last())
        assertEquals(2, seen.size)

        offset = 400_000
        answers += answer("second", "\"b\"")
        assertEquals("a changed image replaces the held one", "second", fetch("/people/p/-/avatar"))
        assertEquals(3, seen.size)

        offset = 100_000
        assertEquals("second", fetch("/people/p/-/avatar"))
        assertEquals(3, seen.size)
    }

    // A friend's server that is offline answers its avatar 502 through ours.
    @Test
    fun `a server that fails the asking leaves the held image shown`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        answers += MockResponse().setResponseCode(502)
        assertEquals("a failing server keeps the held image", "first", fetch("/people/p/-/avatar"))
        assertEquals("/people/p/-/avatar \"a\"", seen.last())

        answers += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        assertEquals("no answer keeps the held image", "first", fetch("/people/p/-/avatar"))
        assertEquals(3, seen.size)
    }

    // A wiki thread's comments by one author share one avatar address. Loads
    // asking together each held the cached copy open, so none could store the
    // answer, and the loader asked again with no validator, which the failing
    // server refused: the placeholder showed after all.
    @Test
    fun `loads of one stale image at once ask once and all show the held copy`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        // The clock stands still once the server answers: the held copy's new
        // lifetime starts then, and the loads waiting on the first find it fresh.
        answering = { offset = 0 }
        repeat(3) { answers += MockResponse().setResponseCode(502).setHeadersDelay(500, TimeUnit.MILLISECONDS) }
        val shown = bounded { List(3) { async { load("/people/p/-/avatar") } }.awaitAll() }
        assertEquals(listOf("first", "first", "first"), shown)
        assertEquals("asked once for all of them", 2, seen.size)
    }

    // The person removed their avatar, or it is no longer the user's to see.
    @Test
    fun `a refused image is not drawn again until the server serves it`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(runCatching { fetch("/people/p/-/avatar") }.isFailure)
        assertEquals(2, seen.size)

        offset = 0
        assertTrue("not drawn before the server is asked", runCatching { fetch("/people/p/-/avatar", held = true) }.isFailure)
        assertTrue("nor offline", runCatching { fetch("/people/p/-/avatar", online = false) }.isFailure)
        assertEquals("neither asks", 2, seen.size)

        // Never current, however the clock has moved since it was held.
        offset = -400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(runCatching { fetch("/people/p/-/avatar") }.isFailure)
        assertEquals(3, seen.size)
        // Past the moment in which the loads waiting on the refusal take it.
        offset = 2 * RevalidatingCacheStrategy.MOMENT

        // Asked afresh, without the validator, every time: a failing server's
        // stand-in 304 would have made the refused copy current again.
        answers += MockResponse().setResponseCode(502)
        assertTrue(runCatching { fetch("/people/p/-/avatar") }.isFailure)
        assertEquals("/people/p/-/avatar -", seen.last())
        assertTrue(runCatching { fetch("/people/p/-/avatar", held = true) }.isFailure)

        answers += answer("again", "\"b\"")
        assertEquals("an image served again is drawn", "again", fetch("/people/p/-/avatar"))
        assertEquals("/people/p/-/avatar -", seen.last())
        assertEquals("again", fetch("/people/p/-/avatar", held = true))
    }

    // A rate limit, a timeout or a lapsed credential says nothing of the
    // image: a screen of avatars past their lifetime asks for all at once.
    @Test
    fun `a failure that is no refusal leaves the held image shown`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        for (code in listOf(429, 401, 408, 400)) {
            offset = 400_000
            answers += MockResponse().setResponseCode(code)
            assertEquals("THE POINT: $code keeps the held image", "first", fetch("/people/p/-/avatar"))
            assertEquals("/people/p/-/avatar \"a\"", seen.last())
        }
        assertEquals("first", fetch("/people/p/-/avatar", held = true))

        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        assertEquals("asked with the validator", "/people/p/-/avatar \"a\"", seen.last())
    }

    @Test
    fun `offline a stale image is served from the cache`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        offset = 400_000
        assertEquals("first", fetch("/people/p/-/avatar", held = true))
        assertTrue(RevalidatingCacheStrategy.overdue(address("/people/p/-/avatar")))
        assertEquals("first", fetch("/people/p/-/avatar", online = false))
        assertEquals(1, seen.size)
        assertFalse("offline the copy served is the current one", RevalidatingCacheStrategy.overdue(address("/people/p/-/avatar")))
    }

    // The first screen of a cold start: the held avatar is drawn while the
    // server is asked whether it stands.
    @Test
    fun `a held load draws a stale copy at once and notes it overdue until the server answers`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        val key = address("/people/p/-/avatar")
        assertFalse(RevalidatingCacheStrategy.overdue(key))

        offset = 100_000
        assertEquals("first", fetch("/people/p/-/avatar", held = true))
        assertFalse("within its lifetime the copy is current", RevalidatingCacheStrategy.overdue(key))

        offset = 400_000
        assertEquals("first", fetch("/people/p/-/avatar", held = true))
        assertEquals("drawn without asking", 1, seen.size)
        assertTrue(RevalidatingCacheStrategy.overdue(key))

        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        assertEquals("/people/p/-/avatar \"a\"", seen.last())
        offset = 0
        assertFalse("the server's answer makes it current", RevalidatingCacheStrategy.overdue(key))

        offset = 400_000
        assertEquals("first", fetch("/people/p/-/avatar", held = true))
        answers += answer("second", "\"b\"")
        assertEquals("second", fetch("/people/p/-/avatar"))
        offset = 0
        assertFalse("a new image is current too", RevalidatingCacheStrategy.overdue(key))
    }

    @Test
    fun `a held load with nothing held fails without asking`() {
        assertTrue(runCatching { fetch("/people/p/-/avatar", held = true) }.isFailure)
        assertEquals(0, seen.size)
        assertEquals("nor waits for the client, which has no copy to give", 0, calls.get())
    }

    @Test
    fun `a held load notes on itself whether its copy had outlived its lifetime`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 100_000
        val current = Reading()
        assertEquals("first", bounded { load("/people/p/-/avatar", reading = current) })
        assertFalse(current.stale)

        offset = 400_000
        val stale = Reading()
        assertEquals("first", bounded { load("/people/p/-/avatar", reading = stale) })
        assertTrue(stale.stale)
    }

    // An avatar served without an ETag, as a peer's is when the peer names no
    // version of it: its server is asked after it with nothing to compare.
    @Test
    fun `a copy without validators is shown when its server fails the asking`() {
        answers += MockResponse().setBody("first").addHeader("Cache-Control", "private, max-age=300")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        answers += MockResponse().setResponseCode(502)
        assertEquals("a failing server keeps the held image", "first", fetch("/people/p/-/avatar"))
        assertEquals("/people/p/-/avatar -", seen.last())
        answers += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        assertEquals("no answer keeps the held image", "first", fetch("/people/p/-/avatar"))
        assertEquals(3, seen.size)

        answers += MockResponse().setBody("second").addHeader("Cache-Control", "private, max-age=300")
        offset = 800_000
        assertEquals("second", fetch("/people/p/-/avatar"))
    }

    // A profile's large avatar, opened from a list whose small one is being
    // asked after: the profile draws the held copy at once.
    @Test
    fun `a held load does not wait for a load asking the server`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        val drawn = CountDownLatch(1)
        val waited = AtomicBoolean(false)
        answering = { waited.set(!drawn.await(WAIT, TimeUnit.MILLISECONDS)) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        bounded {
            val asking = async { load("/people/p/-/avatar") }
            withTimeout(WAIT) { while (seen.size < 2) delay(10) }
            assertEquals("first", load("/people/p/-/avatar", reading = Reading()))
            drawn.countDown()
            assertEquals("first", asking.await())
        }
        assertFalse("THE POINT: drawn while the server was still being asked", waited.get())
    }

    // An entry whose description was cut short, as a power cut can leave one.
    @Test
    fun `an entry that cannot be read is replaced by the next answer`() {
        val key = address("/people/p/-/avatar")
        val cache = loader.diskCache!!
        val editor = cache.openEditor(key)!!
        cache.fileSystem.write(editor.metadata) { writeUtf8("200\n") }
        cache.fileSystem.write(editor.data) { writeUtf8("old") }
        editor.commit()

        assertTrue(runCatching { fetch("/people/p/-/avatar", held = true) }.isFailure)
        answers += answer("fresh", "\"f\"")
        assertEquals("fresh", fetch("/people/p/-/avatar"))
        assertEquals("THE POINT: the answer was stored", "fresh", fetch("/people/p/-/avatar", held = true))
        assertNotNull(cache.openSnapshot(key)?.also { it.close() })
    }

    private fun address(path: String): String = server.url(path).toString()

    // The entry's description is cut short and the server then fails: the
    // entry must still take the answer after.
    @Test
    fun `an entry that cannot be read takes a failing answer and then stores the next`() {
        val key = address("/people/p/-/avatar")
        val cache = loader.diskCache!!
        val editor = cache.openEditor(key)!!
        cache.fileSystem.write(editor.metadata) { writeUtf8("200\n") }
        cache.fileSystem.write(editor.data) { writeUtf8("old") }
        editor.commit()

        answers += MockResponse().setResponseCode(500)
        assertTrue(runCatching { fetch("/people/p/-/avatar") }.isFailure)
        assertTrue("a failure is never drawn", runCatching { fetch("/people/p/-/avatar", held = true) }.isFailure)
        answers += answer("fresh", "\"f\"")
        assertEquals("fresh", fetch("/people/p/-/avatar"))
        assertEquals("THE POINT: the answer was stored", "fresh", fetch("/people/p/-/avatar", held = true))
    }

    // A profile's large avatar is drawn from disk while a list's small one
    // is asked after: the copy is held open until it is decoded.
    @Test
    fun `a held load's copy does not keep an answer from being stored`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        bounded {
            val held = open("/people/p/-/avatar", reading = Reading())
            answers += answer("second", "\"b\"")
            assertEquals("second", load("/people/p/-/avatar"))
            held.source.close()
        }
        offset = 0
        assertEquals("THE POINT: the answer was stored", "second", fetch("/people/p/-/avatar", held = true))
        assertEquals(2, seen.size)
    }

    // A list's avatar kept in memory, shown again later on another screen.
    @Test
    fun `a copy held in memory falls due once its lifetime passes`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        val key = address("/people/p/-/avatar")
        offset = 100_000
        assertFalse(RevalidatingCacheStrategy.overdue(key))
        offset = 400_000
        assertTrue("THE POINT: due without being read again", RevalidatingCacheStrategy.overdue(key))

        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        offset = 100_000
        assertFalse("the answer starts a new lifetime", RevalidatingCacheStrategy.overdue(key))
    }

    // A copy stored before the app's process began: written as the image
    // loader writes it, with nothing noted of when it falls due.
    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    @Test
    fun `a copy read from disk falls due once its lifetime passes`() {
        val plain = NetworkFetcher.Factory(networkClient = { OkHttpClient().asNetworkClient() })
        for (path in listOf("/people/held/-/avatar", "/people/asked/-/avatar")) {
            answers += answer("first", "\"a\"")
            bounded {
                (plain.create(server.url(path).toString().toUri(), Options(context), loader)!!.fetch() as SourceFetchResult).source.close()
            }
        }
        offset = 100_000
        assertEquals("first", fetch("/people/held/-/avatar", held = true))
        assertEquals("first", fetch("/people/asked/-/avatar"))
        assertEquals(2, seen.size)
        assertFalse(RevalidatingCacheStrategy.overdue(address("/people/held/-/avatar")))
        offset = 400_000
        assertTrue("THE POINT: a held load's copy", RevalidatingCacheStrategy.overdue(address("/people/held/-/avatar")))
        assertTrue("THE POINT: an asking load's", RevalidatingCacheStrategy.overdue(address("/people/asked/-/avatar")))
    }

    /**
     * A fetcher whose answers, a failing server's stand-ins among them, are
     * stamped on the test's clock, so one answered later starts a later
     * lifetime: stamped on the real clock, every answer comes milliseconds
     * after the first, and a lifetime counted from any of them reads the same.
     */
    private val stamped by lazy {
        imageFetcher(now = { System.currentTimeMillis() + offset }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addInterceptor { chain ->
                    chain.proceed(chain.request()).newBuilder().receivedResponseAtMillis(System.currentTimeMillis() + offset).build()
                }
                .build()
        }
    }

    @Test
    fun `an answer or a failing server's stand-in starts the copy's lifetime`() {
        val path = "/people/p/-/avatar"
        val key = address(path)
        fun asked() = bounded { load(path, through = stamped) }
        answers += answer("first", "\"a\"")
        assertEquals("first", asked())
        offset = 400_000
        assertTrue(RevalidatingCacheStrategy.overdue(key))
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", asked())
        assertEquals(2, seen.size)

        offset = 600_000
        assertFalse("THE POINT: the answer starts its lifetime", RevalidatingCacheStrategy.overdue(key))
        assertEquals("first", asked())
        assertEquals("THE POINT: for the copy on disk too", 2, seen.size)

        offset = 800_000
        assertTrue(RevalidatingCacheStrategy.overdue(key))
        answers += MockResponse().setResponseCode(502)
        assertEquals("first", asked())
        assertEquals(3, seen.size)
        offset = 1_000_000
        assertEquals("first", asked())
        assertEquals("THE POINT: a server that failed is asked again a lifetime after, not on every load", 3, seen.size)
        offset = 1_200_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", asked())
        assertEquals(4, seen.size)
    }

    // A server may change a copy's lifetime or validator in the 304 it answers.
    @Test
    fun `a 304's headers replace the held copy's`() {
        val path = "/people/renewed/-/avatar"
        fun asked() = bounded { load(path, through = frozen) }
        clock = 0
        answers += answer("first", "\"a\"")
        assertEquals("first", asked())

        clock = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"b\"").addHeader("Cache-Control", "private, max-age=3600")
        assertEquals("first", asked())
        assertEquals("$path \"a\"", seen.last())

        clock = 1_000_000
        assertEquals("first", asked())
        assertEquals("THE POINT: the copy on disk keeps the 304's lifetime", 2, seen.size)

        clock = 4_100_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"b\"")
        assertEquals("first", asked())
        assertEquals("THE POINT: and its validator", "$path \"b\"", seen.last())
    }

    // A copy held open as its server answers with a new image, so its entry
    // takes no answer: the image is decoded from the bytes as they came, and
    // the old bytes stay held, as old as they were.
    @Test
    fun `an answer the disk cannot take gives the copy held no new lifetime`() {
        val path = "/people/unstored/-/avatar"
        val key = address(path)
        fun asked() = bounded { load(path, through = frozen) }
        clock = 0
        answers += answer("first", "\"a\"")
        assertEquals("first", asked())
        val number = Load().apply { read(key) }.version!!.number

        clock = 400_000
        answers += answer("second", "\"b\"")
        val held = loader.diskCache!!.openSnapshot(key)!!
        val drawn = try {
            asked()
        } finally {
            held.close()
        }
        assertEquals("decoded from the bytes as they came", "second", drawn)
        assertTrue("THE POINT: the copy held is due still", RevalidatingCacheStrategy.overdue(key))
        assertEquals("and no answer is noted for it", number, Load().apply { read(key) }.version!!.number)
        assertEquals("the old bytes stay held", "first", bounded { load(path, reading = Reading(), through = frozen) })
    }

    // As above, the server saying the copy stands: the loader, finding
    // nothing stored, asks again for the whole image.
    @Test
    fun `a 304 the disk cannot take gives the copy held no new lifetime`() {
        val path = "/people/unstored-304/-/avatar"
        val key = address(path)
        fun asked() = bounded { load(path, through = frozen) }
        clock = 0
        answers += answer("first", "\"a\"")
        assertEquals("first", asked())

        clock = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += answer("second", "\"b\"")
        val held = loader.diskCache!!.openSnapshot(key)!!
        val drawn = try {
            asked()
        } finally {
            held.close()
        }
        assertEquals("the answer to the loader's asking again", "second", drawn)
        assertEquals("asked again without the copy's validator", listOf("$path -", "$path \"a\"", "$path -"), seen.toList())
        assertTrue("THE POINT: the copy held is due still", RevalidatingCacheStrategy.overdue(key))
    }

    /** [path]'s image held, as answered on the frozen clock at 0; the number of the answer noted for it. */
    private fun seeded(path: String): Long {
        clock = 0
        answers += answer("first", "\"a\"")
        assertEquals("first", bounded { load(path, through = frozen) })
        return Load().apply { read(address(path)) }.version!!.number
    }

    /**
     * A load of [path], its copy past its lifetime and held open as its
     * server says it stands, so the 304 is not stored, the loader's asking
     * again for the whole image answered with [again]: what it drew, or why
     * it failed.
     */
    private fun unstored(path: String, again: MockResponse): Result<String> {
        clock = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += again
        val held = loader.diskCache!!.openSnapshot(address(path))!!
        return try {
            runCatching { bounded { load(path, through = frozen) } }
        } finally {
            held.close()
        }
    }

    // As above, the server failing the asking again: the loader checks no
    // status of what it is answered then, and a friend's server that has
    // gone offline answers its avatar 502 through ours.
    @Test
    fun `a failing answer to the asking again after a 304 the disk cannot take draws the copy held`() {
        val failures = listOf(
            "/people/again-failed/-/avatar" to MockResponse().setResponseCode(502),
            "/people/again-dropped/-/avatar" to MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            "/people/again-page/-/avatar" to MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html"),
            "/people/again-empty/-/avatar" to answer("", "\"b\""),
        )
        for ((path, failure) in failures) {
            val key = address(path)
            val number = seeded(path)
            val drawn = unstored(path, failure)
            assertEquals("THE POINT: $path draws the copy held", "first", drawn.getOrNull())
            assertEquals("asked again without the copy's validator", listOf("$path -", "$path \"a\"", "$path -"), seen.takeLast(3))
            assertTrue("$path: the copy held is due still", RevalidatingCacheStrategy.overdue(key))
            assertEquals("$path: and no answer is noted for it", number, Load().apply { read(key) }.version!!.number)
        }
    }

    // The person removed their avatar as its copy was held open.
    @Test
    fun `a refusal of the asking again after a 304 the disk cannot take fails the load as one`() {
        val path = "/people/again-refused/-/avatar"
        val key = address(path)
        val number = seeded(path)
        val asked = unstored(path, MockResponse().setResponseCode(404))
        assertTrue("THE POINT: refused", RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
        assertTrue("noted, so no image read before it stands", Load().apply { read(key) }.version!!.number > number)
        // The refusal could not be stored over the copy held open: left a
        // 200, the copy was drawn once more by the next held load, before its
        // server was asked.
        assertTrue(
            "and the copy refused is held no longer",
            runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure,
        )
    }

    // As above, read by a held load while the copy is still held open, and
    // once a newer answer is stored.
    @Test
    fun `a copy refused as it is held open is drawn by no held load until a newer answer replaces it`() {
        val path = "/people/again-refused-open/-/avatar"
        val cache = loader.diskCache!!
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += MockResponse().setResponseCode(404)
        val held = cache.openSnapshot(address(path))!!
        try {
            assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
            assertTrue(
                "THE POINT: no held load draws it, though it is held open still",
                runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure,
            )
            assertEquals("whoever holds it open reads it still", "first", cache.fileSystem.read(held.data) { readUtf8() })
        } finally {
            held.close()
        }
        assertNull("its files go once it is let go of", cache.openSnapshot(address(path)))
        // Past the moment in which the loads waiting on the refusal take it.
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += answer("second", "\"b\"")
        assertEquals("second", bounded { load(path, through = frozen) })
        assertEquals("a newer answer is held as ever", "second", bounded { load(path, reading = Reading(), through = frozen) })
    }

    // As above, refused as it is asked after, where the loader writes a
    // refusal over the copy when the entry takes it: held open, the entry
    // took none, and the copy, left a 200, was drawn once more by the next
    // held load, before its server was asked.
    @Test
    fun `a copy refused on asking after it as it is held open is drawn by no held load until a newer answer replaces it`() {
        val path = "/people/refused-open/-/avatar"
        val cache = loader.diskCache!!
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(404)
        val held = cache.openSnapshot(address(path))!!
        try {
            assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
            assertEquals("asked after with the copy's validator", "$path \"a\"", seen.last())
            assertTrue(
                "THE POINT: no held load draws it, though it is held open still",
                runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure,
            )
            assertEquals("whoever holds it open reads it still", "first", cache.fileSystem.read(held.data) { readUtf8() })
        } finally {
            held.close()
        }
        assertNull("its files go once it is let go of", cache.openSnapshot(address(path)))
        // Past the moment in which the loads waiting on the refusal take it.
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += answer("second", "\"b\"")
        assertEquals("second", bounded { load(path, through = frozen) })
        assertEquals("a newer answer is held as ever", "second", bounded { load(path, reading = Reading(), through = frozen) })
    }

    // CONTROL: a refusal the entry takes is held over the copy, as ever, and
    // no held load draws the copy.
    @Test
    fun `a copy refused on asking after it is held as the refusal`() {
        val path = "/people/refused-stored/-/avatar"
        val cache = loader.diskCache!!
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
        assertNotNull("the refusal is held over the copy", cache.openSnapshot(address(path))?.also { it.close() })
        assertTrue("and no held load draws the copy", runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure)
    }

    /**
     * Loads of [path]'s copy past its lifetime, asking at once, as a
     * thread's comments by one author do: the first to ask is refused, and
     * the others, if they ask again, are answered [failure]. [open], the
     * copy is held open meanwhile, as by a view reading it, so the refusal
     * cannot be stored over it. What each load gave, and what was asked of
     * the server once the copy was held. The answers not asked for are let
     * go of, so the next request meets the next answer a test gives.
     */
    private fun waiting(path: String, open: Boolean = false, failure: () -> MockResponse): Pair<List<Result<String>>, List<String>> {
        seeded(path)
        val before = seen.size
        clock = 400_000
        answers += MockResponse().setResponseCode(403).setHeadersDelay(300, TimeUnit.MILLISECONDS)
        repeat(3) { answers += failure() }
        val holding = if (open) loader.diskCache!!.openSnapshot(address(path))!! else null
        val asked = try {
            bounded { List(4) { async { runCatching { load(path, through = frozen) } } }.awaitAll() }
        } finally {
            holding?.close()
        }
        answers.clear()
        return asked to seen.drop(before)
    }

    /** How a load ended: failed as a refusal, failed otherwise, or what it drew. */
    private fun ended(result: Result<String>): String = result.fold(
        onSuccess = { text -> "drew $text" },
        onFailure = { error -> if (RevalidatingCacheStrategy.refusal(error)) "refused" else "failed: $error" },
    )

    // The author made their avatar private as the thread opened: the loads
    // waiting on the first one's refusal each asked again, unvalidated, and
    // one whose server then failed failed as the failure, so its view drew
    // the copy refused.
    @Test
    fun `loads waiting on a refusal take it rather than each asking again when its server fails`() {
        val path = "/people/refused-failing/-/avatar"
        val (asked, requests) = waiting(path) { MockResponse().setResponseCode(502) }
        assertEquals(
            "THE POINT: asked once, each load failing as the refusal",
            listOf("$path \"a\"") to List(asked.size) { "refused" },
            requests to asked.map { result -> ended(result) },
        )
    }

    // As above, the connection dropping.
    @Test
    fun `loads waiting on a refusal take it rather than each asking again when the connection drops`() {
        val path = "/people/refused-dropped/-/avatar"
        val (asked, requests) = waiting(path) { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(
            "THE POINT: asked once, each load failing as the refusal",
            listOf("$path \"a\"") to List(asked.size) { "refused" },
            requests to asked.map { result -> ended(result) },
        )
    }

    // As above, a load asking after the refused copy a while after the
    // refusal: its server failing, the load failed as the failure.
    @Test
    fun `a refused copy asked after afresh fails as the refusal when its server fails`() {
        val path = "/people/refused-later/-/avatar"
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(403)
        assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
        for (code in listOf(429, 500, 502, 503)) {
            clock += 2 * RevalidatingCacheStrategy.MOMENT
            answers += MockResponse().setResponseCode(code)
            val asked = runCatching { bounded { load(path, through = frozen) } }
            assertEquals("asked afresh", "$path -", seen.last())
            assertEquals("THE POINT: $code fails the load as the refusal", "refused", ended(asked))
        }
        assertTrue("the refusal is held still", runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure)
        answers += answer("back", "\"b\"")
        assertEquals("and the entry takes the next answer", "back", bounded { load(path, through = frozen) })
    }

    /**
     * [path]'s copy refused as it is asked after, and then asked after afresh
     * a while later, answered [failure]: what that load gave.
     */
    private fun refusedThen(path: String, failure: MockResponse): Result<String> {
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(403)
        assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += failure
        val asked = runCatching { bounded { load(path, through = frozen) } }
        assertEquals("asked afresh", "$path -", seen.last())
        return asked
    }

    // As above, the connection dropping: the failure never reaches the
    // strategy, and the load failed as the failure, so its view drew the
    // copy refused.
    @Test
    fun `a refused copy asked after afresh fails as the refusal when the connection drops`() {
        val path = "/people/refused-later-dropped/-/avatar"
        val asked = refusedThen(path, MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals("THE POINT: the load fails as the refusal", "refused", ended(asked))
        assertTrue("the refusal is held still", runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure)
    }

    // As above, a network's portal answering with its sign-in page: stored
    // over the refusal, it failed to decode, a failure that says nothing of
    // the image, so its view drew the copy refused.
    @Test
    fun `a refused copy asked after afresh fails as the refusal when a web page answers`() {
        val path = "/people/refused-later-page/-/avatar"
        val asked = refusedThen(path, MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html"))
        assertEquals("THE POINT: the load fails as the refusal", "refused", ended(asked))
        assertTrue("the refusal is held still", runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure)
    }

    // The author made their avatar private as the thread opened, while one
    // view read its copy: the refusal could not be stored, and took the copy
    // from disk instead. The loads waiting on it, finding no copy, each asked
    // again, and one whose server then failed failed as the failure, so its
    // view drew the copy refused.
    @Test
    fun `loads waiting on a refusal that could not be stored take it rather than each asking again when its server fails`() {
        val path = "/people/refused-open-failing/-/avatar"
        val (asked, requests) = waiting(path, open = true) { MockResponse().setResponseCode(502) }
        assertEquals(
            "THE POINT: asked once, each load failing as the refusal",
            listOf("$path \"a\"") to List(asked.size) { "refused" },
            requests to asked.map { result -> ended(result) },
        )
        assertNull("the copy is held no longer", loader.diskCache!!.openSnapshot(address(path)))
    }

    // As above, the connection dropping.
    @Test
    fun `loads waiting on a refusal that could not be stored take it rather than each asking again when the connection drops`() {
        val path = "/people/refused-open-dropped/-/avatar"
        val (asked, requests) = waiting(path, open = true) { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(
            "THE POINT: asked once, each load failing as the refusal",
            listOf("$path \"a\"") to List(asked.size) { "refused" },
            requests to asked.map { result -> ended(result) },
        )
    }

    // As above, a load asking a while after the refusal that could not be
    // stored: with no copy held, its server failing or its connection
    // dropping failed it as the failure.
    @Test
    fun `a copy whose refusal could not be stored fails as the refusal when asked after later`() {
        val path = "/people/refused-open-later/-/avatar"
        waiting(path, open = true) { MockResponse().setResponseCode(502) }
        val failures = listOf(
            "a failing server" to MockResponse().setResponseCode(502),
            "a dropped connection" to MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
            "a web page" to MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html"),
        )
        for ((name, failure) in failures) {
            clock += 2 * RevalidatingCacheStrategy.MOMENT
            answers += failure
            val asked = runCatching { bounded { load(path, through = frozen) } }
            assertEquals("asked afresh", "$path -", seen.last())
            assertEquals("THE POINT: $name fails the load as the refusal", "refused", ended(asked))
        }
    }

    // As above, the disk failing as the copy is taken from it, as a cache
    // closed meanwhile throws: the copy stayed, held as an image, to be
    // drawn by the next held load, and asked after with its validator, so a
    // failing server's stand-in drew it as current.
    @Test
    fun `a refused copy the disk could not let go of is drawn by no load`() {
        val failing = AtomicBoolean(true)
        hooked(removing = { check(!failing.get()) { "The cache is closed" } })
        val path = "/people/refused-kept/-/avatar"
        waiting(path, open = true) { MockResponse().setResponseCode(502) }
        failing.set(false)
        assertNotNull("the copy is held still", loader.diskCache!!.openSnapshot(address(path))?.also { snapshot -> snapshot.close() })
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        assertTrue("THE POINT: no held load draws it", runCatching { bounded { load(path, reading = Reading(), through = frozen) } }.isFailure)
        // A server answering 304 to an asking that named no copy says
        // nothing of the copy either.
        for (code in listOf(502, 304)) {
            answers += MockResponse().setResponseCode(code)
            val asked = runCatching { bounded { load(path, through = frozen) } }
            assertEquals("asked afresh", "$path -", seen.last())
            assertEquals("THE POINT: $code fails the load as the refusal", "refused", ended(asked))
        }
    }

    // The person put back an avatar they had made private: once an image is
    // answered, the refusal no longer stands, and a failure says nothing of
    // the image, as before it.
    @Test
    fun `a refused copy served again is drawn, and its server failing then leaves it drawn`() {
        val path = "/people/refused-back/-/avatar"
        val key = address(path)
        waiting(path, open = true) { MockResponse().setResponseCode(502) }
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += answer("back", "\"b\"")
        assertEquals("THE POINT: drawn again", "back", bounded { load(path, through = frozen) })
        assertEquals("asked afresh", "$path -", seen.last())
        val failures = listOf(
            "a failing server" to MockResponse().setResponseCode(502),
            "a dropped connection" to MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST),
        )
        for ((name, failure) in failures) {
            clock += 400_000
            answers += failure
            assertEquals("THE POINT: $name leaves the image drawn", "back", bounded { load(path, through = frozen) })
            assertEquals("asked after with its validator", "$path \"b\"", seen.last())
        }
        // With no copy held for a failing server's stand-in to cover, the
        // load fails as its failure.
        loader.diskCache!!.remove(key)
        clock += 400_000
        answers += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        val asked = runCatching { bounded { load(path, through = frozen) } }
        assertTrue("THE POINT: failed, but not as the refusal", asked.isFailure && !RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
    }

    // A thread's avatars, one made private: the others, and the same image
    // filed under an own key, are each their own.
    @Test
    fun `a refusal stands for its own copy alone`() {
        val path = "/people/refused-alone/-/avatar"
        val other = "/people/refused-neighbour/-/avatar"
        val own = "Mochi-Owned alice $path"
        seeded(other)
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(403)
        assertTrue(RevalidatingCacheStrategy.refusal(runCatching { bounded { load(path, through = frozen) } }.exceptionOrNull()))
        // In the moment in which the loads waiting on the refusal take it.
        answers += MockResponse().setResponseCode(502)
        assertEquals("THE POINT: another copy's failing server leaves it drawn", "first", bounded { load(other, through = frozen) })
        assertEquals("asked after with its validator", "$other \"a\"", seen.last())
        loader.diskCache!!.remove(address(other))
        for ((name, key) in listOf(other to null, "$path under an own key" to own)) {
            answers += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            val target = if (key == null) other else path
            val asked = runCatching { bounded { load(target, through = frozen, key = key) } }
            assertEquals("$name is asked", "$target -", seen.last())
            assertTrue("THE POINT: $name fails, but not as the refusal", asked.isFailure && !RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
        }
    }

    @Test
    fun `only the refusals of the copies used most lately are kept`() {
        val refusal = Refusal(404, 0) { 0L }
        val now = RevalidatingCacheStrategy.generation
        RevalidatingCacheStrategy.refuse("refused-first", refusal, now)
        repeat(RevalidatingCacheStrategy.KEPT - 1) { index -> RevalidatingCacheStrategy.refuse("refused-$index", refusal, now) }
        // Asked after since: a copy whose refusal is read is used.
        assertNotNull(RevalidatingCacheStrategy.standing("refused-first"))
        RevalidatingCacheStrategy.refuse("refused-last", refusal, now)
        assertNotNull("THE POINT: kept", RevalidatingCacheStrategy.standing("refused-first"))
        assertNull("THE POINT: the one used least lately let go of", RevalidatingCacheStrategy.standing("refused-0"))
        assertNotNull(RevalidatingCacheStrategy.standing("refused-last"))
    }

    // The account changing empties the image caches: what is noted of each
    // copy goes with them.
    @Test
    fun `a reset forgets what is noted of every copy`() {
        val key = "reset-copy"
        RevalidatingCacheStrategy.refuse(key, Refusal(403, 0) { 0L }, RevalidatingCacheStrategy.generation)
        RevalidatingCacheStrategy.lapse(key)
        val number = answered(key)
        RevalidatingCacheStrategy.reset()
        assertNull("THE POINT: its refusal", RevalidatingCacheStrategy.standing(key))
        assertFalse("THE POINT: that it is due", RevalidatingCacheStrategy.overdue(key))
        assertEquals("THE POINT: the answers noted for it", 0L, Load().apply { read(key) }.version!!.number)
        assertTrue("answers stored from now are numbered above every one before", answered(key) > number)
    }

    // A load begun under the account before and answered once the account
    // has changed: what it was answered is the account before's to know.
    // (Loads of one copy take turns, so no load of the next account's can
    // be refused while one begun before it is answered; the noting itself
    // is pinned here.)
    @Test
    fun `an answer to a load begun before the account changed notes nothing`() {
        val key = "changed-copy"
        val before = RevalidatingCacheStrategy.generation
        RevalidatingCacheStrategy.reset()
        val now = RevalidatingCacheStrategy.generation
        RevalidatingCacheStrategy.refuse(key, Refusal(403, 0) { 0L }, now)
        RevalidatingCacheStrategy.admit(key, before)
        assertEquals("THE POINT: an image answered does not end the next account's refusal", 403, RevalidatingCacheStrategy.standing(key)?.code)
        RevalidatingCacheStrategy.refuse(key, Refusal(404, 0) { 0L }, before)
        assertEquals("THE POINT: a refusal does not take its place", 403, RevalidatingCacheStrategy.standing(key)?.code)
    }

    /**
     * A load of [path] through the frozen fetcher that keeps nothing on disk,
     * as an own address's loads do while no account is known: what it gave.
     */
    private fun diskless(path: String): Result<String> = runCatching {
        bounded {
            val options = Options(context, diskCachePolicy = CachePolicy.DISABLED)
            val fetched = frozen.create(server.url(path).toString().toUri(), options, loader)!!.fetch() as SourceFetchResult
            fetched.source.use { source -> source.source().readUtf8() }
        }
    }

    // The account changed while an avatar was asked after for the account
    // before, whose refusal came once the change was made: noted, it stood
    // for the next account, whose loads of the address in that moment were
    // refused without its server being asked, and whose later failures were
    // taken for it.
    @Test
    fun `a refusal answering a load begun before the account changed is not noted`() {
        val path = "/people/refused-across-change/-/avatar"
        clock = 400_000
        val before = across(MockResponse().setResponseCode(403)) { diskless(path) }
        assertTrue("the load begun before is refused", RevalidatingCacheStrategy.refusal(before.exceptionOrNull()))
        assertNull("THE POINT: its refusal is not noted for the next account", RevalidatingCacheStrategy.standing(address(path)))
        // In the moment in which the loads waiting on a refusal take it.
        answers += answer("first", "\"a\"")
        assertEquals("THE POINT: the next account's load is asked, and drawn", "first", diskless(path).getOrNull())
    }

    /**
     * [load], begun before the account changes ([RevalidatingCacheStrategy.reset])
     * and answered [answer] once it has: what it gave.
     */
    private fun across(answer: MockResponse, load: () -> Result<String>): Result<String> {
        val reached = CountDownLatch(1)
        val changed = CountDownLatch(1)
        answering = {
            reached.countDown()
            changed.await(WAIT, TimeUnit.MILLISECONDS)
        }
        answers += answer
        val given = bounded {
            val asking = async { load() }
            assertTrue(reached.await(WAIT, TimeUnit.MILLISECONDS))
            RevalidatingCacheStrategy.reset()
            changed.countDown()
            asking.await()
        }
        answering = {}
        return given
    }

    /** Whether anything is held on disk for [path]. */
    private fun stored(path: String): Boolean = loader.diskCache!!.openSnapshot(address(path))?.also { snapshot -> snapshot.close() } != null

    /** A load of [path] through the frozen fetcher: what it gave. */
    private fun fetched(path: String): Result<String> = runCatching { bounded { load(path, through = frozen) } }

    // The account changed as an image was asked for for the account before:
    // its answer, coming once the change was made, was stored in the cache
    // the next account's loads use, the account before's image left on the
    // phone and drawn for the next account.
    @Test
    fun `an image answering a load begun before the account changed is drawn and not stored`() {
        val path = "/people/answered-across-change/-/avatar"
        clock = 400_000
        val before = across(answer("first", "\"a\"")) { fetched(path) }
        assertEquals("the load begun before is given its image", "first", before.getOrNull())
        assertFalse("THE POINT: nothing of it is stored", stored(path))
        answers += answer("second", "\"b\"")
        assertEquals("THE POINT: the next account's load is asked, and drawn", "second", fetched(path).getOrNull())
        assertEquals("asked afresh", "$path -", seen.last())
    }

    // As above, refused: stored, the refusal stood for the next account's
    // loads of the address in that moment, which were refused without its
    // server being asked.
    @Test
    fun `a refusal answering a load begun before the account changed is not stored`() {
        val path = "/people/refused-across-change-stored/-/avatar"
        clock = 400_000
        val before = across(MockResponse().setResponseCode(403)) { fetched(path) }
        assertTrue("the load begun before is refused", RevalidatingCacheStrategy.refusal(before.exceptionOrNull()))
        assertFalse("THE POINT: nothing of it is stored", stored(path))
        answers += answer("second", "\"b\"")
        assertEquals("THE POINT: the next account's load in that moment is asked, and drawn", "second", fetched(path).getOrNull())
    }

    // As above, the copy held said to stand: its new lifetime was written
    // over it, so the next account's load drew it without asking.
    @Test
    fun `a copy confirmed to a load begun before the account changed is drawn and not described anew`() {
        val path = "/people/confirmed-across-change/-/avatar"
        seeded(path)
        clock = 400_000
        val before = across(MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")) { fetched(path) }
        assertEquals("the load begun before is given the copy held", "first", before.getOrNull())
        assertEquals("asked after with the copy's validator", "$path \"a\"", seen.last())
        val asked = seen.size
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", fetched(path).getOrNull())
        assertEquals("THE POINT: past its lifetime still, so the next account's load asks after it", asked + 1, seen.size)
    }

    // As above, the account changing after the answer came and before it was
    // written, the caches emptied: written once they had been, the account
    // before's image stayed in the cache the next account's loads use.
    @Test
    fun `an image the account change overtakes as it is stored is let go of and given to its load`() {
        val path = "/people/overtaken-across-change/-/avatar"
        val armed = AtomicBoolean(true)
        hooked(writing = {
            if (armed.compareAndSet(true, false)) {
                RevalidatingCacheStrategy.reset()
                loader.diskCache!!.clear()
            }
        })
        clock = 400_000
        answers += answer("first", "\"a\"")
        val given = fetched(path)
        assertFalse("the change came as the answer was written", armed.get())
        assertEquals("THE POINT: the load is given its image", "first", given.getOrNull())
        assertFalse("THE POINT: nothing of it is held", stored(path))
    }

    // As above, the copy held open as its 304 came, so the loader asked
    // again for the whole image, refused once the account had changed: the
    // copy was removed from the cache the next account's loads use.
    @Test
    fun `a refusal answering the asking again after the account changed removes nothing`() {
        val path = "/people/again-across-change/-/avatar"
        seeded(path)
        clock = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += MockResponse().setResponseCode(403)
        // The change comes as the whole image is asked for.
        answering = { if (seen.size == 3) RevalidatingCacheStrategy.reset() }
        val open = loader.diskCache!!.openSnapshot(address(path))!!
        val asked = try {
            fetched(path)
        } finally {
            open.close()
        }
        answering = {}
        assertEquals("asked again for the whole image", "$path -", seen.last())
        assertTrue("refused", RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
        assertTrue("THE POINT: the copy is not removed", stored(path))
    }

    // An own avatar loaded while no account is known, so nothing of it is
    // stored, answered with no bytes: the loader, asking again for the whole
    // image, took the empty answer for an image, which ended the refusal
    // standing for the address, and failed only as no image to decode, so a
    // view drawing the copy refused drew it on.
    @Test
    fun `an empty answer the loader keeps in memory leaves a refusal standing and fails as it`() {
        val path = "/people/refused-empty/-/avatar"
        clock = 400_000
        answers += MockResponse().setResponseCode(403)
        assertTrue(RevalidatingCacheStrategy.refusal(diskless(path).exceptionOrNull()))
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += answer("", "\"b\"")
        answers += answer("", "\"b\"")
        val asked = diskless(path)
        assertEquals("asked again for the whole image", listOf("$path -", "$path -"), seen.takeLast(2))
        assertNotNull("THE POINT: the refusal stands", RevalidatingCacheStrategy.standing(address(path)))
        assertEquals("THE POINT: the load fails as the refusal", "refused", ended(asked))
    }

    // As above, the loader's asking again for the whole image refused: it
    // took the refusal's page for the image, and failed only as no image to
    // decode.
    @Test
    fun `a refusal answering the loader's asking again for the whole image fails the load as one`() {
        val path = "/people/refused-again-whole/-/avatar"
        answers += answer("", "\"b\"")
        answers += MockResponse().setResponseCode(403).setBody("Forbidden")
        val asked = diskless(path)
        assertEquals("asked again for the whole image", listOf("$path -", "$path -"), seen.toList())
        assertEquals("THE POINT: refused", "refused", ended(asked))
    }

    @Test
    fun `a copy with no lifetime never falls due`() {
        answers += answer("bytes", "\"x\"", control = null)
        assertEquals("bytes", fetch("/feeds/f/-/attachments/1/thumbnail"))
        offset += 30L * 24 * 3600 * 1000
        assertFalse(RevalidatingCacheStrategy.overdue(address("/feeds/f/-/attachments/1/thumbnail")))
    }

    // A removed avatar is still drawn by every view holding it in memory.
    @Test
    fun `a refused copy is due for every view`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))
        val key = address("/people/p/-/avatar")

        offset = 400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(runCatching { fetch("/people/p/-/avatar") }.isFailure)
        // Past the moment in which the loads waiting on the refusal take it.
        offset = 2 * RevalidatingCacheStrategy.MOMENT
        assertTrue("THE POINT: however recently it was refused", RevalidatingCacheStrategy.overdue(key))

        answers += answer("again", "\"b\"")
        assertEquals("again", fetch("/people/p/-/avatar"))
        assertFalse(RevalidatingCacheStrategy.overdue(key))
    }

    // An address a post wrote, loaded anonymously, and the same address
    // loaded as an image's: one disk entry, which both would ask to write.
    @Test
    fun `loads of one address through two fetchers ask once`() {
        val other = imageFetcher(now = { System.currentTimeMillis() + offset }) {
            OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        }
        // The answer is held until the second load has had a second to ask:
        // begun only once the first is being answered, it cannot find the
        // first's answer stored unless it waited for it.
        val answer = CountDownLatch(1)
        answering = { answer.await(WAIT, TimeUnit.MILLISECONDS) }
        answers += answer("first", "\"a\"")
        answers += answer("first", "\"a\"")
        val shown = bounded {
            val first = async { load("/people/p/-/avatar") }
            withTimeout(WAIT) { while (seen.isEmpty()) delay(10) }
            val second = async { load("/people/p/-/avatar", through = other) }
            delay(1_000)
            answer.countDown()
            listOf(first.await(), second.await())
        }
        assertEquals(listOf("first", "first"), shown)
        assertEquals("THE POINT: asked once", 1, seen.size)
    }

    @Test
    fun `an answer that names no lifetime is served from the cache as before`() {
        answers += answer("bytes", "\"x\"", control = null)
        assertEquals("bytes", fetch("/feeds/f/-/attachments/1/thumbnail"))
        offset += 30L * 24 * 3600 * 1000
        assertEquals("bytes", fetch("/feeds/f/-/attachments/1/thumbnail"))
        assertEquals(1, seen.size)
    }

    @Test
    fun `no-cache is asked after every time`() {
        answers += answer("bytes", "\"n\"", control = "no-cache")
        assertEquals("bytes", fetch("/x"))
        // Past the moment in which the loads waiting on an answer take it.
        offset = 2 * RevalidatingCacheStrategy.MOMENT
        answers += MockResponse().setResponseCode(304)
        assertEquals("bytes", fetch("/x"))
        assertEquals(listOf("/x -", "/x \"n\""), seen.toList())
    }

    // A redirect the client cannot follow, or a new image whose bytes break
    // off, says nothing of the held copy.
    @Test
    fun `a revalidation the server answers in part leaves the held image shown`() {
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch("/people/p/-/avatar"))

        offset = 400_000
        answers += MockResponse().setResponseCode(302)
        assertEquals("THE POINT: a redirect to nowhere", "first", fetch("/people/p/-/avatar"))
        answers += answer("second, cut short".repeat(64), "\"b\"").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        assertEquals("THE POINT: bytes that break off", "first", fetch("/people/p/-/avatar"))
        assertEquals("first", fetch("/people/p/-/avatar", held = true))
        assertEquals(3, seen.size)
    }

    // A profile's large avatar is read from disk just as a list's small one
    // is answered: the entry takes no answer while a load reading it holds it
    // open.
    @Test
    fun `an answer to a revalidation is stored after a load reading the held copy`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))

        offset = 400_000
        answers += answer("second", "\"b\"")
        bounded {
            val scope = this
            lateinit var asking: kotlinx.coroutines.Deferred<String>
            storing.take(address(path)) {
                asking = scope.async { load(path) }
                withTimeout(WAIT) { while (seen.size < 2) delay(10) }
                delay(300)
                assertFalse("THE POINT: the answer waits out the reading", asking.isCompleted)
            }
            assertEquals("second", asking.await())
        }
        offset = 0
        assertEquals("the answer was stored", "second", fetch(path, held = true))
    }

    @Test
    fun `a load reading the held copy waits out an answer being stored`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        bounded {
            val scope = this
            lateinit var reading: kotlinx.coroutines.Deferred<String>
            storing.take(address(path)) {
                reading = scope.async { load(path, reading = Reading()) }
                delay(300)
                assertFalse("THE POINT", reading.isCompleted)
            }
            assertEquals("first", reading.await())
        }
    }

    // A thread's comments by one author, whose avatar is marked no-cache:
    // the loads waiting on its server's answer take it.
    @Test
    fun `loads waiting on an answer take it rather than each asking again`() {
        val path = "/people/p/-/avatar"
        clock = 1_000_000
        answers += answer("first", "\"a\"", control = "no-cache")
        assertEquals("first", bounded { load(path, through = frozen) })
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"").setHeadersDelay(500, TimeUnit.MILLISECONDS)
        val shown = bounded { List(3) { async { load(path, through = frozen) } }.awaitAll() }
        assertEquals(listOf("first", "first", "first"), shown)
        assertEquals("THE POINT: asked once", listOf("$path -", "$path \"a\""), seen.toList())
    }

    // Loads asking together that each held the copy open stored none of
    // their answers, and each asked again for the whole image.
    @Test
    fun `loads of one copy that must each ask take turns, so each answer is stored`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"", control = "no-cache")
        assertEquals("first", fetch(path))
        // The clock moves past the moment as each answer comes, so every load
        // must ask.
        offset = 2 * RevalidatingCacheStrategy.MOMENT
        answering = { offset += 2 * RevalidatingCacheStrategy.MOMENT }
        repeat(3) { answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"").setHeadersDelay(300, TimeUnit.MILLISECONDS) }
        val shown = bounded { List(3) { async { load(path) } }.awaitAll() }
        assertEquals(listOf("first", "first", "first"), shown)
        assertEquals(4, seen.size)
        assertTrue("THE POINT: never asked again for the whole image", seen.drop(1).all { request -> request.endsWith("\"a\"") })
    }

    // A description cut short by a power cut, and a server answering 304 to
    // a request that named no copy.
    @Test
    fun `an entry that cannot be read and is answered 304 takes the next answer`() {
        val path = "/people/p/-/avatar"
        val key = address(path)
        val cache = loader.diskCache!!
        val editor = cache.openEditor(key)!!
        cache.fileSystem.write(editor.metadata) { writeUtf8("200\n") }
        cache.fileSystem.write(editor.data) { writeUtf8("old") }
        editor.commit()

        answers += MockResponse().setResponseCode(304)
        val asked = runCatching { fetch(path) }
        assertTrue("THE POINT: the old bytes are not drawn as its answer", asked.isFailure)
        assertFalse("nor is it a refusal", RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
        assertTrue(RevalidatingCacheStrategy.overdue(key))
        assertTrue("nor are they drawn held", runCatching { fetch(path, held = true) }.isFailure)

        answers += answer("fresh", "\"f\"")
        assertEquals("fresh", fetch(path))
        assertEquals("the answer was stored", "fresh", fetch(path, held = true))
        assertEquals(2, seen.size)
    }

    // A server answering 304 to an image's first asking.
    @Test
    fun `a 304 to a load that holds nothing is no image`() {
        val path = "/people/p/-/avatar"
        answers += MockResponse().setResponseCode(304)
        assertTrue(runCatching { fetch(path) }.isFailure)
        assertEquals("THE POINT: failed at once, not stored and asked again", 1, seen.size)
        assertTrue("nothing held", runCatching { fetch(path, held = true) }.isFailure)
    }

    // A server that answers 304 to a request naming no copy says nothing of
    // the copy it refused.
    @Test
    fun `a refused copy is not drawn on a 304 to its asking afresh`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(runCatching { fetch(path) }.isFailure)

        // Past the moment in which the loads waiting on the refusal take it.
        offset = 2 * RevalidatingCacheStrategy.MOMENT
        answers += MockResponse().setResponseCode(304)
        val asked = runCatching { fetch(path) }
        assertTrue("THE POINT: not drawn", asked.isFailure)
        assertTrue("still a refusal", RevalidatingCacheStrategy.refusal(asked.exceptionOrNull()))
        assertTrue(runCatching { fetch(path, held = true) }.isFailure)
        assertTrue(RevalidatingCacheStrategy.overdue(address(path)))
    }

    // An account switch clears the cache while an image is being asked after.
    @Test
    fun `a copy removed while it was asked after is asked for whole`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answering = { loader.diskCache!!.remove(address(path)) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        answering = {}
        offset = 0
        assertEquals("THE POINT: its bytes are held, not an empty copy", "first", fetch(path, held = true))
        assertEquals(listOf("$path -", "$path \"a\"", "$path -"), seen.toList())
    }

    @Test
    fun `a load that fails to store its answer leaves the copy due`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answering = { loader.diskCache!!.remove(address(path)) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        // Asked for whole, the server answers with no bytes at all.
        answers += answer("", "\"a\"")
        assertTrue(runCatching { fetch(path) }.isFailure)
        answering = {}
        offset = 0
        assertTrue("THE POINT: though the answers said it stands", RevalidatingCacheStrategy.overdue(address(path)))
    }

    // A list scrolled past an image before it came.
    @Test
    fun `a load given up on says nothing of its copy`() {
        // An address no other test loads: what the strategy keeps outlives each test.
        val path = "/people/given-up/-/avatar"
        answers += answer("first", "\"a\"").setHeadersDelay(5, TimeUnit.SECONDS)
        bounded {
            val asking = launch { load(path) }
            withTimeout(WAIT) { while (seen.isEmpty()) delay(10) }
            asking.cancelAndJoin()
        }
        assertFalse("THE POINT: not taken for a failure", RevalidatingCacheStrategy.overdue(address(path)))
    }

    // The bytes lost and the description kept.
    @Test
    fun `a held load that finds an empty copy fails, and the load asking the server fetches the image`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        val cache = loader.diskCache!!
        val data = cache.openSnapshot(address(path))!!.use { snapshot -> snapshot.data }
        cache.fileSystem.write(data) {}
        assertTrue("THE POINT: nothing drawn", runCatching { fetch(path, held = true) }.isFailure)
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        assertEquals(2, seen.size)
    }

    /**
     * Builds [loader] anew on a disk cache that runs [removing] as an entry is
     * removed, before it is, [writing] as an entry no copy is held in is
     * opened for an answer, before it is, and [letting] and [closing] as a
     * copy read or stored is let go of, before and after it is: the points at
     * which loads of one copy, and the account's change, may cross.
     */
    private fun hooked(
        removing: () -> Unit = {},
        writing: () -> Unit = {},
        letting: () -> Unit = {},
        closing: () -> Unit = {},
    ) {
        val directory = File(context.cacheDir, "revalidate-hooked").also { it.deleteRecursively() }
        val real = DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(1L shl 24).build()
        lateinit var editing: (DiskCache.Editor) -> DiskCache.Editor
        val held: (DiskCache.Snapshot) -> DiskCache.Snapshot = { snapshot ->
            object : DiskCache.Snapshot by snapshot {
                override fun close() {
                    letting()
                    snapshot.close()
                    closing()
                }

                // Let go of as the answer is written over it, which is no
                // load letting go of what it read.
                override fun closeAndOpenEditor(): DiskCache.Editor? = snapshot.closeAndOpenEditor()?.let(editing)
            }
        }
        editing = { editor ->
            object : DiskCache.Editor by editor {
                override fun commitAndOpenSnapshot(): DiskCache.Snapshot? = editor.commitAndOpenSnapshot()?.let(held)
            }
        }
        val cache = object : DiskCache by real {
            override fun openSnapshot(key: String): DiskCache.Snapshot? = real.openSnapshot(key)?.let(held)

            override fun openEditor(key: String): DiskCache.Editor? {
                writing()
                return real.openEditor(key)?.let(editing)
            }

            override fun remove(key: String): Boolean {
                removing()
                return real.remove(key)
            }
        }
        loader = ImageLoader.Builder(context).diskCache { cache }.build()
    }

    /** Empties the bytes of the copy held for [path], keeping its description. */
    private fun emptied(path: String) {
        val cache = loader.diskCache!!
        val data = cache.openSnapshot(address(path))!!.use { snapshot -> snapshot.data }
        cache.fileSystem.write(data) {}
    }

    // Two views of an avatar whose copy lost its bytes: one finds the copy
    // empty and removes it as the other, later, stores its server's new image.
    @Test
    fun `an answer stored while an empty copy is removed is kept`() {
        val path = "/people/p/-/avatar"
        val armed = AtomicBoolean(false)
        val removing = CountDownLatch(1)
        val gate = CountDownLatch(1)
        hooked(removing = {
            if (armed.compareAndSet(true, false)) {
                removing.countDown()
                gate.await(WAIT, TimeUnit.MILLISECONDS)
            }
        })
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        emptied(path)
        // Within its lifetime for the first view, past it for the second.
        offset = 100_000
        answers += answer("second", "\"b\"")
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"b\"")
        val shown = bounded {
            armed.set(true)
            val first = async { runCatching { load(path) }.getOrNull() }
            assertTrue(removing.await(WAIT, TimeUnit.MILLISECONDS))
            offset = 400_000
            val second = async { load(path) }
            withTimeout(WAIT) { while (seen.size < 2) delay(10) }
            // Stored by now, unless something holds the answer back.
            withTimeoutOrNull(1_000) { second.await() }
            gate.countDown()
            listOf(first.await(), second.await())
        }
        assertEquals(listOf("second", "second"), shown)
        offset = 0
        assertEquals("THE POINT: the answer is held", "second", fetch(path, held = true))
    }

    // As above, the second view's image stored just before the first removes
    // the copy it found empty.
    @OptIn(coil3.annotation.ExperimentalCoilApi::class)
    @Test
    fun `an answer stored after a copy was found empty is kept`() {
        val path = "/people/p/-/avatar"
        val armed = AtomicBoolean(false)
        val closed = CountDownLatch(1)
        val gate = CountDownLatch(1)
        hooked(closing = {
            if (armed.compareAndSet(true, false)) {
                closed.countDown()
                gate.await(WAIT, TimeUnit.MILLISECONDS)
            }
        })
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        emptied(path)
        offset = 100_000
        answers += answer("second", "\"b\"")
        // Stores what it is answered, taking no turn at the copy, as the
        // second view's answer may be stored once the first view has left
        // its turn and before it removes the copy: no view's can while the
        // first holds its turn.
        val plain = NetworkFetcher.Factory(networkClient = { OkHttpClient().asNetworkClient() })
        val options = Options(context, diskCachePolicy = CachePolicy.WRITE_ONLY)
        val shown = bounded {
            armed.set(true)
            // Held once it has found its copy empty and let go of it.
            val first = async { runCatching { load(path) }.getOrNull() }
            assertTrue(closed.await(WAIT, TimeUnit.MILLISECONDS))
            (plain.create(server.url(path).toString().toUri(), options, loader)!!.fetch() as SourceFetchResult).source.close()
            gate.countDown()
            first.await()
        }
        assertEquals("second", shown)
        offset = 0
        assertEquals("THE POINT: the answer is held", "second", fetch(path, held = true))
    }

    // Two views of an avatar past its lifetime asking at once, the second's
    // turn coming as the first's answer is stored: the first let go of its
    // copy only once its turn had passed, so the second's 304, stored
    // meanwhile, found the entry held open and could not be, and the loader
    // asked again for the whole image. With no answer left for that, the
    // second view failed.
    @Test
    fun `a load whose turn follows an answer stored stores its own`() {
        val path = "/people/p/-/avatar"
        val armed = AtomicBoolean(false)
        val asked = CountDownLatch(1)
        // The first answer's copy is let go of once the loader has asked
        // for the whole image, or a second has passed.
        hooked(letting = { if (armed.compareAndSet(true, false)) asked.await(1_000, TimeUnit.MILLISECONDS) })
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += answer("second", "\"b\"")
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"b\"")
        answering = { if (seen.size > 3) asked.countDown() }
        val shown = bounded {
            armed.set(true)
            List(2) { async { runCatching { load(path) }.getOrNull() } }.awaitAll()
        }
        assertEquals(
            "THE POINT: the second view's 304 is stored, not followed by an asking for the whole image",
            listOf("$path -", "$path \"a\"", "$path \"b\"") to listOf("second", "second"),
            seen.toList() to shown,
        )
    }

    @Test
    fun `an own copy is drawn, falls due and is asked after under its own key`() {
        // An address no other test loads: the times copies fall due are kept for the whole run.
        val path = "/people/own/-/avatar"
        // On the frozen clock, so the 304's new lifetime is counted from when it came.
        fun own(reading: Reading? = null) = bounded { load(path, reading = reading, through = frozen, key = owned) }
        clock = 1_000_000
        answers += answer("first", "\"a\"")
        assertEquals("first", own())
        clock += 100_000
        assertFalse(RevalidatingCacheStrategy.overdue(owned))
        assertEquals("first", own())
        assertEquals(1, seen.size)

        clock += 300_000
        assertTrue("THE POINT: due under its own key", RevalidatingCacheStrategy.overdue(owned))
        assertFalse("not under its address", RevalidatingCacheStrategy.overdue(address(path)))
        val held = Reading()
        assertEquals("first", own(held))
        assertTrue(held.stale)
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", own())
        assertEquals("$path \"a\"", seen.last())
        assertFalse(RevalidatingCacheStrategy.overdue(owned))
        assertTrue("nothing filed under its address", runCatching { fetch(path, held = true) }.isFailure)
    }

    // An account switch clears the cache while an own avatar is asked after.
    @Test
    fun `an own copy removed while it was asked after is asked for whole`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path, key = owned))
        offset = 400_000
        answering = { loader.diskCache!!.remove(owned) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path, key = owned))
        answering = {}
        offset = 0
        assertEquals("THE POINT: its bytes are held, not an empty copy", "first", fetch(path, held = true, key = owned))
        assertEquals(listOf("$path -", "$path \"a\"", "$path -"), seen.toList())
    }

    @Test
    fun `an own copy whose load fails is left due under its own key`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path, key = owned))
        offset = 400_000
        answering = { loader.diskCache!!.remove(owned) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += answer("", "\"a\"")
        assertTrue(runCatching { fetch(path, key = owned) }.isFailure)
        answering = {}
        offset = 0
        assertTrue("THE POINT", RevalidatingCacheStrategy.overdue(owned))
    }

    // A photo's new version, larger than an avatar.
    @Test
    fun `a changed image larger than is read whole replaces the held one`() {
        val path = "/people/p/-/avatar"
        val large = "b".repeat((StaleIfError.LIMIT * 2).toInt())
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += answer(large, "\"b\"")
        assertEquals(large, fetch(path))
        offset = 0
        assertEquals(large, fetch(path, held = true))
    }

    // A photo's new version over a slow connection, broken off.
    @Test
    fun `a changed image larger than is read into memory that breaks off leaves the held copy shown`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        // Cut off halfway, past what is read into memory.
        val large = "b".repeat((StaleIfError.LIMIT * 4).toInt())
        answers += answer(large, "\"b\"").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        assertEquals("THE POINT", "first", fetch(path))
        assertEquals("first", fetch(path, held = true))
    }

    // A photo's new version over a slow connection, and another view of it opened meanwhile.
    @Test
    fun `a held copy is drawn while a changed image larger than is read into memory comes`() {
        val path = "/people/slow/-/avatar"
        val gate = CountDownLatch(1)
        val reached = CountDownLatch(1)
        // The answer to the asking stops once more than is read into memory has come, until let through.
        val slow = imageFetcher(now = { System.currentTimeMillis() + offset }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (chain.request().header("If-None-Match") == null) return@addNetworkInterceptor response
                    val body = response.body
                    val held = object : ForwardingSource(body.source()) {
                        var delivered = 0L

                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (delivered > StaleIfError.LIMIT) {
                                reached.countDown()
                                gate.await(WAIT, TimeUnit.MILLISECONDS)
                            }
                            return super.read(sink, byteCount).also { read -> if (read > 0) delivered += read }
                        }
                    }
                    response.newBuilder().body(held.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
                }
                .build()
        }
        answers += answer("first", "\"a\"")
        assertEquals("first", bounded { load(path, through = slow) })
        offset = 400_000
        val large = "b".repeat((StaleIfError.LIMIT * 2).toInt())
        answers += answer(large, "\"b\"")
        bounded {
            val asking = async { load(path, through = slow) }
            assertTrue(reached.await(WAIT, TimeUnit.MILLISECONDS))
            val drawn = withTimeoutOrNull(5_000) { load(path, reading = Reading(), through = slow) }
            gate.countDown()
            assertEquals("THE POINT: not waiting on the answer's bytes", "first", drawn)
            assertEquals(large, asking.await())
        }
    }

    // The app's cache cleared under it as a copy was read.
    @Test
    fun `a copy whose file cannot be read is let go of, so the next answer is stored`() {
        val failing = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            @Volatile var on = false

            override fun metadataOrNull(path: Path): FileMetadata? {
                val releasing = Thread.currentThread().stackTrace.any { frame ->
                    frame.methodName == "release" && frame.className.endsWith(".Sharing")
                }
                if (on && releasing) throw IOException("The cache was cleared")
                return super.metadataOrNull(path)
            }
        }
        val directory = File(context.cacheDir, "revalidate-failing").also { it.deleteRecursively() }
        loader = ImageLoader.Builder(context)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).fileSystem(failing).maxSizeBytes(1L shl 24).build() }
            .build()
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        failing.on = true
        assertTrue(runCatching { fetch(path, held = true) }.isFailure)
        failing.on = false

        offset = 400_000
        answers += answer("second", "\"b\"")
        assertEquals("second", fetch(path))
        offset = 0
        assertEquals("THE POINT: stored, the entry not held open", "second", fetch(path, held = true))
    }

    // The person put back an avatar they had removed, as a profile's large
    // one is read from disk.
    @Test
    fun `an answer to a refused copy's asking afresh is stored after a load reading it`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += MockResponse().setResponseCode(404)
        assertTrue(runCatching { fetch(path) }.isFailure)

        answers += answer("back", "\"b\"")
        bounded {
            val scope = this
            lateinit var asking: kotlinx.coroutines.Deferred<String>
            storing.take(address(path)) {
                asking = scope.async { load(path) }
                withTimeout(WAIT) { while (seen.size < 3) delay(10) }
                delay(300)
                assertFalse("THE POINT: the answer waits out the reading", asking.isCompleted)
            }
            assertEquals("back", asking.await())
        }
        offset = 0
        assertEquals("the answer was stored", "back", fetch(path, held = true))
    }

    // An own avatar asked after as a profile's large one is read from disk
    // under the same key.
    @Test
    fun `an answer to an own copy's revalidation is stored after a load reading it`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path, key = owned))
        offset = 400_000
        answers += answer("second", "\"b\"")
        bounded {
            val scope = this
            lateinit var asking: kotlinx.coroutines.Deferred<String>
            storing.take(owned) {
                asking = scope.async { load(path, key = owned) }
                withTimeout(WAIT) { while (seen.size < 2) delay(10) }
                delay(300)
                assertFalse("THE POINT: the answer waits out the reading", asking.isCompleted)
            }
            assertEquals("second", asking.await())
        }
        offset = 0
        assertEquals("the answer was stored", "second", fetch(path, held = true, key = owned))
    }

    // An own avatar drawn from disk while its address, loaded anonymously
    // elsewhere, is fetched over a slow connection: two entries.
    @Test
    fun `a held own copy is drawn while its address is stored anonymously`() {
        val path = "/people/p/-/avatar"
        val gate = CountDownLatch(1)
        val reached = CountDownLatch(1)
        // Each answer's bytes stop until let through.
        val slow = imageFetcher(now = { System.currentTimeMillis() + offset }) {
            OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val body = response.body
                    val held = object : ForwardingSource(body.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            reached.countDown()
                            gate.await(WAIT, TimeUnit.MILLISECONDS)
                            return super.read(sink, byteCount)
                        }
                    }
                    response.newBuilder().body(held.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
                }
                .build()
        }
        answers += answer("own", "\"o\"")
        assertEquals("own", fetch(path, key = owned))
        answers += answer("anonymous", "\"n\"")
        bounded {
            val anonymous = async { load(path, through = slow) }
            assertTrue(reached.await(WAIT, TimeUnit.MILLISECONDS))
            val drawn = withTimeoutOrNull(5_000) { load(path, reading = Reading(), key = owned) }
            gate.countDown()
            assertEquals("THE POINT: not waiting on another entry's bytes", "own", drawn)
            assertEquals("anonymous", anonymous.await())
        }
    }

    @Test
    fun `only the copies used most lately are kept due`() {
        RevalidatingCacheStrategy.lapse("kept-first")
        repeat(RevalidatingCacheStrategy.KEPT - 1) { index -> RevalidatingCacheStrategy.lapse("kept-$index") }
        // Drawn from memory since: a copy shown is used, however long ago it was answered.
        assertTrue(RevalidatingCacheStrategy.overdue("kept-first"))
        RevalidatingCacheStrategy.lapse("kept-last")
        assertTrue("THE POINT: kept", RevalidatingCacheStrategy.overdue("kept-first"))
        assertFalse("THE POINT: the one used least lately let go of", RevalidatingCacheStrategy.overdue("kept-0"))
        assertTrue(RevalidatingCacheStrategy.overdue("kept-last"))
    }

    // A server whose types do not name the image's format.
    @Test
    fun `a changed image typed as plain text replaces the held one`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += answer("second", "\"b\"").addHeader("Content-Type", "text/plain")
        assertEquals("THE POINT", "second", fetch(path))
        offset = 0
        assertEquals("second", fetch(path))
        assertEquals("and kept for its lifetime", 2, seen.size)
    }

    // A network's sign-in portal answers every address with its page.
    @Test
    fun `a web page answering a revalidation leaves the held image shown`() {
        val path = "/people/p/-/avatar"
        answers += answer("first", "\"a\"")
        assertEquals("first", fetch(path))
        offset = 400_000
        answers += MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html; charset=utf-8")
        assertEquals("THE POINT", "first", fetch(path))
        offset = 0
        assertEquals("still held", "first", fetch(path, held = true))
    }

    // A server answering an avatar's asking with no bytes at all.
    @Test
    fun `an empty answer to a revalidation leaves the held image shown`() {
        // Each on an address of its own, so neither answer bears on the other's copy.
        val empty = listOf(
            "/people/a/-/avatar" to MockResponse().setResponseCode(204),
            "/people/b/-/avatar" to answer("", "\"b\""),
        )
        for ((path, _) in empty) {
            answers += answer("first", "\"a\"")
            assertEquals("first", fetch(path))
        }
        offset = 400_000
        val shown = empty.map { (path, response) ->
            answers += response
            runCatching { fetch(path) }.getOrNull()
        }
        assertEquals("THE POINT: a 204 and an empty 200", listOf("first", "first"), shown)
        for ((path, _) in empty) assertEquals("still held", "first", fetch(path, held = true))
        assertEquals("never asked for whole", empty.map { (path, _) -> "$path \"a\"" }, seen.drop(2))
    }

    @Test
    fun `a web page stored for an image is asked after on every load`() {
        val path = "/people/p/-/avatar"
        answers += MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html")
        fetch(path)
        answers += answer("image", "\"i\"")
        assertEquals("THE POINT: not served as current", "image", fetch(path))
        assertEquals(2, seen.size)
    }

    // A view draws an image from memory until its copy falls due: a portal's
    // page answering a load asking afresh, naming no lifetime, made the copy
    // current, and the view never asked the server again. (A page answering
    // a refused copy fails the load as the refusal, which is pinned with the
    // refusals.)
    @Test
    fun `a web page answering a load asking afresh leaves the copy due`() {
        val path = "/people/p/-/avatar"
        val key = address(path)
        // Asked afresh, unmarked, as a load holding nothing asks, and then as
        // a page held is asked after.
        for (round in listOf("nothing held", "a page held")) {
            answers += MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html")
            fetch(path)
            assertEquals("asked afresh", "$path -", seen.last())
            assertTrue("THE POINT: due with $round", RevalidatingCacheStrategy.overdue(key))
        }
        answers += answer("image", "\"i\"")
        assertEquals("image", fetch(path))
        assertFalse("the image's answer starts its lifetime", RevalidatingCacheStrategy.overdue(key))
    }

    @Test
    fun `a web page stored for an image is not drawn on a 304 to its asking afresh`() {
        val path = "/people/p/-/avatar"
        answers += MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html").addHeader("ETag", "\"p\"")
        fetch(path)
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"p\"")
        assertTrue("THE POINT", runCatching { fetch(path) }.isFailure)
        assertEquals("asked afresh", "$path -", seen.last())
    }

    private companion object {
        /** How long a load is given, in ms: the machine is shared, and too short a wait fails under load. */
        const val WAIT = 15_000L

        /** The longest any test's loads take, past which they are taken never to end. */
        const val BOUND = 60_000L
    }
}
