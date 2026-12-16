// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import android.graphics.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import coil3.Image
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImagePainter
import coil3.compose.asPainter
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import coil3.request.crossfade
import coil3.request.transitionFactory
import coil3.transition.CrossfadeTransition
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * An avatar on the first screen of a cold start, through the image loader as
 * the app builds it: the held copy is drawn before its server is asked, and the
 * server is asked only when that copy has outlived its lifetime.
 */
@OptIn(ExperimentalCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeldImageTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var loader: ImageLoader
    @Volatile private var offset = 0L
    private val answers = java.util.Collections.synchronizedList(mutableListOf<MockResponse>())
    private val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val paths = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Run as the server answers each request. */
    @Volatile private var answering: () -> Unit = {}

    @get:Rule
    val rule = createComposeRule()

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.getHeader("If-None-Match") ?: "-"
                paths += request.path.orEmpty()
                answering()
                return answers.removeFirstOrNull() ?: MockResponse().setResponseCode(410)
            }
        }
        server.start()
        loader = built(disk("held-test"))
        SingletonImageLoader.setUnsafe(loader)
        Reader.hold.set(null)
    }

    /** An empty disk cache in the app's cache directory [name]. */
    private fun disk(name: String): DiskCache {
        val directory = File(context.cacheDir, name).also { it.deleteRecursively() }
        return DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(1L shl 20).build()
    }

    /** The clock a [frozen][built] loader reads, which moves only when a test moves it. */
    @Volatile private var clock = 0L

    /**
     * The image loader as the app builds it, on [disk]. [frozen], it reads
     * [clock], and its answers, a failing server's stand-ins among them, are
     * stamped on it too: however long loads take, no time passes.
     */
    private fun built(disk: DiskCache, frozen: Boolean = false): ImageLoader {
        val now: () -> Long = if (frozen) ({ clock }) else ({ System.currentTimeMillis() + offset })
        return ImageLoader.Builder(context)
            .diskCache { disk }
            .memoryCache { Latest(MemoryCache.Builder().maxSizePercent(context).build()) }
            .components {
                add(Versioning)
                add(
                    imageFetcher(now = now) {
                        OkHttpClient.Builder().retryOnConnectionFailure(false).apply {
                            if (frozen) {
                                addInterceptor { chain ->
                                    chain.proceed(chain.request()).newBuilder().sentRequestAtMillis(clock).receivedResponseAtMillis(clock).build()
                                }
                            }
                        }.build()
                    }
                )
                add(Reader)
            }
            .build()
    }

    /**
     * Decodes the bytes as text, closing them as a decoder does: an open
     * source holds its cache entry. A web page fails, as it does an image
     * decoder.
     */
    private object Reader : Decoder.Factory {
        /** The next decode to hold once it has read its bytes, until let through; none if null. */
        val hold = AtomicReference<Hold?>(null)

        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder =
            object : Decoder {
                override suspend fun decode(): DecodeResult {
                    val text = result.source.use { it.source().readUtf8() }
                    check(!text.startsWith("<html")) { "A web page is no image" }
                    hold.getAndSet(null)?.let { held ->
                        held.reached.complete(Unit)
                        held.gate.await()
                    }
                    return DecodeResult(Text(text), false)
                }
            }
    }

    /** A decode held once it has read its bytes: [reached] then, and let through by [gate]. */
    private class Hold {
        val reached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
    }

    @After
    fun end() {
        SingletonImageLoader.reset()
        server.shutdown()
    }

    /** Bytes as an image, so a test can say which bytes were drawn. */
    private class Text(val text: String) : Image {
        override val size = text.length.toLong() + 1
        override val width = 1
        override val height = 1
        override val shareable = true
        override fun draw(canvas: Canvas) = Unit
    }

    private val address get() = server.url("/people/p/-/avatar").toString()

    /**
     * [block] off the main thread, which Coil refuses a network fetch on, and
     * failed rather than left waiting: loads that wait on each other for good
     * are a defect to report, not a run to hang.
     */
    private fun <T> bounded(block: suspend CoroutineScope.() -> T): T =
        runBlocking(Dispatchers.IO) { withTimeout(BOUND) { block() } }

    /** A composition of the avatar: what the composable's image would be handed. */
    private fun held() = HeldImage(address, context, loader)

    /** The load now due for [held], as its image runs it, and what the caller is then told. */
    private fun step(held: HeldImage): Pair<ImageResult, AsyncImagePainter.State?> = bounded { advance(held) }

    /** [step], within a bounded run of the test's own. */
    private suspend fun advance(held: HeldImage): Pair<ImageResult, AsyncImagePainter.State?> {
        val result = loader.execute(held.request())
        val state = when (result) {
            is SuccessResult -> AsyncImagePainter.State.Success(ColorPainter(Color.Black), result)
            // As the image's painter takes a failure: drawing its error image.
            is ErrorResult -> AsyncImagePainter.State.Error(result.image?.asPainter(context), result)
        }
        return result to held.settle(state)
    }

    private fun drawn(result: ImageResult): String = ((result as SuccessResult).image as Text).text

    private fun answer(body: String, etag: String) =
        MockResponse().setBody(body).addHeader("ETag", etag).addHeader("Cache-Control", "private, max-age=300")

    /** The avatar loaded once, then the app's process ended: its memory gone, its disk kept. */
    private fun seed() {
        answers += answer("first", "\"a\"")
        val held = held()
        step(held)
        assertEquals("first", drawn(step(held).first))
        loader.memoryCache!!.clear()
    }

    @Test
    fun `with nothing held the server is asked once`() {
        val held = held()
        val (_, told) = step(held)
        assertNull("the held load failing is not the caller's to see", told)
        assertTrue(held.asking)
        assertEquals("nothing was asked for the held copy", 0, seen.size)

        answers += answer("first", "\"a\"")
        val (result, shown) = step(held)
        assertEquals("first", drawn(result))
        assertTrue(shown is AsyncImagePainter.State.Success)
        assertEquals(listOf("-"), seen.toList())
    }

    @Test
    fun `a copy within its lifetime is drawn and nothing is asked`() {
        seed()
        offset = 100_000
        val held = held()
        val (result, _) = step(held)
        assertEquals("first", drawn(result))
        assertEquals(DataSource.DISK, (result as SuccessResult).dataSource)
        assertEquals("read from disk, it names the entry it was read from", address, result.diskCacheKey)
        assertFalse(held.asking)
        assertEquals(1, seen.size)
    }

    @Test
    fun `a copy past its lifetime is drawn at once and then asked after`() {
        seed()
        offset = 400_000
        val held = held()
        val (result, _) = step(held)
        assertEquals("drawn before anything is asked", "first", drawn(result))
        assertEquals(1, seen.size)
        assertTrue(held.asking)

        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        assertEquals("first", drawn(step(held).first))
        assertEquals("\"a\"", seen.last())

        // The next composition within the copy's lifetime draws it from
        // memory and asks nothing. (How long a 304 renews it for is the
        // strategy's, and pinned there.)
        offset = 0
        val next = held()
        val (again, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (again as SuccessResult).dataSource)
        assertEquals("first", drawn(again))
        assertFalse(next.asking)
        assertEquals(2, seen.size)
    }

    @Test
    fun `a changed image replaces the held one, in memory too`() {
        seed()
        offset = 400_000
        val held = held()
        assertEquals("first", drawn(step(held).first))
        answers += answer("second", "\"b\"")
        assertEquals("second", drawn(step(held).first))

        offset = 0
        val next = held()
        assertEquals("second", drawn(step(next).first))
        assertFalse(next.asking)
    }

    // The person removed their avatar.
    @Test
    fun `a refused image is not drawn again`() {
        seed()
        offset = 400_000
        val held = held()
        assertEquals("first", drawn(step(held).first))
        answers += MockResponse().setResponseCode(404)
        val (_, told) = step(held)
        assertTrue("the refusal is the caller's to see", told is AsyncImagePainter.State.Error)
        assertNull("THE POINT: drawing nothing", told!!.painter)

        // Not from memory, where the held load left it, nor from disk.
        val next = held()
        val (result, quiet) = step(next)
        assertTrue(result is ErrorResult)
        assertNull(quiet)
        assertEquals(2, seen.size)
        answers += MockResponse().setResponseCode(404)
        assertTrue(step(next).second is AsyncImagePainter.State.Error)
    }

    // A rate limit, or a session that has lapsed: the image may stand.
    @Test
    fun `a failure that is no refusal leaves the held copy shown`() {
        seed()
        offset = 400_000
        val held = held()
        assertEquals("first", drawn(step(held).first))
        answers += MockResponse().setResponseCode(429)
        val (result, told) = step(held)
        assertTrue("the held copy stands", told is AsyncImagePainter.State.Success)
        assertEquals("first", drawn(result))
    }

    /**
     * An image drawn without a held load, its copy past its lifetime and held
     * open by another view as its server says it stands, so the 304 is not
     * stored: what the load gives once the loader's asking again for the
     * whole image is answered with [again].
     */
    private fun unstored(again: MockResponse): ImageResult {
        seed()
        offset = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        answers += again
        val held = loader.diskCache!!.openSnapshot(address)!!
        return try {
            bounded { loader.execute(ImageRequest.Builder(context).data(address).build()) }
        } finally {
            held.close()
        }
    }

    // A friend's server that went offline as it was asked.
    @Test
    fun `an image not drawn held shows its copy when the asking again after an unstored 304 fails`() {
        val result = unstored(MockResponse().setResponseCode(502))
        assertEquals("THE POINT: the copy held, not an error", "first", drawn(result))
        assertEquals("asked again without the copy's validator", listOf("-", "\"a\"", "-"), seen.toList())
    }

    // The person removed their avatar as its server was asked.
    @Test
    fun `an image not drawn held is refused when the asking again after an unstored 304 is refused`() {
        val result = unstored(MockResponse().setResponseCode(404))
        assertTrue("THE POINT", result is ErrorResult && RevalidatingCacheStrategy.refusal(result.throwable))
        // The refusal could not be stored over the copy held open: left a
        // 200, the next view drew it once more from disk before its server
        // was asked.
        val next = held()
        val (again, quiet) = step(next)
        assertTrue("nor is the copy drawn again from disk", again is ErrorResult)
        assertNull("the held load finding no copy is not the caller's to see", quiet)
        assertTrue(next.asking)
    }

    // The person removed their avatar as another view held its copy open: the
    // refusal of the asking after it could not be stored over the copy, and
    // the next view drew the copy once more from disk before its server was
    // asked.
    @Test
    fun `an image refused as another view holds its copy open is not drawn again from disk`() {
        seed()
        offset = 400_000
        answers += MockResponse().setResponseCode(404)
        val open = loader.diskCache!!.openSnapshot(address)!!
        val result = try {
            bounded { loader.execute(ImageRequest.Builder(context).data(address).build()) }
        } finally {
            open.close()
        }
        assertTrue(result is ErrorResult && RevalidatingCacheStrategy.refusal(result.throwable))
        assertEquals("asked after with the copy's validator", listOf("-", "\"a\""), seen.toList())
        val next = held()
        val (again, quiet) = step(next)
        assertTrue("THE POINT: nor is the copy drawn again from disk", again is ErrorResult)
        assertNull("the held load finding no copy is not the caller's to see", quiet)
        assertTrue(next.asking)
    }

    // The connection dropped as a new image came: it says nothing of the
    // image held.
    @Test
    fun `an answer that breaks off leaves the held copy shown and in memory`() {
        seed()
        offset = 400_000
        val held = held()
        assertEquals("first", drawn(step(held).first))
        answers += answer("second, longer than the first", "\"b\"").setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        val (result, told) = step(held)
        assertTrue("THE POINT: the held copy stands", told is AsyncImagePainter.State.Success)
        assertEquals("first", drawn(result))

        val (again, _) = step(held())
        assertEquals("drawn from memory still", DataSource.MEMORY_CACHE, (again as SuccessResult).dataSource)
        assertEquals("first", drawn(again))
    }

    // A list's avatar drawn from memory all day while image-heavy feeds
    // pushed its copy out of the disk cache, its friend's server now offline:
    // with no copy on disk, the server's failure is not answered for it.
    @Test
    fun `a copy drawn from memory with none on disk stays drawn when its server fails`() {
        seed()
        assertEquals("first", drawn(step(held()).first))
        loader.diskCache!!.remove(address)
        offset = 400_000
        val next = held()
        val (fromMemory, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (fromMemory as SuccessResult).dataSource)
        assertTrue(next.asking)

        answers += MockResponse().setResponseCode(502)
        val (result, told) = step(next)
        assertTrue("the load failed", result is ErrorResult)
        assertEquals("THE POINT: the copy is what the image draws", "first", ((result as ErrorResult).image as Text).text)
        assertTrue("THE POINT: and the caller is told it stands", told is AsyncImagePainter.State.Success)
        assertEquals("first", ((told as AsyncImagePainter.State.Success).result.image as Text).text)
        // Within the lifetime the copy was given, as the failure left it.
        offset = 0
        assertTrue("asked again by the next view", RevalidatingCacheStrategy.overdue(address))
    }

    /**
     * The avatar drawn from memory, past its lifetime, its copy gone from
     * disk: the view's load asking the server has no copy to name, and asks
     * unmarked, as after a refused or empty copy, so no failing server's
     * stand-in covers what it is answered. The view, its asking load due.
     */
    private fun unheld(): HeldImage {
        seed()
        assertEquals("first", drawn(step(held()).first))
        loader.diskCache!!.remove(address)
        offset = 400_000
        val next = held()
        val (fromMemory, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (fromMemory as SuccessResult).dataSource)
        assertTrue(next.asking)
        return next
    }

    /** Whether the next view draws the first image from memory. */
    private fun remembered(): Boolean {
        val (result, _) = step(held())
        return result is SuccessResult && result.dataSource == DataSource.MEMORY_CACHE && drawn(result) == "first"
    }

    // The phone losing its network as a new image came.
    @Test
    fun `an answer that breaks off does not supersede the image memory holds`() {
        val next = unheld()
        answers += answer("second, longer than the first", "\"b\"").setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        val (result, told) = step(next)
        assertTrue(result is ErrorResult)
        assertEquals("asked without the copy's validators", "-", seen.last())
        assertTrue(told is AsyncImagePainter.State.Success)
        assertTrue("THE POINT: memory's image is found still", remembered())
    }

    // A network's sign-in portal answers every address with its page.
    @Test
    fun `a web page answered for an image does not supersede the image memory holds`() {
        val next = unheld()
        answers += MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html; charset=utf-8")
        val (result, told) = step(next)
        assertTrue("no image", result is ErrorResult)
        assertTrue(told is AsyncImagePainter.State.Success)
        assertTrue("THE POINT: memory's image is found still", remembered())
    }

    // A server answering an image with no bytes at all.
    @Test
    fun `an answer with no bytes does not supersede the image memory holds`() {
        val next = unheld()
        answers += answer("", "\"b\"")
        answers += answer("", "\"b\"")
        val (result, told) = step(next)
        assertTrue(result is ErrorResult)
        assertEquals("asked once more once the empty copy was removed", 3, seen.size)
        assertTrue(told is AsyncImagePainter.State.Success)
        assertTrue("THE POINT: memory's image is found still", remembered())
    }

    @Test
    fun `an answer stored for an image memory holds supersedes it`() {
        val next = unheld()
        val hold = Hold()
        Reader.hold.set(hold)
        answers += answer("second", "\"b\"")
        bounded {
            val decoding = async { loader.execute(next.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            // The answer gave the copy a lifetime from now.
            offset = 0
            val (result, _) = advance(held())
            assertEquals("THE POINT: the answer, not the image memory holds", "second", drawn(result))
            assertEquals(DataSource.DISK, (result as SuccessResult).dataSource)
            hold.gate.complete(Unit)
            assertEquals("second", drawn(decoding.await()))
        }
    }

    @Test
    fun `a copy drawn from memory with none on disk goes when its server refuses it`() {
        seed()
        assertEquals("first", drawn(step(held()).first))
        loader.diskCache!!.remove(address)
        offset = 400_000
        val next = held()
        step(next)
        answers += MockResponse().setResponseCode(404)
        val (_, told) = step(next)
        assertTrue("THE POINT", told is AsyncImagePainter.State.Error)
        assertNull("THE POINT: drawing nothing", told!!.painter)
        assertTrue("nor drawn by the next view", step(held()).first is ErrorResult)
    }

    /** A view of the avatar drawn at [size], which memory keeps under a key of its own. */
    private fun sized(size: String) =
        HeldImage(ImageRequest.Builder(context).data(address).memoryCacheKeyExtra("size", size).build(), context, loader)

    // A person's avatar, small in a list and large on their profile, removed
    // as the list's is asked after; the profile opened later in the day, the
    // answers noted for the avatar no longer kept.
    @Test
    fun `a refused copy's image is not drawn from memory by a view of another size`() {
        seed()
        assertEquals("first", drawn(step(sized("small")).first))
        assertEquals("first", drawn(step(sized("large")).first))
        offset = 400_000
        val small = sized("small")
        val (fromMemory, _) = step(small)
        assertEquals(DataSource.MEMORY_CACHE, (fromMemory as SuccessResult).dataSource)
        assertTrue(small.asking)
        answers += MockResponse().setResponseCode(404)
        assertTrue(step(small).second is AsyncImagePainter.State.Error)

        forget(address)
        val large = sized("large")
        val (result, told) = step(large)
        assertTrue("THE POINT: not drawn from memory", result is ErrorResult)
        assertNull("the held load failing is not the caller's to see", told)
        assertTrue(large.asking)
    }

    // As above, the disk cache closed as the list's avatar is refused: the
    // copy read then threw, which took the refusal's place, so the list drew
    // its copy still, and the copy's images were not let go of, so the
    // profile drew its own from memory.
    @Test
    fun `a refusal whose copy cannot be read from disk fails the load as one and lets go of the copy in memory`() {
        val closed = AtomicBoolean(false)
        val real = disk("held-closed-test")
        loader = built(object : DiskCache by real {
            override fun openSnapshot(key: String): DiskCache.Snapshot? {
                check(!closed.getAndSet(false)) { "cache is closed" }
                return real.openSnapshot(key)
            }
        })
        seed()
        assertEquals("first", drawn(step(sized("small")).first))
        assertEquals("first", drawn(step(sized("large")).first))
        offset = 400_000
        val small = sized("small")
        val (fromMemory, _) = step(small)
        assertEquals(DataSource.MEMORY_CACHE, (fromMemory as SuccessResult).dataSource)
        assertTrue(small.asking)
        answers += MockResponse().setResponseCode(404)
        answering = { closed.set(true) }
        val (result, told) = step(small)
        answering = {}
        assertFalse("the copy's read after the refusal failed", closed.get())
        assertTrue("THE POINT: the refusal fails the load", result is ErrorResult && RevalidatingCacheStrategy.refusal(result.throwable))
        assertTrue(told is AsyncImagePainter.State.Error)
        assertNull("THE POINT: drawing nothing", told!!.painter)

        forget(address)
        val large = sized("large")
        val (other, quiet) = step(large)
        assertTrue("THE POINT: the other size is not drawn from memory", other is ErrorResult)
        assertNull("the held load failing is not the caller's to see", quiet)
    }

    // The same avatar in two views, past its lifetime: one view's held copy
    // is still decoding as the other's load is refused, and the view is
    // closed before its image can be drawn.
    @Test
    fun `a held copy decoded after another view's refusal is not drawn from memory`() {
        seed()
        offset = 400_000
        val late = held()
        val other = held()
        val hold = Hold()
        Reader.hold.set(hold)
        answers += MockResponse().setResponseCode(404)
        bounded {
            val decoding = async { loader.execute(late.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            assertEquals("first", drawn(advance(other).first))
            assertTrue(other.asking)
            assertTrue(advance(other).second is AsyncImagePainter.State.Error)
            hold.gate.complete(Unit)
            assertEquals("the copy read before the refusal came", "first", drawn(decoding.await()))
        }
        val (result, told) = step(held())
        assertTrue("THE POINT: not drawn from memory", result is ErrorResult)
        assertNull(told)
    }

    /**
     * Views of the avatar, as on a thread's comments by one author, each
     * drawing its copy past its lifetime and then asking its server at once,
     * on a loader whose clock stands still. The first view's load to ask is
     * refused; the others, if they ask again, are answered [failure]. [open],
     * the copy is held open meanwhile, as by another view reading it, so the
     * refusal cannot be stored over it. What each view's load gives, and what
     * its caller is told.
     */
    private fun siblings(open: Boolean = false, failure: () -> MockResponse): List<Pair<ImageResult, AsyncImagePainter.State?>> {
        loader = built(disk("held-siblings-test"), frozen = true)
        seed()
        clock = 400_000
        val views = List(4) { held() }
        for (view in views) {
            assertEquals("first", drawn(step(view).first))
            assertTrue(view.asking)
        }
        answers += MockResponse().setResponseCode(403).setHeadersDelay(300, TimeUnit.MILLISECONDS)
        repeat(views.size - 1) { answers += failure() }
        val holding = if (open) loader.diskCache!!.openSnapshot(address)!! else null
        return try {
            bounded { views.map { view -> async { advance(view) } }.awaitAll() }
        } finally {
            holding?.close()
        }
    }

    /**
     * How a view's load ended, as its caller is told: failed as a refusal,
     * failed otherwise, or drawn; and what the view draws.
     */
    private fun ended(told: Pair<ImageResult, AsyncImagePainter.State?>): String {
        val (result, state) = told
        val load = when {
            result !is ErrorResult -> "drawn"
            RevalidatingCacheStrategy.refusal(result.throwable) -> "refused"
            else -> "failed: ${result.throwable}"
        }
        val drawing = when {
            state == null -> "untold"
            state.painter == null -> "drawing nothing"
            else -> "drawing its copy"
        }
        return "$load, $drawing"
    }

    // The author made their avatar private as the thread opened: the views
    // waiting on the first one's refusal each asked again, unvalidated, and
    // one whose server then failed drew the copy refused.
    @Test
    fun `views of an image refused as they ask draw nothing and ask no more when its server fails`() {
        val told = siblings { MockResponse().setResponseCode(502) }
        assertEquals(
            "THE POINT: asked once for all of them, each view failing as the refusal and drawing nothing",
            listOf("-", "\"a\"") to List(told.size) { "refused, drawing nothing" },
            seen.toList() to told.map { view -> ended(view) },
        )
    }

    // As above, the connection dropping.
    @Test
    fun `views of an image refused as they ask draw nothing and ask no more when the connection drops`() {
        val told = siblings { MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(
            "THE POINT: asked once for all of them, each view failing as the refusal and drawing nothing",
            listOf("-", "\"a\"") to List(told.size) { "refused, drawing nothing" },
            seen.toList() to told.map { view -> ended(view) },
        )
    }

    // A view whose load asks a while after another view's was refused: its
    // server failing, the failure was taken for one that says nothing of the
    // image, and the copy refused stayed drawn.
    @Test
    fun `a view of an image refused a while before draws nothing when its server fails`() {
        loader = built(disk("held-refused-later-test"), frozen = true)
        seed()
        clock = 400_000
        val first = held()
        val later = held()
        assertEquals("first", drawn(step(first).first))
        assertEquals("first", drawn(step(later).first))
        answers += MockResponse().setResponseCode(403)
        assertEquals("refused, drawing nothing", ended(step(first)))
        for (code in listOf(429, 502)) {
            clock += 2 * RevalidatingCacheStrategy.MOMENT
            answers += MockResponse().setResponseCode(code)
            val told = step(later)
            assertEquals("asked afresh", "-", seen.last())
            assertEquals("THE POINT: $code fails the load as the refusal, drawing nothing", "refused, drawing nothing", ended(told))
        }
    }

    /**
     * Two views of the avatar past its lifetime, each drawing its copy, on a
     * loader whose clock stands still, the first view's load refused: what
     * the other view's load gives when it asks a while later and is answered
     * [failure], and what its caller is told.
     */
    private fun refusedBefore(failure: MockResponse): Pair<ImageResult, AsyncImagePainter.State?> {
        loader = built(disk("held-refused-before-test"), frozen = true)
        seed()
        clock = 400_000
        val first = held()
        val later = held()
        assertEquals("first", drawn(step(first).first))
        assertEquals("first", drawn(step(later).first))
        answers += MockResponse().setResponseCode(403)
        assertEquals("refused, drawing nothing", ended(step(first)))
        clock += 2 * RevalidatingCacheStrategy.MOMENT
        answers += failure
        val told = step(later)
        assertEquals("asked afresh", "-", seen.last())
        return told
    }

    // As above, the connection dropping: the failure never reached the
    // cache's strategy, and the view drew the copy refused.
    @Test
    fun `a view of an image refused a while before draws nothing when the connection drops`() {
        val told = refusedBefore(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals("THE POINT: the load fails as the refusal, drawing nothing", "refused, drawing nothing", ended(told))
    }

    // As above, a network's portal answering with its sign-in page: stored
    // over the refusal, it failed to decode, and the view drew the copy
    // refused.
    @Test
    fun `a view of an image refused a while before draws nothing when a web page answers`() {
        val told = refusedBefore(MockResponse().setBody("<html>Sign in</html>").addHeader("Content-Type", "text/html; charset=utf-8"))
        assertEquals("THE POINT: the load fails as the refusal, drawing nothing", "refused, drawing nothing", ended(told))
    }

    // The author made their avatar private as the thread opened, while
    // another view read its copy: the refusal could not be stored, and took
    // the copy from disk instead. The views waiting on it, finding no copy,
    // each asked again, and one whose server then failed drew the copy
    // refused.
    @Test
    fun `views of an image refused as another view holds its copy open draw nothing and ask no more when its server fails`() {
        val told = siblings(open = true) { MockResponse().setResponseCode(502) }
        assertEquals(
            "THE POINT: asked once for all of them, each view failing as the refusal and drawing nothing",
            listOf("-", "\"a\"") to List(told.size) { "refused, drawing nothing" },
            seen.toList() to told.map { view -> ended(view) },
        )
    }

    // As above, the connection dropping.
    @Test
    fun `views of an image refused as another view holds its copy open draw nothing and ask no more when the connection drops`() {
        val told = siblings(open = true) { MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        assertEquals(
            "THE POINT: asked once for all of them, each view failing as the refusal and drawing nothing",
            listOf("-", "\"a\"") to List(told.size) { "refused, drawing nothing" },
            seen.toList() to told.map { view -> ended(view) },
        )
    }

    // The person put the avatar they had made private back: drawn again,
    // and a failure then says nothing of it, as before the refusal.
    @Test
    fun `a view of an image refused draws it again once its server serves it`() {
        loader = built(disk("held-refused-back-test"), frozen = true)
        seed()
        clock = 400_000
        val first = held()
        assertEquals("first", drawn(step(first).first))
        answers += MockResponse().setResponseCode(403)
        assertEquals("refused, drawing nothing", ended(step(first)))

        clock += 2 * RevalidatingCacheStrategy.MOMENT
        val next = held()
        val (refused, quiet) = step(next)
        assertTrue("the copy refused is not drawn before its server is asked", refused is ErrorResult)
        assertNull(quiet)
        answers += answer("back", "\"b\"")
        val (result, told) = step(next)
        assertEquals("THE POINT: drawn again", "back", drawn(result))
        assertTrue(told is AsyncImagePainter.State.Success)

        // Past its lifetime, its server's connection dropping.
        clock += 400_000
        val later = held()
        assertEquals("back", drawn(step(later).first))
        assertTrue(later.asking)
        answers += MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
        assertEquals("THE POINT: the image stays drawn", "drawn, drawing its copy", ended(step(later)))
        assertEquals("asked after with its validator", "\"b\"", seen.last())
    }

    // A thread's avatars, one made private as another's server goes offline:
    // the other is drawn still.
    @Test
    fun `a view of another image draws its copy when its connection drops as an image is refused`() {
        loader = built(disk("held-refused-other-test"), frozen = true)
        seed()
        val neighbour = server.url("/people/q/-/avatar").toString()
        answers += answer("other", "\"o\"")
        val seeding = HeldImage(neighbour, context, loader)
        step(seeding)
        assertEquals("other", drawn(step(seeding).first))
        clock = 400_000
        // Drawn from memory, its copy gone from disk, so no failing server's
        // stand-in covers its load.
        val other = HeldImage(neighbour, context, loader)
        assertEquals("other", drawn(step(other).first))
        assertTrue(other.asking)
        loader.diskCache!!.remove(neighbour)

        val first = held()
        assertEquals("first", drawn(step(first).first))
        answers += MockResponse().setResponseCode(403)
        assertEquals("refused, drawing nothing", ended(step(first)))
        // In the moment in which the loads waiting on the refusal take it.
        answers += MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
        val (result, told) = step(other)
        assertEquals("asked", "/people/q/-/avatar", paths.last())
        assertTrue("failed, but not as the refusal", result is ErrorResult && !RevalidatingCacheStrategy.refusal(result.throwable))
        assertEquals("THE POINT: drawing its copy", "other", ((told as AsyncImagePainter.State.Success).result.image as Text).text)
    }

    // An image decoding as the account changed: written to memory once the
    // change had emptied it, the account before's image stayed there.
    @Test
    fun `an image decoded once the account has changed is not kept in memory`() {
        seed()
        val hold = Hold()
        Reader.hold.set(hold)
        val result = bounded {
            val decoding = async { loader.execute(ImageRequest.Builder(context).data(address).build()) }
            withTimeout(WAIT) { hold.reached.await() }
            // As the account's change does.
            RevalidatingCacheStrategy.reset()
            loader.memoryCache!!.clear()
            hold.gate.complete(Unit)
            decoding.await()
        }
        assertEquals("the load is given its image", "first", drawn(result))
        val key = (result as SuccessResult).memoryCacheKey
        assertNotNull(key)
        assertNull("THE POINT: memory keeps none of it", loader.memoryCache!![key!!])
    }

    // An own avatar, filed under the account that fetched it rather than its
    // address.
    @Test
    fun `an own copy drawn from memory is asked after once its lifetime passes`() {
        // An address no other test loads: the times copies fall due are kept for the whole run.
        val own = server.url("/people/own/-/avatar").toString()
        val owned = "Mochi-Owned alice /people/own/-/avatar"
        val request = ImageRequest.Builder(context).data(own).diskCacheKey(owned).build()
        answers += answer("first", "\"a\"")
        val first = HeldImage(request, context, loader)
        step(first)
        assertEquals("first", drawn(step(first).first))

        offset = 100_000
        val within = HeldImage(request, context, loader)
        val (current, _) = step(within)
        assertEquals(DataSource.MEMORY_CACHE, (current as SuccessResult).dataSource)
        assertFalse(within.asking)

        offset = 400_000
        val next = HeldImage(request, context, loader)
        val (stale, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (stale as SuccessResult).dataSource)
        assertTrue("THE POINT: due under its own key", next.asking)
        assertFalse("not its address", RevalidatingCacheStrategy.overdue(own))
        assertEquals(1, seen.size)
    }

    // A copy kept in memory from an answer the loader could not store names
    // no disk key of its own.
    @Test
    fun `a copy in memory with no disk key of its own is asked after once its lifetime passes`() {
        seed()
        val first = held()
        val key = (step(first).first as SuccessResult).memoryCacheKey!!
        loader.memoryCache!![key] = MemoryCache.Value(loader.memoryCache!![key]!!.image)

        offset = 400_000
        val next = held()
        val (result, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
        assertNull(result.diskCacheKey)
        assertTrue("THE POINT: asked after though its copy names no disk key", next.asking)
    }

    @Test
    fun `the copy an image drew is the one its request names`() {
        val image = Text("x")
        val plain = ImageRequest.Builder(context).data(address).build()
        assertEquals("its own", "own", copy(SuccessResult(image, plain, DataSource.DISK, diskCacheKey = "own")))
        val named = plain.newBuilder().diskCacheKey("Mochi-Owned alice /people/p/-/avatar").build()
        assertEquals(
            "the request's",
            "Mochi-Owned alice /people/p/-/avatar",
            copy(SuccessResult(image, named, DataSource.MEMORY_CACHE, memoryCacheKey = MemoryCache.Key("/people/p/-/avatar"))),
        )
        assertEquals("its address", address, copy(SuccessResult(image, plain, DataSource.MEMORY_CACHE, memoryCacheKey = MemoryCache.Key(address))))
    }

    // A list's avatar kept in memory, shown again once its lifetime is past.
    @Test
    fun `a copy held in memory is asked after once its lifetime passes`() {
        seed()
        val first = held()
        assertEquals("first", drawn(step(first).first))
        assertFalse(first.asking)

        offset = 400_000
        val next = held()
        val (result, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
        assertTrue("THE POINT: asked after though drawn from memory", next.asking)
    }

    // The same avatar large and small: the small one's load asks the server
    // and is answered while the large one is still drawing the copy it read.
    @Test
    fun `a held load that read a stale copy asks though another has since been answered`() {
        seed()
        offset = 400_000
        val held = held()
        val result = bounded { loader.execute(held.request()) }
        assertEquals("first", drawn(result))

        val other = held()
        step(other)
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        step(other)
        offset = 0
        assertFalse(RevalidatingCacheStrategy.overdue((result as SuccessResult).diskCacheKey))

        held.settle(AsyncImagePainter.State.Success(ColorPainter(Color.Black), result))
        assertTrue("THE POINT: the copy it drew is asked after", held.asking)
    }

    /**
     * The same avatar in two views, past its lifetime: one view's held copy
     * is still decoding as the other's load is answered with a new image. The
     * late view is told of its image if [settled], and otherwise was closed
     * before its image could be drawn. Its load begins [on] the context given.
     */
    private fun decodedLate(settled: Boolean, on: CoroutineContext = EmptyCoroutineContext) {
        seed()
        offset = 400_000
        val late = held()
        val other = held()
        val hold = Hold()
        Reader.hold.set(hold)
        answers += answer("second", "\"b\"")
        bounded {
            val decoding = async(on) { loader.execute(late.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            assertEquals("first", drawn(advance(other).first))
            assertTrue(other.asking)
            assertEquals("second", drawn(advance(other).first))
            // The answer gave the copy a lifetime from now.
            offset = 0
            hold.gate.complete(Unit)
            val result = decoding.await()
            assertEquals("the copy read before the answer came", "first", drawn(result))
            if (settled) {
                late.settle(AsyncImagePainter.State.Success(ColorPainter(Color.Black), result as SuccessResult))
                assertTrue(late.asking)
            }
        }
    }

    @Test
    fun `a held copy decoded after another view's answer does not stand in for it in memory`() {
        decodedLate(settled = true)
        val next = held()
        val (result, _) = step(next)
        assertEquals("THE POINT: the next view draws the answer", "second", drawn(result))
        assertEquals("from memory, where the answer was kept", DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
        assertFalse(next.asking)
    }

    @Test
    fun `a held copy decoded after another view's answer for a view since closed does not stand in for it in memory`() {
        decodedLate(settled = false)
        val next = held()
        val (result, _) = step(next)
        assertEquals("THE POINT: the next view draws the answer", "second", drawn(result))
        assertEquals("from memory, where the answer was kept", DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
        assertFalse(next.asking)
    }

    // As the app runs a load: begun on the main thread, its image written to
    // memory on the thread its fetch and decode ran on.
    @Test
    fun `a held copy decoded late whose load began on another thread does not stand in for the answer in memory`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main -> decodedLate(settled = false, on = main) }
        val next = held()
        val (result, _) = step(next)
        assertEquals("THE POINT: the next view draws the answer", "second", drawn(result))
        assertEquals("from memory, where the answer was kept", DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
    }

    // The same avatar in two views, past its lifetime, both asking its
    // server: the first view's answer is still decoding as the second view's
    // load is answered with a newer image, and draws it.
    @Test
    fun `an answer decoded after a newer one does not stand in for it in memory`() {
        seed()
        offset = 400_000
        val first = held()
        val second = held()
        step(first)
        step(second)
        assertTrue(first.asking && second.asking)
        val hold = Hold()
        Reader.hold.set(hold)
        answers += answer("second", "\"b\"")
        answers += answer("third", "\"c\"")
        bounded {
            val decoding = async { loader.execute(first.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            // The first answer is as far past its lifetime as the copy was,
            // so the second view asks after it.
            assertEquals("third", drawn(advance(second).first))
            offset = 0
            hold.gate.complete(Unit)
            assertEquals("the answer that came first", "second", drawn(decoding.await()))
        }
        assertEquals(listOf("-", "\"a\"", "\"b\""), seen.toList())
        val next = held()
        val (result, _) = step(next)
        assertEquals("THE POINT: the next view draws the newer answer", "third", drawn(result))
        assertEquals("from memory, where the newer answer was kept", DataSource.MEMORY_CACHE, (result as SuccessResult).dataSource)
        assertFalse(next.asking)
    }

    // A list's avatar past its lifetime, drawn from memory: one view's load
    // is answered with a new image, which is still decoding as another view
    // opens.
    @Test
    fun `a view opened while a new answer is decoding draws the answer`() {
        seed()
        offset = 400_000
        val asking = held()
        assertEquals("first", drawn(step(asking).first))
        assertTrue(asking.asking)
        val hold = Hold()
        Reader.hold.set(hold)
        answers += answer("second", "\"b\"")
        bounded {
            val decoding = async { loader.execute(asking.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            // The answer gave the copy a lifetime from now.
            offset = 0
            val next = held()
            assertEquals("THE POINT: the answer, not the copy memory holds", "second", drawn(advance(next).first))
            assertFalse(next.asking)
            hold.gate.complete(Unit)
            assertEquals("second", drawn(decoding.await()))
        }
    }

    // A list's avatar past its lifetime, its view closed after the answer, a
    // new image, was stored and before it was decoded.
    @Test
    fun `an answer whose load is given up on before it is decoded is drawn by the next view`() {
        seed()
        offset = 400_000
        val closed = held()
        assertEquals("first", drawn(step(closed).first))
        val hold = Hold()
        Reader.hold.set(hold)
        answers += answer("second", "\"b\"")
        bounded {
            val decoding = async { loader.execute(closed.request()) }
            withTimeout(WAIT) { hold.reached.await() }
            decoding.cancelAndJoin()
        }
        // The answer gave the copy a lifetime from now.
        offset = 0
        val next = held()
        assertEquals("THE POINT: the answer, not the copy memory holds", "second", drawn(step(next).first))
        assertFalse(next.asking)
    }

    // A copy shown all day as thousands of others were loaded: the answers
    // noted for it are no longer kept.
    @Test
    fun `an image whose copy's answers are no longer kept is found in memory`() {
        val copy = "a copy shown all day"
        val cache = MemoryCache.Builder().maxSizeBytes(1L shl 20).build()
        val key = MemoryCache.Key(address)
        cache[key] = MemoryCache.Value(Text("first"), mapOf(VERSION to Version(copy, answered(copy))))
        val latest = Latest(cache)
        assertNotNull(latest[key])
        forget(copy)
        assertNotNull("THE POINT", latest[key])
    }

    // A profile's avatar left drawn by a screen on the back stack, which
    // keeps it among the images memory holds weakly, after its copy was
    // answered with a new image and thousands of others were loaded.
    @Test
    fun `an image superseded in memory is let go of, so not found once its copy's answers are no longer kept`() {
        val copy = "a copy answered since its image was kept"
        val image = Text("first")
        val cache = MemoryCache.Builder().strongReferencesEnabled(false).build()
        val key = MemoryCache.Key(address)
        cache[key] = MemoryCache.Value(image, mapOf(VERSION to Version(copy, answered(copy))))
        val latest = Latest(cache)
        assertNotNull(latest[key])
        answered(copy)
        assertNull("passed over", latest[key])
        forget(copy)
        assertNull("THE POINT: let go of", latest[key])
        // Drawn by the screen all along.
        java.lang.ref.Reference.reachabilityFence(image)
    }

    /** Answers noted for so many other copies that [copy]'s are no longer kept. */
    private fun forget(copy: String) {
        repeat(RevalidatingCacheStrategy.KEPT) { index -> answered("$copy, then another $index") }
        assertEquals("no answer is kept for it", 0L, Load().apply { read(copy) }.version!!.number)
    }

    // A profile's large avatar left drawn by a screen on the back stack, and
    // the list's small one, which memory holds weakly, as the list's is
    // answered with a new image, smaller than the old, and thousands of other
    // images are answered for later in the day.
    @Test
    fun `an image superseded by an answer is found in memory at no size once its copy's answers are no longer kept`() {
        val directory = File(context.cacheDir, "held-weak-test").also { it.deleteRecursively() }
        val weak = ImageLoader.Builder(context)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(1L shl 20).build() }
            .memoryCache { Latest(MemoryCache.Builder().strongReferencesEnabled(false).build()) }
            .components {
                add(Versioning)
                add(imageFetcher(now = { System.currentTimeMillis() + offset }) { OkHttpClient.Builder().retryOnConnectionFailure(false).build() })
                add(Reader)
            }
            .build()
        fun request(size: String) = ImageRequest.Builder(context).data(address).memoryCacheKeyExtra("size", size)
        val old = "first, larger than the answer"
        answers += answer(old, "\"a\"")
        val small = bounded { weak.execute(request("small").build()) } as SuccessResult
        val large = bounded { weak.execute(request("large").build()) } as SuccessResult
        assertEquals(old, drawn(large))
        assertEquals("one copy", small.diskCacheKey, large.diskCacheKey)

        offset = 400_000
        answers += answer("second", "\"b\"")
        val answered = bounded { weak.execute(request("small").memoryCachePolicy(CachePolicy.WRITE_ONLY).build()) }
        assertEquals("second", drawn(answered))
        forget(address)
        val found = listOf(small, large).map { result -> (weak.memoryCache!![result.memoryCacheKey!!]?.image as? Text)?.text }
        assertEquals("THE POINT: the old image at no size", listOf(false, false), found.map { text -> text == old })
        // Drawn by the screens all along.
        java.lang.ref.Reference.reachabilityFence(small.image)
        java.lang.ref.Reference.reachabilityFence(large.image)
    }

    // Images of thousands of other copies written to memory since one was:
    // memory keeps track of so many copies' images, and lets go of those of
    // a copy it no longer does, which an answer for it could not reach.
    @Test
    fun `an image of a copy memory no longer keeps track of is let go of`() {
        val cache = MemoryCache.Builder().maxSizeBytes(1L shl 24).build()
        val latest = Latest(cache)
        val load = Load()
        val key = MemoryCache.Key(address)
        runBlocking(load) {
            load.read("the copy written first")
            latest[key] = MemoryCache.Value(Text("first"))
            assertNotNull(cache[key])
            repeat(RevalidatingCacheStrategy.KEPT) { index ->
                load.read("then another $index")
                latest[MemoryCache.Key("then another $index")] = MemoryCache.Value(Text("other"))
            }
        }
        assertNull("THE POINT", cache[key])
    }

    // One avatar drawn at size after size.
    @Test
    fun `memory keeps track of a copy's images written most lately, and lets go of the rest`() {
        val cache = MemoryCache.Builder().maxSizeBytes(1L shl 24).build()
        val latest = Latest(cache)
        val load = Load()
        fun key(size: Int) = MemoryCache.Key(address, mapOf("size" to size.toString()))
        runBlocking(load) {
            load.read(address)
            repeat(VARIANTS + 1) { size -> latest[key(size)] = MemoryCache.Value(Text("first")) }
        }
        assertNull("THE POINT: the one written least lately let go of", cache[key(0)])
        assertNotNull("the rest kept", cache[key(1)])
    }

    // A profile's large avatar opened from a list whose small one is being
    // asked after: what memory holds is too small for it.
    @Test
    fun `a held image is drawn while another view's load is asking the server`() {
        seed()
        offset = 400_000
        val other = held()
        step(other)
        loader.memoryCache!!.clear()
        val shown = java.util.concurrent.CountDownLatch(1)
        val waited = java.util.concurrent.atomic.AtomicBoolean(false)
        answering = { waited.set(!shown.await(WAIT, java.util.concurrent.TimeUnit.MILLISECONDS)) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        bounded {
            val asking = async { loader.execute(other.request()) }
            kotlinx.coroutines.withTimeout(WAIT) { while (seen.size < 2) delay(10) }
            assertEquals("first", drawn(loader.execute(held().request())))
            shown.countDown()
            asking.await()
        }
        assertFalse("THE POINT: drawn while the server was still being asked", waited.get())
    }

    // Any caller's request built as it composes, recomposed while the server
    // is asked after the held copy.
    @Test
    fun `a held image whose caller recomposes is not begun again`() {
        seed()
        offset = 400_000
        val answer = java.util.concurrent.CountDownLatch(1)
        answering = { answer.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        var tick by mutableIntStateOf(0)
        val states = mutableListOf<AsyncImagePainter.State>()
        rule.setContent {
            tick
            HeldAsyncImage(
                model = ImageRequest.Builder(context).data(address).crossfade(true).build(),
                contentDescription = "avatar",
                modifier = Modifier.size(10.dp),
                onState = { state -> states += state },
            )
        }
        until(WAIT) { seen.size >= 2 }

        tick++
        idle()
        assertTrue(
            "THE POINT: the server is not asked again",
            runCatching { until(1_000) { seen.size > 2 } }.isFailure,
        )
        answer.countDown()
        until(WAIT) { states.lastOrNull() is AsyncImagePainter.State.Success && shown(states).size == 2 }
        assertEquals(listOf("first", "first"), shown(states))
    }

    /** The image as the app composes it, telling [states] what its caller is told. */
    private fun compose(states: MutableList<AsyncImagePainter.State>) {
        rule.setContent {
            HeldAsyncImage(
                model = address,
                contentDescription = "avatar",
                modifier = Modifier.size(10.dp),
                onState = { state -> states += state },
            )
        }
    }

    private fun shown(states: List<AsyncImagePainter.State>): List<String> =
        states.filterIsInstance<AsyncImagePainter.State.Success>().map { state -> (state.result.image as Text).text }

    @Test
    fun `composed with nothing held the image asks its server and is drawn`() {
        answers += answer("first", "\"a\"")
        val states = mutableListOf<AsyncImagePainter.State>()
        compose(states)
        until(WAIT) { shown(states).isNotEmpty() }
        assertEquals(listOf("first"), shown(states))
        assertEquals(1, seen.size)
        assertTrue("the held load failing is not told", states.none { state -> state is AsyncImagePainter.State.Error })
    }

    @Test
    fun `composed with a copy past its lifetime the copy is drawn and then replaced by the answer`() {
        seed()
        offset = 400_000
        answers += answer("second", "\"b\"")
        val states = mutableListOf<AsyncImagePainter.State>()
        compose(states)
        until(WAIT) { "second" in shown(states) }
        assertEquals(listOf("first", "second"), shown(states))
        assertEquals("\"a\"", seen.last())
    }

    // An avatar past its lifetime, its server saying it stands: nothing seen
    // changes. Faded out beneath the answer, it dimmed and came back.
    @Test
    fun `a held copy asked after stays drawn as the answer fades in over it`() {
        seed()
        offset = 400_000
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        val states = mutableListOf<AsyncImagePainter.State>()
        rule.setContent {
            HeldAsyncImage(
                model = address,
                contentDescription = "avatar",
                modifier = Modifier.size(10.dp),
                configure = { crossfade(true) },
                onState = { state -> states += state },
            )
        }
        until(WAIT) { states.count { state -> state is AsyncImagePainter.State.Success } == 2 }
        val (held, answered) = states.filterIsInstance<AsyncImagePainter.State.Success>()
        assertFalse("the held copy is drawn at once", held.result.request.transitionFactory is CrossfadeTransition.Factory)
        assertTrue("the answer fades in", answered.result.request.transitionFactory is CrossfadeTransition.Factory)
        assertTrue("THE POINT: over the held copy, not with it faded out", answered.result.isPlaceholderCached)
    }

    // An image too large for memory to keep, past its lifetime: the copy
    // drawn has no memory entry to stand in for it while its server is asked.
    @Test
    fun `a held copy memory does not keep stays drawn while its server is asked`() {
        seed()
        offset = 400_000
        val answered = java.util.concurrent.CountDownLatch(1)
        answering = { answered.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        val states = mutableListOf<AsyncImagePainter.State>()
        rule.setContent {
            HeldAsyncImage(
                model = address,
                contentDescription = "avatar",
                modifier = Modifier.size(10.dp),
                configure = { memoryCachePolicy(CachePolicy.DISABLED) },
                onState = { state -> states += state },
            )
        }
        until(WAIT) { seen.size >= 2 }
        idle()
        val asking = states.dropWhile { state -> state !is AsyncImagePainter.State.Success }.drop(1)
        answered.countDown()
        assertTrue("THE POINT: the held copy is drawn while the server is asked", asking.isNotEmpty() && asking.all { state -> state.painter != null })
        until(WAIT) { shown(states).size == 2 }
    }

    private val fallback get() = server.url("/people/p/-/fallback").toString()

    // The image was refused and its fallback is loading: nothing is drawn.
    @Test
    fun `an image giving way to its fallback shows nothing loaded until the fallback is`() {
        seed()
        offset = 400_000
        val fallen = java.util.concurrent.CountDownLatch(1)
        answers += MockResponse().setResponseCode(404)
        answers += answer("fallback", "\"f\"")
        answering = { if (paths.lastOrNull()?.endsWith("fallback") == true) fallen.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        rule.setContent {
            MochiImage(model = address, contentDescription = "photo", modifier = Modifier.size(100.dp), onClick = {}, fallback = fallback)
        }
        // Iterated under its lock: the server's thread appends to it meanwhile.
        until(WAIT) { synchronized(paths) { paths.any { path -> path.endsWith("fallback") } } }
        idle()
        assertTrue(
            "THE POINT: not tappable, as if the refused image were drawn",
            runCatching { rule.onNodeWithContentDescription("photo").assertHasClickAction() }.isFailure,
        )
        fallen.countDown()
        until(WAIT) { runCatching { rule.onNodeWithContentDescription("photo").assertHasClickAction() }.isSuccess }
    }

    // Tapping the broken glyph asks for the image again, not only its fallback.
    @Test
    fun `retrying an image whose fallback failed asks for the image`() {
        answers += MockResponse().setResponseCode(404)
        answers += MockResponse().setResponseCode(404)
        rule.setContent {
            MochiImage(model = address, contentDescription = "photo", modifier = Modifier.size(100.dp), fallback = fallback)
        }
        until(WAIT) { runCatching { rule.onNodeWithContentDescription("photo").assertHasClickAction() }.isSuccess }
        assertEquals(listOf("/people/p/-/avatar", "/people/p/-/fallback"), paths.toList())

        // Past the moment in which the loads waiting on the refusals take them.
        offset = 2 * RevalidatingCacheStrategy.MOMENT
        answers += answer("first", "\"a\"")
        rule.onNodeWithContentDescription("photo").performClick()
        until(WAIT) { paths.size == 3 }
        assertEquals("THE POINT", "/people/p/-/avatar", paths.last())
    }

    // A photo whose caller builds its request as it composes, recomposed as a
    // carousel is swiped while the server is asked after the held copy.
    @Test
    fun `an image whose caller recomposes is not begun again`() {
        seed()
        offset = 400_000
        val answer = java.util.concurrent.CountDownLatch(1)
        answering = { answer.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        answers += MockResponse().setResponseCode(304).addHeader("ETag", "\"a\"")
        var tick by mutableIntStateOf(0)
        rule.setContent {
            tick
            MochiImage(
                model = ImageRequest.Builder(context).data(address).crossfade(true).build(),
                contentDescription = "photo",
                modifier = Modifier.size(100.dp),
                onClick = {},
            )
        }
        until(WAIT) { seen.size >= 2 }
        until(WAIT) { runCatching { rule.onNodeWithContentDescription("photo").assertHasClickAction() }.isSuccess }

        tick++
        idle()
        rule.onNodeWithContentDescription("photo").assertHasClickAction()
        assertTrue(
            "THE POINT: the server is not asked again",
            runCatching { until(1_000) { seen.size > 2 } }.isFailure,
        )
        answer.countDown()
    }

    /**
     * Waits up to [timeout] ms for [condition] as the app would. A state
     * written outside a frame, as an image's load writes its own, reaches the
     * composition once the snapshot's changes are sent: the app's snapshot
     * manager sends them after each write, which under the test's rule it
     * does not, so a load that changes nothing drawn would never be followed.
     */
    private fun until(timeout: Long = WAIT, condition: () -> Boolean) =
        rule.waitUntil(timeout) {
            Snapshot.sendApplyNotifications()
            condition()
        }

    /** The rule's wait for idle, with the snapshot's changes sent first, as [until]. */
    private fun idle() {
        Snapshot.sendApplyNotifications()
        rule.waitForIdle()
    }

    private companion object {
        /** How long a composed image is given, in ms: the machine is shared, and too short a wait fails under load. */
        const val WAIT = 15_000L

        /** The longest any test's loads take, past which they are taken never to end. */
        const val BOUND = 60_000L
    }
}
