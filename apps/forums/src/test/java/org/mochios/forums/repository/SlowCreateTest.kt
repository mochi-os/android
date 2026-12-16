// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.
package org.mochios.forums.repository

import org.junit.Assert.assertTrue
import org.junit.Test
import org.mochios.android.api.Slow
import org.mochios.forums.api.ForumsApi

/**
 * A post or comment is sent under an id kept across a failed send, and on a
 * forum held elsewhere the server answers only once it has asked the owner.
 * The client's usual 30 seconds reported such a create as failed, and its
 * resend uploaded every file again.
 */
class SlowCreateTest {
    private fun slow(name: String): Boolean =
        ForumsApi::class.java.methods.single { it.name == name }.isAnnotationPresent(Slow::class.java)

    @Test
    fun `a post create waits as long as the server may run`() {
        assertTrue(slow("createPost"))
    }

    @Test
    fun `a comment create waits as long as the server may run`() {
        assertTrue(slow("createComment"))
    }
}
