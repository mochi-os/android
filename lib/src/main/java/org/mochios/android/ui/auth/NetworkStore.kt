// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.auth

import android.content.Context

/**
 * The server or handle a Mastodon or Bluesky sign-in last began with, per
 * Mochi server and provider, so the next sign-in need not ask for it again;
 * the web keeps the same in the browser's storage, which is the Mochi
 * server's own. Kept on the phone alone, as nothing on the server needs it,
 * and forgotten at the tap that signs an account out, and as an account is
 * taken off the phone ([forget]), so it names nothing of that account to
 * whoever signs in next. A session the server ends keeps it, as the web's
 * does.
 */
object NetworkStore {

    private const val PREFERENCES = "mochi_network_sign_in"

    /** What [provider]'s last sign-in on [server] began with; empty when none did. */
    fun get(context: Context, server: String, provider: String): String =
        preferences(context).getString(key(server, provider), null).orEmpty()

    fun set(context: Context, server: String, provider: String, value: String) {
        if (value.isBlank()) return
        preferences(context).edit().putString(key(server, provider), value).apply()
    }

    /** Forget what every sign-in, on every server, began with. */
    fun forget(context: Context) {
        preferences(context).edit().clear().apply()
    }

    // A server's origin holds no space, nor does a provider's key.
    private fun key(server: String, provider: String) = "$server $provider"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
