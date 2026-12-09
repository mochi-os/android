// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.
package org.mochios.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A send whose answer was lost goes again under the same id, so the server
 * answers with what the first made; other content, or the same once it is
 * known to have gone, has an id of its own.
 */
class ResendTest {

    @Test
    fun `sends the same content again under the same id`() {
        val resend = Resend()
        val first = resend.id("Hello")
        assertTrue(first.matches(Regex("^[0-9a-f]{32}$")))
        assertEquals(first, resend.id("Hello"))
    }

    @Test
    fun `gives other content an id of its own and keeps the first waiting`() {
        val resend = Resend()
        val first = resend.id("Hello")
        assertNotEquals(first, resend.id("Hello there"))
        assertEquals(first, resend.id("Hello"))
    }

    @Test
    fun `mints anew once the content is known to have gone`() {
        val resend = Resend()
        val first = resend.id("Hello")
        resend.done("Hello")
        assertNotEquals(first, resend.id("Hello"))
    }

    @Test
    fun `mints anew once the screen shows what the id names`() {
        val resend = Resend()
        val first = resend.id("Hello")
        assertEquals("not yet shown: the same send", first, resend.id("Hello") { false })
        val second = resend.id("Hello") { it == first }
        assertNotEquals("shown: a new send", first, second)
        assertEquals("and the new one is held", second, resend.id("Hello"))
    }

    @Test
    fun `mints ids of the shape servers accept, each new`() {
        val ids = (1..200).map { Resend.mintId() }.toSet()
        assertEquals(200, ids.size)
        assertTrue(ids.all { it.matches(Regex("^[0-9a-f]{32}$")) })
    }
}
