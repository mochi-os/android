// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.intercept.Interceptor
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.ImageResult
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.AssetHttpModule
import org.mochios.android.api.OWNED
import org.mochios.android.api.OwnedAddress
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * The image loader as the app builds it, through the asset client: an image
 * named by one of the app's own addresses, an [OwnedAddress], goes to the
 * server with a credential, and anything else - an absolute URL on the user's
 * server or not, or a server-relative String - goes without, since a peer may
 * have chosen it. Only the type marks an address as the app's own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnedInterceptorTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: MockWebServer
    private lateinit var loader: ImageLoader

    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            listOf(Cookie.Builder().domain(url.host).path("/").name("session").value("s3cret").build())
    }

    private lateinit var session: SessionManager

    private fun origin() = server.url("/").toString().trimEnd('/')

    /** [identity] on the server, as [SessionManager.account] names it. */
    private fun account(identity: String) = "$identity ${origin()}"

    @Before
    fun begin() {
        FakeKeystore.install()
        server = MockWebServer().apply { start() }
        session = SessionManager(context)
        runBlocking { session.setServerUrl(origin()) }
        val client = AssetHttpModule.assetClient(server = ::origin, token = { app -> "token-$app" }, asset = { null }, jar = jar, account = { session.account.value })
        loader = ImageLoader.Builder(context)
            .components {
                add(OwnedInterceptor(session))
                add(OwnedAddressMapper(session))
                add(RelativeAssetUrlMapper(session))
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
            }
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }

    @After
    fun end() = server.shutdown()

    private fun load(data: Any): RecordedRequest {
        server.enqueue(MockResponse().setBody("not an image"))
        runBlocking { loader.execute(ImageRequest.Builder(context).data(data).build()) }
        return server.takeRequest(5, TimeUnit.SECONDS)!!
    }

    @Test
    fun `an own address goes with the session and its app's token`() {
        val recorded = load(OwnedAddress.of("/feeds/1abc/-/attachments/9")!!)
        assertEquals("/feeds/1abc/-/attachments/9", recorded.path)
        assertEquals("Bearer token-feeds", recorded.getHeader("Authorization"))
        assertEquals("session=s3cret", recorded.getHeader("Cookie"))
        assertNull("the mark never leaves the phone", recorded.getHeader(OWNED))
    }

    @Test
    fun `an absolute URL naming an own file is not answered from what the session fetched`() {
        // With an account known, so the session's copy is cached at all.
        runBlocking { session.saveSession("s3cret", "alice", origin()) }
        val directory = java.io.File(context.cacheDir, "owned-" + System.nanoTime())
        val cached = ImageLoader.Builder(context)
            .components {
                add(OwnedInterceptor(session))
                add(OwnedAddressMapper(session))
                add(RelativeAssetUrlMapper(session))
                add(OkHttpNetworkFetcherFactory(callFactory = { AssetHttpModule.assetClient(server = ::origin, token = { "token-$it" }, asset = { null }, jar = jar, account = { session.account.value }) }))
            }
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).build() }
            .build()
        repeat(2) { server.enqueue(MockResponse().setHeader("Cache-Control", "max-age=3600").setBody("private")) }
        runBlocking { cached.execute(ImageRequest.Builder(context).data(OwnedAddress.of("/feeds/1abc/-/attachments/9")!!).build()) }
        assertEquals("session=s3cret", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("Cookie"))
        runBlocking { cached.execute(ImageRequest.Builder(context).data(origin() + "/feeds/1abc/-/attachments/9").build()) }
        val again = server.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull("THE POINT: the absolute URL is asked for itself, not served the session's copy", again)
        assertNull(again!!.getHeader("Cookie"))
        directory.deleteRecursively()
    }

    @Test
    fun `an absolute URL on the user's server goes without either`() {
        val recorded = load(origin() + "/settings/-/account/delete?confirm=1")
        assertEquals("/settings/-/account/delete?confirm=1", recorded.path)
        assertNull("THE POINT: no token for the action the URL names", recorded.getHeader("Authorization"))
        assertNull("THE POINT: and no session", recorded.getHeader("Cookie"))
    }

    // A field another server chose and the app passed on as it stands: the
    // String reaches the server, but as an anonymous request.
    @Test
    fun `a server-relative String goes without either`() {
        val recorded = load("/settings/-/account/delete?confirm=1")
        assertEquals("/settings/-/account/delete?confirm=1", recorded.path)
        assertNull("THE POINT: only the type marks an address as the app's own", recorded.getHeader("Authorization"))
        assertNull("THE POINT: and no session", recorded.getHeader("Cookie"))
    }

    // One account's load, then another's after it is signed in: each is filed
    // under its own account, so the second is asked for again rather than
    // answered with what the first fetched.
    @Test
    fun `what one account fetched is not served to another`() {
        val directory = java.io.File(context.cacheDir, "accounts-" + System.nanoTime())
        val requests = mutableListOf<ImageRequest>()
        val cached = ImageLoader.Builder(context)
            .components {
                add(OwnedInterceptor(session))
                add(
                    object : Interceptor {
                        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                            requests += chain.request
                            return chain.proceed()
                        }
                    }
                )
                add(OwnedAddressMapper(session))
                add(OkHttpNetworkFetcherFactory(callFactory = { AssetHttpModule.assetClient(server = ::origin, token = { "token-$it" }, asset = { null }, jar = jar, account = { session.account.value }) }))
            }
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCache { DiskCache.Builder().directory(directory.toOkioPath()).build() }
            .build()
        val address = OwnedAddress.of("/feeds/1abc/-/attachments/9")!!
        repeat(2) { server.enqueue(MockResponse().setHeader("Cache-Control", "max-age=3600").setBody("private")) }

        runBlocking { session.saveSession("first", "alice", origin()) }
        runBlocking { cached.execute(ImageRequest.Builder(context).data(address).build()) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        runBlocking { session.saveSession("second", "bob", origin()) }
        runBlocking { cached.execute(ImageRequest.Builder(context).data(address).build()) }
        assertNotNull("THE POINT: asked for again, not served the other account's copy", server.takeRequest(5, TimeUnit.SECONDS))

        val accounts = listOf(account("alice"), account("bob"))
        assertEquals(accounts, requests.map { request -> request.memoryCacheKeyExtras[OWNED] })
        assertEquals(accounts.map { account -> ownedKey(account, address.address) }, requests.map { request -> request.diskCacheKey })
        assertEquals("each is made for its own account", accounts, requests.map { request -> request.httpHeaders[OWNED] })
        directory.deleteRecursively()
    }

    // From a sign-in until the account is read, or for a run whose read
    // failed: sessions whose account is not known cannot be told apart.
    @Test
    fun `with no account known what a credential fetched is not cached`() {
        val requests = mutableListOf<ImageRequest>()
        val recording = ImageLoader.Builder(context)
            .components {
                add(OwnedInterceptor(session))
                add(
                    object : Interceptor {
                        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                            requests += chain.request
                            return chain.proceed()
                        }
                    }
                )
                add(OwnedAddressMapper(session))
            }
            .build()
        runBlocking { session.saveSession("unbound", origin = origin()) }
        runBlocking { recording.execute(ImageRequest.Builder(context).data(OwnedAddress.of("/feeds/1abc/-/attachments/9")!!).build()) }
        val request = requests.single()
        assertEquals("THE POINT: not read from or written to memory", CachePolicy.DISABLED, request.memoryCachePolicy)
        assertEquals("THE POINT: nor disk", CachePolicy.DISABLED, request.diskCachePolicy)
        assertEquals("made for no account", "", request.httpHeaders[OWNED])
    }

    // The frame's key and the credential its clip is read with name the
    // account the load was made for, read once.
    @Test
    fun `an own clip's frame is loaded for the account signed in`() {
        val requests = mutableListOf<ImageRequest>()
        val recording = ImageLoader.Builder(context)
            .components {
                add(OwnedInterceptor(session))
                add(
                    object : Interceptor {
                        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                            requests += chain.request
                            return chain.proceed()
                        }
                    }
                )
            }
            .build()
        val clip = VideoFrame.of(OwnedAddress.of("/feeds/1abc/-/attachments/9")!!)
        runBlocking { session.saveSession("first", "alice", origin()) }
        runBlocking { recording.execute(ImageRequest.Builder(context).data(clip).build()) }
        runBlocking { recording.execute(ImageRequest.Builder(context).data(VideoFrame("https://elsewhere.example/clip.mp4")).build()) }
        assertEquals("THE POINT", clip.under(account("alice")), requests[0].data)
        assertEquals("a clip no account's own is left as it is", VideoFrame("https://elsewhere.example/clip.mp4"), requests[1].data)
    }
}
