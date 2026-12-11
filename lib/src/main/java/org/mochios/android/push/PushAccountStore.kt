// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.push

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local record of the push account id the server minted for this device - the
 * `accounts.id` uid `/notifications/-/accounts/remove` takes, not the identity.
 * Keyed by UnifiedPush instance (the bound identity), so two identities keep
 * separate ids. Every change takes the store's lock: an id kept while a
 * retirement moves the one before it to the removals owed ([owe]) would
 * otherwise be erased with it, neither held nor owed, so no sign-out could
 * remove it.
 */
@Singleton
class PushAccountStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val prefs by lazy {
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
    }

    /** Remember the account id the server returned for [instance]. */
    @Synchronized
    fun store(instance: String, accountId: String) {
        prefs.edit()
            .putString(key(instance), accountId)
            .apply()
    }

    /** The account id registered for [instance], or null if we never got one. */
    fun read(instance: String): String? {
        // Tolerate the legacy integer-typed value written by builds that
        // predate the string-uid account id: getString throws if the stored
        // entry is still an Int, so fall back to reading it as an Int.
        return try {
            prefs.getString(key(instance), null)?.takeIf { id -> id.isNotBlank() }
        } catch (_: ClassCastException) {
            prefs.getInt(key(instance), -1).takeIf { id -> id > 0 }?.toString()
        }
    }

    /** Forget [instance]'s account id after the server has dropped it. */
    @Synchronized
    fun clear(instance: String) {
        prefs.edit()
            .remove(key(instance))
            .apply()
    }

    /**
     * Forget [instance]'s account id if it is still [accountId], the one the
     * server has dropped: an id a registration kept meanwhile is another push
     * account, which the server still holds.
     */
    @Synchronized
    fun clear(instance: String, accountId: String) {
        if (read(instance) == accountId) clear(instance)
    }

    /** The instances holding an account id ([store]), owed removals aside. */
    @Synchronized
    fun instances(): Set<String> = prefs.all.keys
        .filter { name -> name.startsWith(PREFIX) }
        .map { name -> name.removePrefix(PREFIX) }
        .filter { instance -> read(instance) != null }
        .toSet()

    /**
     * [instance]'s registration is gone from the distributor: its account id
     * is owed a removal on the server, held apart from the one a later
     * registration keeps ([store]), which must not overwrite it. True when
     * any removal is owed for [instance] afterwards.
     */
    @Synchronized
    fun owe(instance: String): Boolean {
        val owed = owed(instance)
        val live = read(instance) ?: return owed.isNotEmpty()
        prefs.edit()
            .putStringSet(debt(instance), owed + live)
            .remove(key(instance))
            .apply()
        return true
    }

    /** The account ids [instance] owes removals of ([owe]). */
    @Synchronized
    fun owed(instance: String): Set<String> = prefs.getStringSet(debt(instance), null).orEmpty().toSet()

    /** [accountId], owed by [instance], is gone from the server. */
    @Synchronized
    fun settled(instance: String, accountId: String) {
        val left = owed(instance) - accountId
        val editor = prefs.edit()
        if (left.isEmpty()) editor.remove(debt(instance)) else editor.putStringSet(debt(instance), left)
        editor.apply()
    }

    /**
     * The accounts a row on the phone has listed and that have not been
     * retired since, kept across starts: an account bound with no row is one
     * whose row could not be written only if no row ever listed it ([Strays]).
     */
    @Synchronized
    fun listed(): Set<String> = prefs.getStringSet(LISTED, null).orEmpty().toSet()

    /** Adds [identities], each listed by a row now, to [listed]. */
    @Synchronized
    fun list(identities: Collection<String>) {
        val before = listed()
        val after = before + identities
        if (after != before) prefs.edit().putStringSet(LISTED, after).apply()
    }

    /** Takes [identity], its instance retired, off [listed]. */
    @Synchronized
    fun delist(identity: String) {
        val before = listed()
        if (identity !in before) return
        prefs.edit().putStringSet(LISTED, before - identity).apply()
    }

    private fun key(instance: String) = "$PREFIX$instance"

    private fun debt(instance: String) = "push_account_owed:$instance"

    private companion object {
        const val PREF_FILE = "mochi_push"
        const val PREFIX = "push_account_id:"
        const val LISTED = "push_listed"
    }
}
