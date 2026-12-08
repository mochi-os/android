// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.android.api.OwnedAddress
import org.mochios.android.model.Attachment

class LinksTest {

    @Test
    fun `web schemes are accepted`() {
        assertTrue(isWebUrl("https://example.org/a?b=c"))
        assertTrue(isWebUrl("http://example.org"))
    }

    @Test
    fun `scheme match is case-insensitive`() {
        assertTrue(isWebUrl("HTTPS://example.org"))
        assertTrue(isWebUrl("Http://example.org"))
    }

    @Test
    fun `non-web schemes are refused`() {
        assertFalse(isWebUrl("tel:+15551234567"))
        assertFalse(isWebUrl("file:///data/data/org.mochios.mochi/x"))
        assertFalse(isWebUrl("javascript:alert(1)"))
        assertFalse(isWebUrl("intent://x#Intent;package=evil;end"))
        assertFalse(isWebUrl("mochi:/feed"))
        assertFalse(isWebUrl("content://provider/x"))
    }

    @Test
    fun `scheme is judged before the first colon, not by substring`() {
        // A web URL later in the string must not rescue a hostile scheme.
        assertFalse(isWebUrl("javascript:void(0)//https://example.org"))
        assertFalse(isWebUrl("intent://https://example.org"))
    }

    @Test
    fun `an e-mail link is told by its scheme, and only by its scheme`() {
        assertTrue(isMailUrl("mailto:ada@example.org"))
        assertTrue(isMailUrl("MAILTO:ada@example.org"))
        assertFalse(isMailUrl("https://example.org/mailto:ada@example.org"))
        assertFalse(isMailUrl("tel:+15551234567"))
        assertFalse(isMailUrl("ada@example.org"))
        // A mail link is not a web link: webUri's callers keep refusing it.
        assertFalse(isWebUrl("mailto:ada@example.org"))
    }

    @Test
    fun `relative and malformed input is refused`() {
        // No scheme at all — a relative path must not launch.
        assertFalse(isWebUrl("attachments/abc"))
        assertFalse(isWebUrl(""))
    }

    @Test
    fun `a profile links web pages and XMPP addresses, nothing else`() {
        assertTrue(isProfileUrl("https://mastodon.social/@ada"))
        assertTrue(isProfileUrl("xmpp:ada@example.org"))
        assertTrue(isProfileUrl("XMPP:ada@example.org"))
        assertFalse(isProfileUrl("http://example.org"))
        assertFalse(isProfileUrl("javascript:alert(1)"))
        assertFalse(isProfileUrl("intent://x#Intent;package=evil;end"))
        assertFalse(isProfileUrl(""))
    }

    // A peer's id in an asset address on the user's server, which the image
    // request reaches with the session and the token of the app its path names.
    @Test
    fun `a segment escapes whatever would leave it`() {
        assertEquals("p1%3Fx%3D1%26y", segment("p1?x=1&y"))
        assertEquals("a%23b%25c%20d", segment("a#b%c d"))
        assertEquals("%C3%A9t%C3%A9", segment("été"))
    }

    @Test
    fun `a segment keeps an ordinary id as it is`() {
        assertEquals("1ab2c3d4e5f6a7b8c9d0e1f2a3b4c5d6", segment("1ab2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"))
        assertEquals("Az09-._~", segment("Az09-._~"))
    }

    // The server splits the escaped path before it decodes each segment, so an
    // escaped slash stays in its segment: ../../people/-/remove names nothing.
    @Test
    fun `a segment keeps a slash inside itself`() {
        assertEquals("..%2F..%2Fpeople%2F-%2Fremove%3Fx%3D1", segment("../../people/-/remove?x=1"))
        assertEquals("members%2Fsomeone", segment("members/someone"))
        assertEquals("%2F", segment("/"))
        assertEquals("https%3A%2F%2Fexample.org%2Fusers%2Fu", segment("https://example.org/users/u"))
    }

