// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Push was configured as a session came to be held, and only then: a session
 * kept before its account was read and bound - a bootstrap whose identity
 * read failed first - registered nothing for the account, and nothing
 * configured again as it was bound, so FCM stayed unregistered until the app
 * next resumed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FollowTest {

    private val context = RuntimeEnvironment.getApplication()
    private val server = "https://example.org"

    @Test
    fun `push is configured again once the account a held session signs in is bound`() = runBlocking {
        FakeKeystore.install()
        val sessions = SessionManager(context)
        sessions.signOut(sessions.occupant().session)
        sessions.setServerUrl(server)
        // The account bound as each configure ran.
        val configured = Channel<String>(Channel.UNLIMITED)
        val following = launch(Dispatchers.Default) {
            PushTransport.follow(sessions) { configured.send(sessions.getBoundIdentity().orEmpty()) }
        }
        try {
            // Kept before its identity is read: held, with no account bound.
            sessions.saveSession("s-A", origin = server)
            assertEquals("configured as the session is held", "", withTimeout(5_000) { configured.receive() })
            sessions.setBoundAccount("A")
            assertEquals(
                "THE POINT: configured again once its account is bound",
                "A",
                withTimeout(5_000) { configured.receive() },
            )
        } finally {
            following.cancelAndJoin()
        }
    }
}
