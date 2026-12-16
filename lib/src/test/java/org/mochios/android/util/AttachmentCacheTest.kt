// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.OWNED
import org.mochios.android.api.OwnedAddress
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.mochios.android.model.Attachment
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

/**
 * What the opener keeps on the device: the files it downloads and stages are
 * bounded by age while an account stays signed in, gone when it signs out,
 * and a file the FileProvider will not serve is a failure to report, not a
 * crash.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AttachmentCacheTest {
    private val context = RuntimeEnvironment.getApplication()
    private val dir = File(context.cacheDir, "attachments")
    private val day = 24L * 60 * 60 * 1000

    // The provider holds each authority's roots for the life of the process,
    // and each test has a cache directory of its own.
    @Before
    fun begin() {
        ReflectionHelpers.getStaticField<HashMap<*, *>>(FileProvider::class.java, "sCache").clear()
    }

    private fun file(path: String, age: Long, now: Long): File =
        File(dir, path).apply {
            parentFile?.mkdirs()
            writeText("x")
            setLastModified(now - age)
        }

    @Test
    fun `files older than a week are pruned, newer ones kept`() {
        val now = System.currentTimeMillis()
        val old = file("old.pdf", 8 * day, now)
        val shared = file("shared/old.pdf", 8 * day, now)
        val account = file(AttachmentOpener.holder(dir, "alice").name + "/old.pdf", 8 * day, now)
        val bytes = file("bytes/copy/old.pdf", 8 * day, now)
        val staged = file("shared/copy/old.pdf", 8 * day, now)
        val fresh = file("fresh.pdf", day, now)
        val kept = file("bytes/kept/fresh.pdf", day, now)
        val sharing = file("shared/kept/fresh.pdf", day, now)
        AttachmentOpener.prune(dir, now)
        assertFalse(old.exists())
        assertFalse("the shared copies too", shared.exists())
        assertFalse("and each account's", account.exists())
        assertFalse("and the bytes handed in", bytes.exists())
        assertFalse("with the directory each was kept apart in", bytes.parentFile!!.exists())
        assertFalse(staged.exists())
        assertFalse("THE POINT: and the directory each share was staged in", staged.parentFile!!.exists())
        assertTrue(fresh.exists())
        assertTrue(kept.exists())
        assertTrue(sharing.exists())
    }

    // Left empty by a share that failed before its copy was written, or by a
    // process that died between the two.
    @Test
    fun `an old empty directory a share was staged in is pruned`() {
        val now = System.currentTimeMillis()
        val old = File(dir, "shared/old").apply { mkdirs(); setLastModified(now - 8 * day) }
        val made = File(dir, "shared/made").apply { mkdirs() }
        AttachmentOpener.prune(dir, now)
        assertFalse("THE POINT", old.exists())
        assertTrue("one made since may be about to be written in", made.exists())
    }

    // A recipient's grant names the staged copy's path, which the provider
    // resolves on every read, for as long as the recipient holds it.
    @Test
    fun `a share of the same name later is not read through an earlier grant`() {
        dir.deleteRecursively()
        Robolectric.setupContentProvider(AttachmentFileProvider::class.java)
        fun shared(text: String): Uri {
            val source = File(dir, "$text.pdf").apply { parentFile?.mkdirs(); writeText(text) }
            assertTrue(runBlocking { AttachmentOpener.share(context, AttachmentOpener.UnopenedFile(source, "report.pdf", "application/pdf")) })
            val chooser = shadowOf(context).nextStartedActivity
            val send = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)!!
            return IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java)!!
        }
        fun read(uri: Uri): String = context.contentResolver.openInputStream(uri)!!.use { input -> input.readBytes().decodeToString() }
        val first = shared("alice")
        val second = shared("bob")
        assertEquals("THE POINT: the first recipient still reads the copy shared with it", "alice", read(first))
        assertEquals("bob", read(second))
    }

    @Test
    fun `a name of dots alone is not taken as a file name`() {
        assertEquals("THE POINT", listOf("download", "download"), listOf(".", "..").map { name -> AttachmentOpener.safeName(name) })
        assertEquals("report.pdf", AttachmentOpener.safeName("report.pdf"))
        assertEquals("...", AttachmentOpener.safeName("..."))
        assertEquals("download", AttachmentOpener.safeName(""))
    }

    // A market asset fetched for one account, written after another signed
    // in and fetched one of the same name.
    @Test
    fun `bytes handed in under one name are each kept apart`() {
        val first = AttachmentOpener.cacheBytes(context, "asset.pdf", "alice".toResponseBody())
        val second = AttachmentOpener.cacheBytes(context, "asset.pdf", "bob".toResponseBody())
        assertEquals("THE POINT", "alice", first.readText())
        assertEquals("bob", second.readText())
        assertEquals("asset.pdf", AttachmentOpener.unopened(second, null).name)
    }

    // A download an account switch raced, or one left by a process that died
    // before the switch forgot it, is the last account's.
    @Test
    fun `a copy one account downloaded is not handed to another`() {
        val server = MockWebServer()
        server.start()
        try {
            val client = OkHttpClient()
            val attachment = Attachment(id = "9", name = "report.pdf", size = 5)
            val address = server.url("/feeds/1abc/-/attachments/9").toString()
            dir.deleteRecursively()
            server.enqueue(MockResponse().setBody("alice"))
            val first = AttachmentOpener.download(dir, client, server.url("/").toString(), "alice", address, attachment)
            assertEquals("alice", first.readText())
            assertEquals("kept for the same account", first, AttachmentOpener.download(dir, client, server.url("/").toString(), "alice", address, attachment))
            assertEquals(1, server.requestCount)

            server.enqueue(MockResponse().setBody("bobby"))
            val second = AttachmentOpener.download(dir, client, server.url("/").toString(), "bob", address, attachment)
            assertEquals("THE POINT: asked for again", 2, server.requestCount)
            assertEquals("bobby", second.readText())
            assertEquals("alice", first.readText())
        } finally {
            server.shutdown()
        }
    }

    // From a sign-in until the account is read, or for a run whose read
    // failed: the sessions whose account is not known cannot be told apart.
    @Test
    fun `with no account known a download is not reused`() {
        val server = MockWebServer()
        server.start()
        try {
            val attachment = Attachment(id = "9", name = "report.pdf", size = 5)
            val address = server.url("/feeds/1abc/-/attachments/9").toString()
            dir.deleteRecursively()
            server.enqueue(MockResponse().setBody("first"))
            server.enqueue(MockResponse().setBody("other"))
            AttachmentOpener.download(dir, OkHttpClient(), server.url("/").toString(), null, address, attachment)
            val again = AttachmentOpener.download(dir, OkHttpClient(), server.url("/").toString(), null, address, attachment)
            assertEquals("THE POINT: asked for again", 2, server.requestCount)
            assertEquals("other", again.readText())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `an account's downloads are filed where no account can name another's`() {
        val alice = AttachmentOpener.holder(dir, "alice")
        assertEquals(dir, alice.parentFile)
        assertTrue("the account is not handed to a viewer in the path", "alice" !in alice.name)
        assertTrue(alice != AttachmentOpener.holder(dir, "bob"))
        assertEquals(dir, AttachmentOpener.holder(dir, "..").parentFile)
        assertTrue(AttachmentOpener.holder(dir, "..").name.matches(Regex("[0-9a-f]{32}")))
        assertEquals(File(dir, "none"), AttachmentOpener.holder(dir, null))
    }

    @Test
    fun `forgetting deletes everything downloaded and staged`() {
        val now = System.currentTimeMillis()
        file("a.pdf", 0, now)
        file("shared/a.pdf", 0, now)
        AttachmentOpener.forget(context)
        assertFalse(dir.exists())
    }

    @Test
    fun `a file the provider refuses fails instead of crashing`() {
        val outside = File(context.filesDir, "outside.pdf").apply { writeText("x") }
        assertEquals(AttachmentOpener.OpenResult.FAILED, AttachmentOpener.launch(context, outside, "application/pdf"))
    }

    // A market asset is named by its seller: named as one of the directories
    // the downloads and the shared copies go in, it took its place.
    @Test
    fun `bytes handed in under any name leave the other copies their directories`() {
        val server = MockWebServer()
        server.start()
        try {
            dir.deleteRecursively()
            val alice = AttachmentOpener.holder(dir, "alice").name
            val written = listOf("shared", "none", alice).map { name -> AttachmentOpener.cacheBytes(context, name, "seller".toResponseBody()) }
            val attachment = Attachment(id = "9", name = "report.pdf", size = 5)
            val address = server.url("/feeds/1abc/-/attachments/9").toString()
            server.enqueue(MockResponse().setBody("alice"))
            server.enqueue(MockResponse().setBody("nobody"))
            assertEquals("THE POINT", "alice", AttachmentOpener.download(dir, OkHttpClient(), server.url("/").toString(), "alice", address, attachment).readText())
            assertEquals("THE POINT", "nobody", AttachmentOpener.download(dir, OkHttpClient(), server.url("/").toString(), null, address, attachment).readText())
            val unopened = AttachmentOpener.UnopenedFile(File(dir, "x.pdf").apply { writeText("x") }, "x.pdf", "application/pdf")
            assertTrue("THE POINT", runBlocking { AttachmentOpener.share(context, unopened) })
            assertEquals("the bytes are still where they were written", "seller", written.first().readText())
        } finally {
            server.shutdown()
        }
    }

    // Another account signed in while the copy was downloaded: the copy offered
    // to save or share is still the one the open wrote.
    @Test
    fun `the copy offered when no app opens it is the one downloaded`() {
        FakeKeystore.install()
        val server = MockWebServer()
        server.start()
        try {
            dir.deleteRecursively()
            val origin = server.url("/").toString()
            val session = SessionManager(context)
            runBlocking {
                session.signOut(session.occupant().session)
                session.setServerUrl(origin)
                session.saveSession("s1", "alice", origin)
            }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    runBlocking { session.saveSession("s2", "bob", origin) }
                    return MockResponse().setBody("alice")
                }
            }
            shadowOf(context).checkActivities(true)
            val attachment = Attachment(id = "9", name = "report.pdf", type = "application/pdf", size = 5)
            val outcome = runBlocking { AttachmentOpener.open(context, dir, OkHttpClient(), session, OwnedAddress.of("/feeds/1abc/-/attachments/9")!!, attachment) }
            assertEquals(AttachmentOpener.OpenResult.NO_APP, outcome.result)
            val file = outcome.unopened!!.file
            assertTrue("THE POINT: the copy written", file.exists())
            assertEquals("THE POINT", "alice", file.readText())
            assertEquals("report.pdf", outcome.unopened.name)
        } finally {
            server.shutdown()
        }
    }

    /** Opens [attachment] from a server answering with [headers], where no app can view it, for the copy offered instead. */
    private fun unopened(attachment: Attachment, vararg headers: Pair<String, String>): AttachmentOpener.UnopenedFile {
        FakeKeystore.install()
        val server = MockWebServer()
        server.start()
        try {
            dir.deleteRecursively()
            val origin = server.url("/").toString()
            val session = SessionManager(context)
            runBlocking {
                session.signOut(session.occupant().session)
                session.setServerUrl(origin)
                session.saveSession("s1", "alice", origin)
            }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    headers.fold(MockResponse().setBody("minutes")) { response, (name, value) -> response.setHeader(name, value) }
            }
            shadowOf(context).checkActivities(true)
            val outcome = runBlocking { AttachmentOpener.open(context, dir, OkHttpClient(), session, OwnedAddress.of("/wikis/1abc/-/attachments/9")!!, attachment) }
            assertEquals(AttachmentOpener.OpenResult.NO_APP, outcome.result)
            return outcome.unopened!!
        } finally {
            server.shutdown()
        }
    }

    // A page's link names its file by the link's words, with no type: the
    // response says what it is.
    @Test
    fun `a file known only by a link's words is typed as the server answers it, and named with its extension`() {
        val copy = unopened(Attachment(id = "9", name = "the minutes"), "Content-Type" to "application/pdf", "Content-Disposition" to "inline")
        assertEquals("THE POINT: opened as what it is", "application/pdf", copy.mime)
        assertEquals("THE POINT: kept with an extension", "the minutes.pdf", copy.name)
        assertTrue(copy.file.name.endsWith(".pdf"))
        assertEquals("minutes", copy.file.readText())
    }

    @Test
    fun `a file known only by a link's words takes the name the server gives it`() {
        val copy = unopened(
            Attachment(id = "9", name = "download"),
            "Content-Type" to "application/pdf",
            "Content-Disposition" to "attachment; filename=\"plan.pdf\"; filename*=UTF-8''r%C3%A9sum%C3%A9.pdf",
        )
        assertEquals("résumé.pdf", copy.name)
        assertEquals("application/pdf", copy.mime)
    }

    @Test
    fun `a type a viewer may not be handed lends no extension`() {
        val copy = unopened(Attachment(id = "9", name = "setup"), "Content-Type" to "application/vnd.android.package-archive")
        assertEquals(OPAQUE_MIME, copy.mime)
        assertEquals("setup", copy.name)
    }

    @Test
    fun `an attachment with a type of its own keeps its name and type`() {
        val copy = unopened(
            Attachment(id = "9", name = "report", type = "text/plain"),
            "Content-Type" to "application/pdf",
            "Content-Disposition" to "attachment; filename=\"other.pdf\"",
        )
        assertEquals("report", copy.name)
        assertEquals("text/plain", copy.mime)
    }

    @Test
    fun `a disposition's file name is read quoted, bare or encoded`() {
        assertEquals("a b.pdf", AttachmentOpener.dispositionName("attachment; filename=\"a b.pdf\""))
        assertEquals("plain.txt", AttachmentOpener.dispositionName("attachment; filename=plain.txt"))
        assertEquals("say \"hi\".txt", AttachmentOpener.dispositionName("attachment; filename=\"say \\\"hi\\\".txt\""))
        assertEquals("semi;colon.txt", AttachmentOpener.dispositionName("attachment; filename=\"semi;colon.txt\""))
        assertEquals("€ rates.pdf", AttachmentOpener.dispositionName("attachment; filename*=UTF-8''%E2%82%AC%20rates.pdf; filename=\"rates.pdf\""))
        assertEquals("1+1.txt", AttachmentOpener.dispositionName("attachment; filename*=UTF-8'en'1+1.txt"))
        assertEquals("", AttachmentOpener.dispositionName("attachment"))
    }

    // The asset client sends the credential only for the account the mark names.
    @Test
    fun `an own attachment is asked for as the account signed in`() {
        val own = AttachmentOpener.downloadRequest(OwnedAddress.of("/feeds/1abc/-/attachments/9")!!, "https://mochi.example", "alice")
        assertEquals("https://mochi.example/feeds/1abc/-/attachments/9", own.url.toString())
        assertEquals("THE POINT", "alice", own.header(OWNED))
        val other = AttachmentOpener.downloadRequest("https://elsewhere.example/a.pdf", "https://mochi.example", "alice")
        assertNull("another address is not marked", other.header(OWNED))
    }
}
