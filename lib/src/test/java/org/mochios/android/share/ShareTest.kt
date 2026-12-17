// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.share

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Sharing through the system share sheet: what other apps receive and what
 * Mochi's own destination reads apart; and that destination, Mochi in the
 * sheet, reading what it is handed and opening Feeds' new post or Chat's
 * choice of chat with it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp")
class ShareTest {

    @get:Rule
    val rule = createComposeRule()

    private val application = RuntimeEnvironment.getApplication()
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    /** The next activity started that [wanted] picks; the test's own host activity is passed over. */
    private fun started(wanted: (Intent) -> Boolean): Intent? {
        while (true) {
            val intent = shadowOf(application).nextStartedActivity ?: return null
            if (wanted(intent)) return intent
        }
    }

    /** What the system share sheet opened last was opened for. */
    private fun sheet(): Intent {
        val chooser = started { it.action == Intent.ACTION_CHOOSER }
        assertNotNull("the share sheet opens", chooser)
        return IntentCompat.getParcelableExtra(chooser!!, Intent.EXTRA_INTENT, Intent::class.java)!!
    }

    /** The app launch [deliver] made last. */
    private fun launched(): Intent = started { it.action == Intent.ACTION_VIEW }!!

    @Test
    fun `an item's words go before its address, a blank line between, and the address once`() {
        assertEquals("Stand-up\n\nhttps://here.example/e", shareMessage("Stand-up\n", "https://here.example/e"))
        assertEquals("https://here.example/e", shareMessage("", "https://here.example/e"))
        assertEquals("Stand-up", shareMessage(" Stand-up ", ""))
        assertEquals("See https://here.example/e", shareMessage("See https://here.example/e", "https://here.example/e"))
    }