    // Escaping leaves a dot alone and the URL resolves dot segments away, so
    // revision/../asset/avatar would ask for the parent's asset/avatar.
    @Test
    fun `no segment carries a dot segment or nothing`() {
        assertNull(segment(""))
        assertNull(segment("."))
        assertNull(segment(".."))
    }

    @Test
    fun `an attachment's address is its entity's route, with the variant after it`() {
        val id = "019a2b3c4d5e6f708192a3b4c5d6e7f8"
        assertEquals("/feeds/f1/-/attachments/$id", attachmentAddress("feeds", "f1", id)?.address)
        assertEquals("/forums/f1/-/attachments/$id/thumbnail", attachmentAddress("forums", "f1", id, "thumbnail")?.address)
        assertEquals("/chat/c1/-/attachments/$id/preview", attachmentAddress("chat", "c1", id, "preview")?.address)
    }

    // Attachment ids and entity ids reach the phone from other servers, in a
    // remote view; the image request carries the session and the token of
    // whatever app the path names.
    @Test
    fun `an attachment id cannot point the address at another action`() {
        assertEquals(
            "/feeds/f1/-/attachments/..%2F..%2F..%2F..%2Fpeople%2F-%2Fx%3Fy%3D1",
            attachmentAddress("feeds", "f1", "../../../../people/-/x?y=1")?.address,
        )
        assertEquals("/feeds/f1/-/attachments/a%2Fb", attachmentAddress("feeds", "f1", "a/b")?.address)
        assertNull(attachmentAddress("feeds", "f1", ".."))
        assertNull(attachmentAddress("feeds", "f1", "."))
        assertNull(attachmentAddress("feeds", "f1", ""))
        assertEquals("/feeds/f1/-/attachments/a1%3Fx%3D1/thumbnail", attachmentAddress("feeds", "f1", "a1?x=1", "thumbnail")?.address)
        assertEquals("/feeds/f1/-/attachments/a1%23y", attachmentAddress("feeds", "f1", "a1#y")?.address)
    }

    @Test
    fun `an entity id cannot point the address at another action`() {
        assertEquals("/feeds/..%2Fpeople/-/attachments/a1", attachmentAddress("feeds", "../people", "a1")?.address)
        assertNull(attachmentAddress("feeds", "..", "a1"))
        assertNull(attachmentAddress("feeds", "", "a1"))
        assertEquals("/feeds/f%3Fx/-/attachments/a1", attachmentAddress("feeds", "f?x", "a1")?.address)
    }

    @Test
    fun `an attachment with no address is left out, and one the server addressed stays`() {
        val plain = Attachment(id = "a1")
        val pathed = Attachment(id = "../../people/-/x")
        val dotted = Attachment(id = "..")
        val given = Attachment(id = "..", url = "/feeds/f1/-/attachments/a9")
        assertEquals(listOf(plain, pathed, given), addressed(listOf(plain, pathed, dotted, given), "feeds", "f1"))
        assertEquals(listOf(given), addressed(listOf(plain, pathed, given), "feeds", ".."))
    }

    // An attachment's address from the server is promoted to the app's own
    // only when it is one; another host's goes as a String, without a
    // credential, and anything else gives way to the address the app builds.
    @Test
    fun `an attachment's model is its own address, another host's URL or the built one`() {
        val built = OwnedAddress.of("/feeds/f1/-/attachments/a1")
        assertEquals(OwnedAddress.of("/feeds/f1/-/attachments/a2"), attachmentModel("/feeds/f1/-/attachments/a2", built))
        assertEquals("https://source.example/a.jpg", attachmentModel("https://source.example/a.jpg", built))
        assertEquals(built, attachmentModel("file:///data/data/x", built))
        assertEquals(built, attachmentModel("/feeds/../settings/-/x", built))
        assertEquals(built, attachmentModel(null, built))
    }
}
