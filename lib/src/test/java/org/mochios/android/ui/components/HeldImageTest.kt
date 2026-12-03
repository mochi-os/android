// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import android.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import coil3.Image
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.AsyncImagePainter
import coil3.decode.DataSource
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.Options
import coil3.request.SuccessResult
import kotlinx.coroutines.Dispatchers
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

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

    @Before
    fun begin() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.getHeader("If-None-Match") ?: "-"
                return answers.removeFirstOrNull() ?: MockResponse().setResponseCode(418)
            }
        }
        server.start()
        val directory = File(context.cacheDir, "held-test").also { it.deleteRecursively() }
        loader = ImageLoader.Builder(context)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).maxSizeBytes(1L shl 20).build() }
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(StaleIfError()).build() },
                        cacheStrategy = { RevalidatingCacheStrategy { System.currentTimeMillis() + offset } },
                        concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                    )
                )
                add(Reader)
            }
            .build()
    }

    /** Decodes the bytes as text, closing them as a decoder does: an open source holds its cache entry. */
    private object Reader : Decoder.Factory {
        override fun create(result: SourceFetchResult, options: Options, imageLoader: ImageLoader): Decoder =
            object : Decoder {
                override suspend fun decode(): DecodeResult = DecodeResult(Text(result.source.use { it.source().readUtf8() }), false)
            }
    }

    @After
    fun end() {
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

    /** A composition of the avatar: what the composable's image would be handed. */
    private fun held() = HeldImage(address, context, loader)

    /** The load now due for [held], as its image runs it, and what the caller is then told. */
    private fun step(held: HeldImage): Pair<ImageResult, AsyncImagePainter.State?> = runBlocking(Dispatchers.IO) {
        val result = loader.execute(held.request())
        val state = when (result) {
            is SuccessResult -> AsyncImagePainter.State.Success(ColorPainter(Color.Black), result)
            is ErrorResult -> AsyncImagePainter.State.Error(null, result)
        }
        result to held.settle(state)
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

        // The next composition finds the asked-after copy in memory.
        val next = held()
        val (again, _) = step(next)
        assertEquals(DataSource.MEMORY_CACHE, (again as SuccessResult).dataSource)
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

        // Not from memory, where the held load left it, nor from disk.
        val next = held()
        val (result, quiet) = step(next)
        assertTrue(result is ErrorResult)
        assertNull(quiet)
        assertEquals(2, seen.size)
        answers += MockResponse().setResponseCode(404)
        assertTrue(step(next).second is AsyncImagePainter.State.Error)
    }
}
