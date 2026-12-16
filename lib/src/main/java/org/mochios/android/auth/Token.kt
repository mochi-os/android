// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.auth

import java.util.Base64

/**
 * Reads the expiry of a per-app JWT so a cached token can be reused instead of
 * minted again. The server signs the token; nothing here verifies it - the
 * payload is read only to decide whether asking for a new one is worthwhile.
 * A token is signed with its session's secret, so the server rejects it once
 * that session ends, and the sign-out the 401 handling then confirms clears it.
 */
object Token {
    /** How much life a cached token must have left to be handed out without a mint. */
    const val MARGIN: Long = 24L * 60 * 60 * 1000

    /**
     * The path the server serves each app at, where it differs from the name
     * the client caches its token under. Home is served at the root.
     */
    private val paths = mapOf("home" to "")

    /** The path to ask the server for [app]'s token by: its name, unless [paths] says otherwise. */
    fun path(app: String): String = paths[app] ?: app

    /**
     * The service each app whose token no page uses is asked for by. The bell,
     * the notifications screens, the push registrations and the push channel
     * call only the notifications app. Asked for by path, the token is
     * whichever app a domain's route covering that path serves: core sends no
     * push to a socket opened with it, and a leaked one is that app's.
     */
    private val services = mapOf("notifications" to "notifications")

    /**
     * The mint request for [app]'s token: by its service where [services]
     * names one, with its path beside it for a server that predates asking by
     * service, and by its path otherwise.
     */
    fun request(app: String): TokenRequest = TokenRequest(path(app), services[app])

    /**
     * How [app]'s token is asked for ([request]), recorded with a cached one:
     * a token held that was asked for another way is not used but minted
     * again, so one asked for by path before [services] named its service
     * does not stay in use for the year it lives.
     */
    fun form(app: String): String = services[app]?.let { service -> "service:$service" } ?: "path:${path(app)}"

    /** The [form] of a token cached before forms were recorded: every token was asked for by its path. */
    fun legacy(app: String): String = "path:${path(app)}"

    private val expiryClaim = Regex("\"exp\"\\s*:\\s*(\\d+)")

    private val issuedClaim = Regex("\"iat\"\\s*:\\s*(\\d+)")

    /** [jwt]'s payload as text, or null when it is not a readable token. */
    private fun payload(jwt: String): String? {
        val parts = jwt.split('.')
        if (parts.size != 3) return null
        return try {
            String(Base64.getUrlDecoder().decode(parts[1]), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** [claim]'s value in [payload], in seconds, or null when it holds none readable. */
    private fun seconds(payload: String, claim: Regex): Long? = claim.find(payload)?.groupValues?.get(1)?.toLongOrNull()

    /** The `exp` claim as epoch milliseconds, or null when the token does not carry a readable one. */
    fun expiry(jwt: String): Long? {
        val payload = payload(jwt) ?: return null
        val seconds = seconds(payload, expiryClaim) ?: return null
        return seconds * 1000
    }

    /**
     * How long, in milliseconds, [jwt] lives from its issue: its `exp` less
     * its `iat`, both on the server's clock, so the answer holds whatever
     * the phone's clock reads. Null when the token lacks either, or they do
     * not describe a life.
     */
    fun lifetime(jwt: String): Long? {
        val payload = payload(jwt) ?: return null
        val expires = seconds(payload, expiryClaim) ?: return null
        val issued = seconds(payload, issuedClaim) ?: return null
        return ((expires - issued) * 1000).takeIf { it > 0 }
    }

    /** Whether [jwt] can be reused at [now]: it has an expiry, and more than [margin] of it is left. */
    fun fresh(jwt: String?, now: Long, margin: Long = MARGIN): Boolean {
        if (jwt.isNullOrBlank()) return false
        val expiry = expiry(jwt) ?: return false
        return expiry - now > margin
    }
}
