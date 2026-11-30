// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app may use the passkeys of every Mochi server, so it signs a ceremony
 * only for the site of the server it is talking to: otherwise a server could
 * hand on another server's ceremony and sign in there as the user.
 */
class PasskeySiteTest {
    @Test
    fun theSiteIsTheServersHostWithoutItsPort() {
        assertEquals("mochi-os.org", passkeySite("https://mochi-os.org"))
        assertEquals("localhost", passkeySite("http://localhost:8081"))
        assertEquals("mochi-os.org", passkeySite("https://Mochi-OS.org/"))
        assertNull(passkeySite("not an address"))
        assertNull(passkeySite(""))
    }

    @Test
    fun theServersOwnSiteIsSigned() {
        assertTrue(passkeySiteMatches(JsonPrimitive("mochi-os.org"), "https://mochi-os.org"))
        assertTrue(passkeySiteMatches(JsonPrimitive("localhost"), "http://localhost:8081"))
        assertTrue(passkeySiteMatches(JsonPrimitive("MOCHI-OS.ORG"), "https://mochi-os.org"))
    }

    @Test
    fun anotherServersSiteIsRefused() {
        // THE POINT: a ceremony a server hands on from another server names
        // that server's site, never its own.
        assertFalse(passkeySiteMatches(JsonPrimitive("mochi-os.org"), "https://evil.example"))
        assertFalse(passkeySiteMatches(JsonPrimitive("example"), "https://evil.example"))
        assertFalse(passkeySiteMatches(JsonPrimitive("evil.example.mochi-os.org"), "https://evil.example"))
    }

    @Test
    fun aCeremonyNamingNoSiteIsRefused() {
        assertFalse(passkeySiteMatches(null, "https://mochi-os.org"))
        assertFalse(passkeySiteMatches(JsonNull.INSTANCE, "https://mochi-os.org"))
        assertFalse(passkeySiteMatches(JsonPrimitive(7), "https://mochi-os.org"))
        assertFalse(passkeySiteMatches(JsonObject(), "https://mochi-os.org"))
        assertFalse(passkeySiteMatches(JsonPrimitive("mochi-os.org"), "not an address"))
    }
}
