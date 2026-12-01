// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.R
import org.mochios.android.api.MochiError
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Every way the app signs a passkey ceremony refuses one naming another site
 * before Credential Manager is asked, which would otherwise sign it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasskeyManagerSiteTest {
    private val context = RuntimeEnvironment.getApplication()
    private lateinit var passkeys: PasskeyManager

    @Before
    fun begin() {
        FakeKeystore.install()
        val sessions = SessionManager(context)
        runBlocking {
            sessions.clearAll()
            sessions.setServerUrl("https://mochi.example")
        }
        passkeys = PasskeyManager(context, sessions)
    }

    private fun options(json: String): JsonObject = JsonParser.parseString(json).asJsonObject

    /** What [call] threw, or null when it threw nothing; one that never answers is cut off and throws. */
    private fun thrown(call: suspend () -> Unit): Throwable? =
        try {
            runBlocking { withTimeout(5_000) { call() } }
            null
        } catch (error: Throwable) {
            error
        }

    private val refused = MochiError.Local(R.string.error_passkey_site)

    // CONTROL: the server's own ceremony passes the check, and fails only where
    // there is no Credential Manager to answer it.
    @Test
    fun theServersOwnCeremoniesPassTheCheck() {
        assertNotEquals(refused, thrown { passkeys.register(options("""{"rp": {"id": "mochi.example"}, "challenge": "AA"}""")) })
        assertNotEquals(refused, thrown { passkeys.authenticate(options("""{"rpId": "mochi.example", "challenge": "AA"}""")) })
        assertNotEquals(refused, thrown { passkeys.authenticateRaw(options("""{"rpId": "mochi.example", "challenge": "AA"}""")) })
    }

    @Test
    fun addingAPasskeyForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.register(options("""{"rp": {"id": "elsewhere.example"}, "challenge": "AA"}""")) })
    }

    @Test
    fun aRelyingPartyThatIsNoObjectIsRefusedAsAnotherSite() {
        assertEquals(refused, thrown { passkeys.register(options("""{"rp": "mochi.example", "challenge": "AA"}""")) })
    }

    @Test
    fun signingInForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.authenticate(options("""{"rpId": "elsewhere.example", "challenge": "AA"}""")) })
    }

    @Test
    fun steppingUpForAnotherSiteIsRefused() {
        assertEquals(refused, thrown { passkeys.authenticateRaw(options("""{"rpId": "elsewhere.example", "challenge": "AA"}""")) })
    }
}
