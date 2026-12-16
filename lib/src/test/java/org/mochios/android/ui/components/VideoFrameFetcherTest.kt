// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import coil3.size.Scale
import coil3.size.Size
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.OWNED
import org.mochios.android.api.OwnedAddress
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource as Source
import java.util.concurrent.TimeUnit

/**
 * A video's thumbnail frame is decoded at the size its tile asks for, not the
 * video's own (8 MB for 1080p, 33 MB for 4K, per tile), and kept on disk so it
 * outlives the process without going back to the network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VideoFrameFetcherTest {
    private val context = RuntimeEnvironment.getApplication()
    private val clip = "content://media/external/video/media/7"

    @After
    fun end() = ShadowMediaMetadataRetriever.reset()

    private fun options(width: Int, height: Int, scale: Scale = Scale.FILL) =
        Options(context = context, size = Size(width, height), scale = scale)

    private fun fetcher(
        url: String,
        options: Options,
        disk: DiskCache? = null,
        share: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { _, decode -> decode() },
    ) = VideoFrameFetcher(VideoFrame(url), options, session(), { OkHttpClient() }, { disk }, share)

    private fun session() = SessionManager(context)

    private fun video(width: Int, height: Int, rotation: Int = 0) {
        val source = Source.toDataSource(context, Uri.parse(clip))
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "$width")
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "$height")
        ShadowMediaMetadataRetriever.addMetadata(source, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, "$rotation")
    }

    private fun bitmap(width: Int, height: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    @Test
    fun `a 4K frame is decoded at the tile's size`() {
        video(3840, 2160)
        // A 400x300 tile filled by a 16:9 frame: the frame's height meets the
        // tile's, so its long side comes to 3840 * 300 / 2160.
        val small = bitmap(534, 300)
        ShadowMediaMetadataRetriever.addScaledFrame(Source.toDataSource(context, Uri.parse(clip)), 0L, 534, 534, small)
        // The retriever answers only the box it was given a frame for, so a
        // frame at all means the decode asked for this one.
        val result = runBlocking { fetcher(clip, options(400, 300)).fetch() } as ImageFetchResult
        assertEquals("THE POINT: the scaled decode, not the full frame", 534 to 300, size(result))
        assertTrue("reported as sampled, so a larger tile decodes again", result.isSampled)
    }

    @Test
    fun `a turned video is measured upright`() {
        video(1920, 1080, rotation = 90)
        // Shown 1080x1920: filling 400x300 takes its width to 400, its long side to 1920 * 400 / 1080.
        val small = bitmap(400, 712)
        ShadowMediaMetadataRetriever.addScaledFrame(Source.toDataSource(context, Uri.parse(clip)), 0L, 712, 712, small)
        val result = runBlocking { fetcher(clip, options(400, 300)).fetch() } as ImageFetchResult
        assertEquals(400 to 712, size(result))
    }

    @Test
    fun `a video smaller than its tile keeps its own frame`() {
        video(320, 180)
        val frame = bitmap(320, 180)
        ShadowMediaMetadataRetriever.addFrame(Source.toDataSource(context, Uri.parse(clip)), 0L, frame)
        val result = runBlocking { fetcher(clip, options(400, 300)).fetch() } as ImageFetchResult
        assertEquals(320 to 180, size(result))
        assertFalse(result.isSampled)
    }

    @Test
    fun `a video that does not state its size is scaled after decoding`() {
        val frame = bitmap(1920, 1080)
        ShadowMediaMetadataRetriever.addFrame(Source.toDataSource(context, Uri.parse(clip)), 0L, frame)
        val result = runBlocking { fetcher(clip, options(400, 300, Scale.FIT)).fetch() } as ImageFetchResult
        assertEquals("fitted to the tile", 400 to 225, size(result))
        assertTrue(result.isSampled)
    }

    @Test
    fun `a frame is scaled down, never up, and the full one let go`() {
        val frame = bitmap(200, 100)
        val same = scaled(frame, 1.5)
        assertSame(frame, same.bitmap)
        assertFalse(same.sampled)
        val full = bitmap(200, 100)
        val half = scaled(full, 0.5)
        assertEquals(100, half.bitmap.width)
        assertEquals(50, half.bitmap.height)
        assertTrue(half.sampled)
        assertTrue("the full-size frame is recycled", full.isRecycled)
    }

    private fun size(result: ImageFetchResult) = result.image.width to result.image.height

    @Test
    fun `a frame read over the network is kept on disk and read from there next time`() {
        val directory = java.io.File(context.cacheDir, "frames-" + System.nanoTime())
        val disk = DiskCache.Builder().directory(directory.toOkioPath()).build()
        val address = "/feeds/f1/-/attachments/v1"
        val keys = mutableListOf<String>()
        val decode: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { key, _ ->
            keys += key
            VideoFrameFetcher.Frame(bitmap(40, 30), sampled = true)
        }

        val first = runBlocking { fetcher(address, options(40, 30), disk, decode).fetch() }
        assertTrue(first is ImageFetchResult)
        assertEquals(1, keys.size)

        val second = runBlocking { fetcher(address, options(40, 30), disk, decode).fetch() } as ImageFetchResult
        assertEquals("THE POINT: from disk, not the network", DataSource.DISK, second.dataSource)
        assertEquals("not decoded again", 1, keys.size)
        // Read back as the frame decoded from the clip was, so the memory
        // cache does not take it as good for a larger tile.
        assertTrue("THE POINT: a frame stored scaled down reads back sampled", second.isSampled)

        runBlocking { fetcher(address, options(80, 60), disk, decode).fetch() }
        assertEquals("another size is another frame", 2, keys.size)
        assertNotEquals(keys[0], keys[1])
        directory.deleteRecursively()
    }

    @Test
    fun `a frame stored whole reads back whole, and one stored with no mark as sampled`() {
        val directory = java.io.File(context.cacheDir, "frames-" + System.nanoTime())
        val disk = DiskCache.Builder().directory(directory.toOkioPath()).build()
        val keys = mutableListOf<String>()
        val decode: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { key, _ ->
            keys += key
            VideoFrameFetcher.Frame(bitmap(40, 30), sampled = false)
        }
        val address = "/feeds/f1/-/attachments/v1"
        runBlocking { fetcher(address, options(40, 30), disk, decode).fetch() }
        val whole = runBlocking { fetcher(address, options(40, 30), disk, decode).fetch() } as ImageFetchResult
        assertEquals(DataSource.DISK, whole.dataSource)
        assertFalse("CONTROL: the clip's own frame stays good for every size", whole.isSampled)

        // An entry stored before frames carried the mark.
        disk.remove(keys.single())
        val editor = disk.openEditor(keys.single())!!
        disk.fileSystem.write(editor.data) { bitmap(40, 30).compress(Bitmap.CompressFormat.JPEG, 90, outputStream()) }
        editor.commit()
        val unmarked = runBlocking { fetcher(address, options(40, 30), disk, decode).fetch() } as ImageFetchResult
        assertEquals(DataSource.DISK, unmarked.dataSource)
        assertTrue("THE POINT: decoded again at a larger size, never stretched", unmarked.isSampled)
        directory.deleteRecursively()
    }

    // A sign-out found by a refusal empties the caches while the screen is
    // still up: a frame decoding then is shown, and kept for no one.
    @Test
    fun `a frame decoded as the account changes is not kept`() {
        val directory = java.io.File(context.cacheDir, "frames-" + System.nanoTime())
        val disk = DiskCache.Builder().directory(directory.toOkioPath()).build()
        val clip = VideoFrame.of(OwnedAddress.of("/feeds/f1/-/attachments/v1")!!).under("alice")
        val keys = mutableListOf<String>()
        var change = false
        val decode: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { key, _ ->
            keys += key
            if (change) RevalidatingCacheStrategy.reset()
            VideoFrameFetcher.Frame(bitmap(40, 30), sampled = true)
        }
        runBlocking { VideoFrameFetcher(clip, options(40, 30), session(), { OkHttpClient() }, { disk }, decode).fetch() }
        assertNotNull("CONTROL: kept while the account stays", disk.openSnapshot(keys.single())?.also { it.close() })
        disk.clear()

        change = true
        val fetched = runBlocking { VideoFrameFetcher(clip, options(40, 30), session(), { OkHttpClient() }, { disk }, decode).fetch() }
        assertTrue("the frame is still shown", fetched is ImageFetchResult)
        assertNull("THE POINT: not on disk", disk.openSnapshot(keys.last())?.also { it.close() })
        directory.deleteRecursively()
    }

    // One account's load of a clip, then another's: the second is decoded
    // again, not read from what the first's fetched.
    @Test
    fun `an own clip's frame is kept apart for each account`() {
        val directory = java.io.File(context.cacheDir, "frames-" + System.nanoTime())
        val disk = DiskCache.Builder().directory(directory.toOkioPath()).build()
        val clip = VideoFrame.of(OwnedAddress.of("/feeds/f1/-/attachments/v1")!!)
        val keys = mutableListOf<String>()
        val decode: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { key, _ ->
            keys += key
            VideoFrameFetcher.Frame(bitmap(40, 30), sampled = true)
        }
        val keyer = VideoFrameKeyer()

        val alice = clip.under("alice")
        val bob = clip.under("bob")
        runBlocking { VideoFrameFetcher(alice, options(40, 30), session(), { OkHttpClient() }, { disk }, decode).fetch() }
        assertNotEquals(keyer.key(alice, options(40, 30)), keyer.key(bob, options(40, 30)))
        val again = runBlocking { VideoFrameFetcher(bob, options(40, 30), session(), { OkHttpClient() }, { disk }, decode).fetch() }
        assertTrue("THE POINT: not read from what the other account fetched", again is ImageFetchResult)
        assertEquals(2, keys.size)
        assertNotEquals(keys[0], keys[1])
        directory.deleteRecursively()
    }

    @Test
    fun `an own clip's frame fetched for no known account is not kept`() {
        val directory = java.io.File(context.cacheDir, "frames-" + System.nanoTime())
        val disk = DiskCache.Builder().directory(directory.toOkioPath()).build()
        val clip = VideoFrame.of(OwnedAddress.of("/feeds/f1/-/attachments/v1")!!)
        val decode: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { _, _ ->
            VideoFrameFetcher.Frame(bitmap(40, 30), sampled = true)
        }
        assertNull("THE POINT: not in memory", VideoFrameKeyer().key(clip, options(40, 30)))
        val fetched = runBlocking { VideoFrameFetcher(clip, options(40, 30), session(), { OkHttpClient() }, { disk }, decode).fetch() }
        assertTrue("the frame is still shown", fetched is ImageFetchResult)
        assertEquals("THE POINT: nor on disk", 0L, disk.size)
        directory.deleteRecursively()
    }

    // The clip is read through the asset client, which sends the credential
    // only for the account the request is marked with.
    @Test
    @Config(shadows = [ShadowReadingRetriever::class])
    fun `an own clip is read over the network for the account the load was made for`() {
        FakeKeystore.install()
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-3/4").setBody("clip"))
            val session = SessionManager(context)
            runBlocking { session.setServerUrl(server.url("/").toString()) }
            val clip = VideoFrame.of(OwnedAddress.of("/feeds/f1/-/attachments/v1")!!).under("alice https://mochi.example")
            val share: suspend (String, () -> VideoFrameFetcher.Frame?) -> VideoFrameFetcher.Frame? = { _, decode -> decode() }
            runBlocking { VideoFrameFetcher(clip, options(40, 30), session, { OkHttpClient() }, { null }, share).fetch() }
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull("read over the network", request)
            assertEquals("/feeds/f1/-/attachments/v1", request!!.path)
            assertEquals("THE POINT", "alice https://mochi.example", request.getHeader(OWNED))
        } finally {
            server.shutdown()
        }
    }

    // A clip's URL is a peer's choice: it must not be able to name an own
    // clip's entry.
    @Test
    fun `no clip's URL names an own clip's frame`() {
        val keyer = VideoFrameKeyer()
        val own = VideoFrame.of(OwnedAddress.of("/feeds/f1/-/attachments/v1")!!).under("alice")
        val named = VideoFrame(keyer.key(own, options(40, 30))!!)
        assertNotEquals("THE POINT", keyer.key(own, options(40, 30)), keyer.key(named, options(40, 30)))
        val clip = "https://elsewhere.example/clip.mp4"
        assertEquals("a clip no account's own is one for all", keyer.key(VideoFrame(clip), options(40, 30)), keyer.key(VideoFrame(clip).under("bob"), options(40, 30)))
    }
}

/**
 * The retriever reading the source it is given, as the platform's does: the
 * shadow it extends only files a [MediaDataSource] under a key, never reading
 * it. The frame itself is still the shadow's.
 */
@Implements(MediaMetadataRetriever::class)
class ShadowReadingRetriever : ShadowMediaMetadataRetriever() {
    @Implementation
    override fun setDataSource(source: MediaDataSource) {
        source.size
        super.setDataSource(source)
    }
}