    @Test
    fun `an item is shared by its words and address, which Mochi reads apart`() {
        share(activity, Shared(text = "Teapot\n£12.00\n\nA blue pot", url = "https://here.example/market/listings/l1"))
        val send = sheet()
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertEquals("Teapot\n£12.00\n\nA blue pot\n\nhttps://here.example/market/listings/l1", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Teapot", send.getStringExtra(Intent.EXTRA_TITLE))
        assertEquals("Teapot\n£12.00\n\nA blue pot", send.getStringExtra(EXTRA_WORDS))
        assertEquals("https://here.example/market/listings/l1", send.getStringExtra(EXTRA_ADDRESS))
    }

    @Test
    fun `a whole entity goes to other apps as its join link, and to Mochi by name and page`() {
        share(activity, Shared(text = "Books", url = "https://here.example/forums/fp1", link = "mochi://12D3KooWPeer/f1"))
        val send = sheet()
        assertEquals("mochi://12D3KooWPeer/f1", send.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals("Books", send.getStringExtra(EXTRA_WORDS))
        assertEquals("https://here.example/forums/fp1", send.getStringExtra(EXTRA_ADDRESS))
    }

    @Test
    fun `a share a view model readies opens the sheet`() {
        val shares = MutableSharedFlow<Shared>(extraBufferCapacity = 1)
        rule.setContent { ShareSheet(shares) }
        rule.waitForIdle()
        shares.tryEmit(Shared(text = "Recipes", url = "https://here.example/wikis/w1", link = "mochi://12D3KooWPeer/w1"))
        rule.waitForIdle()
        assertEquals("mochi://12D3KooWPeer/w1", sheet().getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun `the links carry the share's token alone`() {
        assertEquals("feeds/share?share=t1", feedShareLink("t1"))
        assertEquals("chat/share?share=t1", chatShareLink("t1"))
        assertEquals("chat/share", chatShareLink(""))
    }

    /** [uri] readable as [bytes], as another app's provider would serve it. */
    private fun served(uri: String, bytes: String): Uri {
        val image = Uri.parse(uri)
        shadowOf(application.contentResolver).registerInputStream(image, ByteArrayInputStream(bytes.toByteArray()))
        return image
    }

    /** Make [authorities] a provider of [owner], another app, guarded by [permission] when one is given. */
    private fun provider(owner: String, authorities: String, permission: String? = null) {
        val installed = ApplicationInfo().apply { packageName = owner }
        shadowOf(application.packageManager).installPackage(
            PackageInfo().apply {
                packageName = owner
                applicationInfo = installed
                providers = arrayOf(
                    ProviderInfo().apply {
                        authority = authorities
                        packageName = owner
                        name = Gallery::class.java.name
                        applicationInfo = installed
                        readPermission = permission
                    },
                )
            },
        )
    }

    // The gallery the tests share from: another app's provider, its files
    // served through the resolver ([served]).
    @Before
    fun gallery() {
        provider("com.example.photos", "photos.example")
    }

    @Test
    fun `a share is kept on disk by its token alone, so it outlives the process, and is taken once`() {
        // The source's name could climb out of the share's folder; it is never used.
        val image = served("content://photos.example/..%2F..%2Fevil.sh", "pixels")
        val token = kept(Shares.hold(application, Received("", images = listOf(image))))
        val held = File(Shares.folder(application), token)
        assertEquals(listOf("image-1"), held.list().orEmpty().toList())
        assertEquals("pixels", File(held, "image-1").readText())
        // Nothing of the share is kept in memory: a process started afresh
        // has only the token the link carries, and the disk.
        val taken = Shares.take(application, token)!!
        assertEquals(1, taken.images.size)
        assertEquals(File(Shares.folder(application), "$token.taken/image-1"), File(taken.images.single().path!!))
        assertEquals("pixels", File(Shares.folder(application), "$token.taken/image-1").readText())
        assertNull(Shares.take(application, token))
        assertEquals(Shares.Held.Empty, Shares.hold(application, Received("")))
        assertEquals(Shares.Held.Empty, Shares.hold(application, Received("", images = listOf(Uri.parse("content://photos.example/gone")))))
    }

    // Any app may share into this one, and each copy waits on the phone's
    // disk until the composer lets it go: a share past the most one may hold
    // is refused whole, and nothing of it is left.
    @Test
    fun `a share whose images come to more than the most a share holds is refused whole`() {
        val images = listOf(served("content://photos.example/1", "1234"), served("content://photos.example/2", "56789"))
        assertEquals("THE POINT", Shares.Held.Large, Shares.hold(application, Received("words", images = images), maximum = 8))
        assertEquals("nothing of it is kept", emptyList<String>(), Shares.folder(application).list().orEmpty().toList())
        val again = listOf(served("content://photos.example/3", "1234"), served("content://photos.example/4", "56789"))
        val token = kept(Shares.hold(application, Received("words", images = again), maximum = 9))
        assertEquals("CONTROL: at the most, it is kept", listOf("1234", "56789"), Shares.take(application, token)!!.images.map { uri -> File(uri.path!!).readText() })
    }

    @Test
    fun `a share too large to hold opens nothing`() {
        val image = served("content://photos.example/1", "pixels")
        assertEquals(Delivery.LARGE, deliver(activity, Received("Books", images = listOf(image)), Destination.FEED, maximum = 5))
        assertNull("THE POINT: no app is opened", started { it.action == Intent.ACTION_VIEW })
    }

    @Test
    fun `a share's words are kept beside its images, and come back with them`() {
        val image = served("content://photos.example/1", "pixels")
        val token = kept(Shares.hold(application, Received("Tea & cake\nat four", "https://here.example/e?a=1", listOf(image))))
        val taken = Shares.take(application, token)!!
        assertEquals("Tea & cake\nat four", taken.text)
        assertEquals("https://here.example/e?a=1", taken.url)
        assertEquals(1, taken.images.size)
        // Words alone are a share too, whose images are none.
        assertEquals(Taken("Lunch at one?"), Shares.take(application, kept(Shares.hold(application, Received("Lunch at one?")))))
    }

    @Test
    fun `images come back in the order shared, the tenth after the ninth`() {
        val images = (1..11).map { place -> served("content://photos.example/$place", "image $place") }
        val taken = Shares.take(application, kept(Shares.hold(application, Received("", images = images))))!!
        assertEquals((1..11).map { place -> "image $place" }, taken.images.map { uri -> File(uri.path!!).readText() })
    }

    @Test
    fun `a composer restored after its process ended reads its share again, and only its own`() {
        val token = kept(Shares.hold(application, Received("The garden", images = listOf(served("content://photos.example/1", "pixels")))))
        val first = Shares.take(application, token)
        assertNull("taken once", Shares.take(application, token))
        assertEquals("THE POINT", first, Shares.take(application, token, again = true))
        val other = kept(Shares.hold(application, Received("Not taken")))
        assertNull("a share no composer took is not read again", Shares.take(application, other, again = true))
        Shares.release(application, token)
        assertNull(Shares.take(application, token, again = true))
    }

    @Test
    fun `taken files go once the composer lets them go`() {
        val token = kept(Shares.hold(application, Received("", images = listOf(served("content://photos.example/1", "pixels")))))
        Shares.take(application, token)
        Shares.release(application, token)
        assertEquals(emptyList<String>(), Shares.folder(application).list().orEmpty().filter { it.startsWith(token) })
    }

    @Test
    fun `a token names no folder but a share`() {
        // The shares' folder exists, as it does once anything was shared, so a climb out of it resolves.
        Shares.folder(application).mkdirs()
        val secret = File(application.cacheDir, "secret").apply { mkdirs() }
        File(secret, "key").writeText("private")
        File(Shares.folder(application), "../secret.taken").mkdirs()
        assertNull(Shares.take(application, "../secret"))
        assertNull(Shares.take(application, "../secret", again = true))
        assertNull(Shares.take(application, "forged"))
        assertNull(Shares.take(application, null))
        assertTrue(File(secret, "key").exists())
    }

    @Test
    fun `a share left a day is cleared as the next one is taken`() {
        val old = kept(Shares.hold(application, Received("", images = listOf(served("content://photos.example/1", "old")))))
        val fresh = kept(Shares.hold(application, Received("", images = listOf(served("content://photos.example/2", "fresh")))))
        File(Shares.folder(application), old).setLastModified(System.currentTimeMillis() - Shares.KEPT - 60_000)
        assertEquals(1, Shares.take(application, fresh)?.images?.size)
        assertFalse(File(Shares.folder(application), old).exists())
        assertTrue(File(Shares.folder(application), "$fresh.taken").exists())
    }

    private fun send(type: String = "text/plain", setup: Intent.() -> Unit = {}): Intent =
        Intent(Intent.ACTION_SEND).apply {
            this.type = type
            setup()
        }

    @Test
    fun `text alone is shared as its words`() {
        assertEquals(Received("Lunch at one?"), received(application, send { putExtra(Intent.EXTRA_TEXT, " Lunch at one? ") }))
    }

    @Test
    fun `a page address alone is the address, its title the words`() {
        assertEquals(
            Received("", "https://news.example/a?b=1"),
            received(application, send { putExtra(Intent.EXTRA_TEXT, "https://news.example/a?b=1") }),
        )
        assertEquals(
            Received("A headline", "https://news.example/a"),
            received(application, send {
                putExtra(Intent.EXTRA_SUBJECT, "A headline")
                putExtra(Intent.EXTRA_TEXT, "https://news.example/a")
            }),
        )
    }

    @Test
    fun `a subject is the first line, unless the text holds it`() {
        assertEquals(
            Received("Minutes\nWe agreed on Tuesday."),
            received(application, send {
                putExtra(Intent.EXTRA_SUBJECT, "Minutes")
                putExtra(Intent.EXTRA_TEXT, "We agreed on Tuesday.")
            }),
        )
        assertEquals(
            Received("Minutes: we agreed on Tuesday."),
            received(application, send {
                putExtra(Intent.EXTRA_SUBJECT, "Minutes")
                putExtra(Intent.EXTRA_TEXT, "Minutes: we agreed on Tuesday.")
            }),
        )
        assertEquals(Received("Minutes"), received(application, send { putExtra(Intent.EXTRA_SUBJECT, "Minutes") }))
    }

    @Test
    fun `Mochi's own share is read by its words and address, not the join link`() {
        val shared = send {
            putExtra(Intent.EXTRA_TEXT, "mochi://12D3KooWPeer/f1")
            putExtra(EXTRA_WORDS, "Books")
            putExtra(EXTRA_ADDRESS, "https://here.example/forums/fp1")
        }
        assertEquals(Received("Books", "https://here.example/forums/fp1"), received(application, shared))
    }

    @Test
    fun `Mochi's own share keeps an address only when it is one web address`() {
        for (address in listOf("javascript:alert(1)", "file:///data/data/x", "https://here.example/a\nhttps://here.example/b", "Room 4")) {
            val shared = send {
                putExtra(EXTRA_WORDS, "Stand-up")
                putExtra(EXTRA_ADDRESS, address)
            }
            assertEquals("THE POINT: $address", Received("Stand-up"), received(application, shared))
        }
    }

    @Test
    fun `images are read from the stream or the streams, each once`() {
        val first = Uri.parse("content://photos.example/1")
        val second = Uri.parse("content://photos.example/2")
        val one = send("image/jpeg") { putExtra(Intent.EXTRA_STREAM, first) }
        assertEquals(Received("", images = listOf(first)), received(application, one))
        val many = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second))
            clipData = ClipData.newRawUri(null, first).apply { addItem(ClipData.Item(second)) }
            putExtra(Intent.EXTRA_TEXT, "The garden")
        }
        assertEquals(Received("The garden", images = listOf(first, second)), received(application, many))
    }

    /** The images [received] keeps of a share of [uris]. */
    private fun kept(vararg uris: String): List<Uri>? {
        val shared = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.map(Uri::parse)))
        }
        return received(application, shared)?.images
    }

    @Test
    fun `a file Mochi alone may read is never taken`() {
        val providers = application.packageManager.getPackageInfo(application.packageName, PackageManager.GET_PROVIDERS).providers.orEmpty()
        val own = providers.first().authority.split(';').first()
        assertEquals(
            listOf(Uri.parse("content://photos.example/1")),
            kept("content://$own/attachments/secret", "file:///data/data/x", "content://photos.example/1"),
        )
        // The resolver opens `0@<authority>` as Mochi's own provider; the package manager finds no provider of that name.
        assertNull("THE POINT", kept("content://0@$own/attachments/secret"))
        assertNull("a provider nobody answers to is nobody's", kept("content://nowhere.example/1"))
    }

    @Test
    fun `a file Mochi may read only by its own permission is never taken`() {
        provider("com.android.providers.contacts", "contacts;com.android.contacts", Manifest.permission.READ_CONTACTS)
        shadowOf(application).grantPermissions(Manifest.permission.READ_CONTACTS)
        assertNull("THE POINT", kept("content://com.android.contacts/contacts/1/photo"))
        assertEquals(listOf(Uri.parse("content://photos.example/1")), kept("content://photos.example/1"))
    }

    @Test
    fun `a share with nothing in it, or not a share, is not read`() {
        assertNull(received(application, send()))
        assertNull(received(application, send("text/plain") { putExtra(Intent.EXTRA_TEXT, "  ") }))
        assertNull(received(application, Intent(Intent.ACTION_VIEW).apply { putExtra(Intent.EXTRA_TEXT, "Hi") }))
    }

    /** The link the launch [intent] carries, from its nonce-gated notification URI. */
    private fun link(intent: Intent): String {
        val part = intent.data!!.encodedSchemeSpecificPart
        assertTrue(part, part.startsWith("notification?"))
        val query = part.substringAfter('?').split('&').associate { pair -> pair.substringBefore('=') to Uri.decode(pair.substringAfter('=')) }
        assertTrue("a nonce gates it", query["nonce"].orEmpty().isNotEmpty())
        return query.getValue("link")
    }

    /** The token of a share [hold][Shares.hold] kept. */
    private fun kept(held: Shares.Held): String = (held as Shares.Held.Kept).token

    /** The share's token the [link] carries. */
    private fun token(link: String): String = Uri.parse("mochi:/$link").getQueryParameter("share").orEmpty()

    @Test
    fun `Post to a feed opens Feeds' new post in Feeds, with the words, the address and the images`() {
        val image = served("content://photos.example/1", "pixels")
        assertEquals(Delivery.OPENED, deliver(activity, Received("Books", "https://here.example/forums/fp1", listOf(image)), Destination.FEED))
        val started = launched()
        assertEquals("${application.packageName}.MochiFeedsLauncher", started.component?.className)
        assertEquals("mochi", started.data?.scheme)
        val link = link(started)
        val token = token(link)
        assertEquals(feedShareLink(token), link)
        // The images were copied while the grant lasted: the composer reads this app's own copies.
        assertNull(started.clipData)
        val taken = Shares.take(application, token)!!
        assertEquals("Books", taken.text)
        assertEquals("https://here.example/forums/fp1", taken.url)
        assertEquals(1, taken.images.size)
    }

    @Test
    fun `Send in a chat opens Chat's choice of chat, and text alone grants nothing`() {
        assertEquals(Delivery.OPENED, deliver(activity, Received("Lunch at one?"), Destination.CHAT))
        val started = launched()
        assertEquals("${application.packageName}.MochiChatLauncher", started.component?.className)
        val link = link(started)
        assertEquals(chatShareLink(token(link)), link)
        assertEquals(Taken("Lunch at one?"), Shares.take(application, token(link)))
        assertNull(started.clipData)
        assertEquals(0, started.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test
    fun `a long share's words wait on disk, and the launch carries its token alone`() {
        val words = "長".repeat(100_000)
        assertEquals(Delivery.OPENED, deliver(activity, Received(words, "https://here.example/e"), Destination.FEED))
        val started = launched()
        assertTrue("THE POINT: ${started.dataString?.length}", started.dataString!!.length < 200)
        assertEquals(Taken(words, "https://here.example/e"), Shares.take(application, token(link(started))))
    }

    @Test
    fun `the chooser offers a feed and a chat`() {
        val chosen = mutableListOf<Destination>()
        rule.setContent {
            ShareChooser(onFeed = { chosen += Destination.FEED }, onChat = { chosen += Destination.CHAT }, onDismiss = {})
        }
        rule.onNodeWithText(application.getString(R.string.share_feed)).performClick()
        rule.onNodeWithText(application.getString(R.string.share_chat)).performClick()
        rule.waitForIdle()
        assertEquals(listOf(Destination.FEED, Destination.CHAT), chosen)
    }
}

/**
 * Another app's provider, as the resolver makes one for an authority the
 * package manager names. The files it serves are registered with the
 * resolver, which hands them out before asking it.
 */
internal class Gallery : ContentProvider() {
    override fun onCreate() = true

    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, arguments: Array<out String>?, order: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, arguments: Array<out String>?) = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, arguments: Array<out String>?) = 0
}
