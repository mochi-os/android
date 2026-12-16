// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.accounts.AccountManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.account.MochiAccount
import org.mochios.android.auth.SessionManager
import org.mochios.android.i18n.FakeKeystore
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An account switched away from keeps its UnifiedPush instance, so its
 * notifications go on arriving. Its row removed elsewhere while another
 * account is bound - from the system's settings, or by a sibling Mochi app's
 * sign-out - nothing retired the instance: only the bound account's row was
 * watched, and the distributor went on decrypting and showing what the server
 * pushed to an account signed out. Nor was a row removed while the app was
 * not running ever seen to go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StraysTest {
    private val context = RuntimeEnvironment.getApplication()
    private val accounts by lazy { PushAccountStore(context) }

    /** Each instance retired, in order. */
    private val unregistered = CopyOnWriteArrayList<String>()

    private val server = "https://example.org"

    @Before
    fun begin() {
        FakeKeystore.install()
        shadowOf(AccountManager.get(context)).addAuthenticator(MochiAccount.TYPE)
        // The session store outlives a test; each starts with no account bound.
        runBlocking { SessionManager(context).let { it.signOut(it.occupant().session) } }
    }

    /** [identity]'s row on the phone, signed in with [session]. */
    private fun row(identity: String, session: String = "s-$identity") {
        MochiAccount.upsert(context, identity, identity, "", server, null, session)
    }

    /** Switch to [identity], as the account picker does: its session kept, then the account bound. */
    private fun adopt(identity: String) = runBlocking {
        val sessions = SessionManager(context)
        sessions.setServerUrl(server)
        sessions.saveSession("s-$identity", identity, server)
        sessions.setBoundAccount(identity)
    }

    private fun strays() = Strays(accounts, bound = { SessionManager(context).getBoundIdentityBlocking() }) { identity ->
        unregistered += identity
    }

    @Test
    fun `an account switched away from has its instance retired once its row goes, and the account bound keeps its own`() {
        row("A")
        row("B")
        accounts.store("A", "push-A")
        accounts.store("B", "push-B")
        adopt("A")
        adopt("B")
        val strays = strays()
        strays.reconcile(MochiAccount.all(context))
        assertEquals("both are listed", emptyList<String>(), unregistered.toList())
        // A signed out in a sibling app, or removed in the system's settings.
        MochiAccount.remove(context, "A")
        strays.reconcile(MochiAccount.all(context))
        assertEquals("THE POINT: A's instance alone is retired", listOf("A"), unregistered.toList())
        assertEquals("THE POINT: its push account is owed its removal", setOf("push-A"), accounts.owed("A"))
        assertNull("and no longer held", accounts.read("A"))
        assertEquals("B's is held", "push-B", accounts.read("B"))
        strays.reconcile(MochiAccount.all(context))
        assertEquals("THE POINT: retired once", listOf("A"), unregistered.toList())
    }

    // A registration whose answer was not kept, as one made as the account
    // was switched away from is not: no push account is held for it.
    @Test
    fun `an account holding no push account has its instance retired as its row goes`() {
        row("A")
        row("B")
        val strays = strays()
        strays.reconcile(MochiAccount.all(context))
        MochiAccount.remove(context, "A")
        strays.reconcile(MochiAccount.all(context))
        assertEquals("THE POINT", listOf("A"), unregistered.toList())
    }

    // Removed while the app was not running: no list shows it leaving.
    @Test
    fun `an account whose row went while the app was not running is retired as push starts`() {
        row("B")
        accounts.store("A", "push-A")
        accounts.store("B", "push-B")
        strays().reconcile(MochiAccount.all(context))
        assertEquals("THE POINT", listOf("A"), unregistered.toList())
    }

    // Taken up as its row could not be written, as an AccountManager failure
    // leaves it: bound and signed in, with no row. Its instance was retired
    // and its push account owed a removal on every start of the push service.
    @Test
    fun `the account bound keeps its instance though its row could not be written`() {
        row("B")
        accounts.store("A", "push-A")
        adopt("A")
        val strays = strays()
        strays.reconcile(MochiAccount.all(context))
        assertEquals(
            "THE POINT: its instance stays, its push account held, no removal owed",
            Triple(emptyList<String>(), "push-A", emptySet<String>()),
            Triple(unregistered.toList(), accounts.read("A"), accounts.owed("A")),
        )
        // Switched away from, with still no row: it goes then.
        adopt("B")
        strays.reconcile(MochiAccount.all(context))
        assertEquals("once another is bound, it is retired", listOf("A"), unregistered.toList())
    }

    // Signed out in a sibling app, or removed in the system's settings, while
    // only the push service runs: no screen clears the binding, which still
    // names it, and its push was kept.
    @Test
    fun `the account bound is retired once the row that listed it goes`() {
        row("A")
        row("B")
        accounts.store("A", "push-A")
        adopt("A")
        val strays = strays()
        strays.reconcile(MochiAccount.all(context))
        MochiAccount.remove(context, "A")
        strays.reconcile(MochiAccount.all(context))
        assertEquals("THE POINT: its instance is retired though it is still bound", listOf("A"), unregistered.toList())
    }

    // Its row removed while no process ran, the binding still naming it: a
    // new start knew of no row that had listed it, took it for one whose row
    // could not be written, and kept its push.
    @Test
    fun `an account listed before a restart is retired once its row has gone, though still bound`() {
        row("A")
        accounts.store("A", "push-A")
        adopt("A")
        strays().reconcile(MochiAccount.all(context))
        MochiAccount.remove(context, "A")
        // A new process's push service, with a Strays of its own.
        strays().reconcile(MochiAccount.all(context))
        assertEquals("THE POINT: retired, though still bound", listOf("A"), unregistered.toList())
        assertEquals("and, retired, no longer kept as listed", emptySet<String>(), accounts.listed())
    }

    // An account signed in again under another session is still the phone's:
    // the push service's channels open again for it, and it keeps its instance.
    @Test
    fun `an account signed in again is not retired`() {
        row("A")
        row("B")
        accounts.store("A", "push-A")
        val strays = strays()
        strays.reconcile(MochiAccount.all(context))
        row("A", "s-A2")
        strays.reconcile(MochiAccount.all(context))
        assertEquals("THE POINT", emptyList<String>(), unregistered.toList())
        assertEquals("push-A", accounts.read("A"))
    }
}
