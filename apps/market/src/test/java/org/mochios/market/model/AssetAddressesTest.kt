// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Photo and user ids reach the phone from other servers, and an image request
 * carries the session and the token of whatever app its path names.
 */
class AssetAddressesTest {

    @Test
    fun `a photo is the market's photo route, with the variant after it`() {
        assertEquals("/market/-/photo/p1", photoAddress("p1")?.address)
        assertEquals("/market/-/photo/p1/thumbnail", photoAddress("p1", "thumbnail")?.address)
        assertEquals("/market/-/photo/owned/p1/thumbnail", photoAddress("p1", "thumbnail", owned = true)?.address)
    }

    @Test
    fun `a photo id cannot point the address at another action`() {
        for (hostile in listOf("..", ".", "")) {
            assertNull(photoAddress(hostile))
            assertNull(photoAddress(hostile, "thumbnail"))
            assertNull(photoAddress(hostile, "thumbnail", owned = true))
        }
        assertEquals("/market/-/photo/a%3Fb/thumbnail", photoAddress("a?b", "thumbnail")?.address)
        // The server keeps an escaped slash inside its segment.
        assertEquals("/market/-/photo/owned/x%2F-%2Fdelete%3F/thumbnail", photoAddress("x/-/delete?", "thumbnail", owned = true)?.address)
    }

    @Test
    fun `a user's avatar goes through the market's own proxy`() {
        assertEquals("/market/-/user/u1/asset/avatar", userAvatarUrl("u1")?.address)
    }

    @Test
    fun `a user id cannot point the avatar at another action`() {
        assertEquals("/market/-/user/x%2F-%2Fdelete%3F/asset/avatar", userAvatarUrl("x/-/delete?")?.address)
        assertNull(userAvatarUrl(".."))
        assertNull(userAvatarUrl(""))
        assertEquals("/market/-/user/a%3Fb/asset/avatar", userAvatarUrl("a?b")?.address)
    }
}
