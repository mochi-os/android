// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.forums.model

import com.google.gson.JsonObject

/**
 * The states of the user's sign-in methods, and the factors a step-up must
 * check, which the server names: a run of wrong authenticator codes adds the
 * emailed code, which no method's state shows. A server that names none
 * leaves [required] null.
 */
data class ReauthenticationMethods(
    val methods: Map<String, ReauthenticationMethod> = emptyMap(),
    val required: List<String>? = null,
)

/** One sign-in method's state: disabled, allowed or required. */
data class ReauthenticationMethod(val state: String = "disabled")

/** A step-up check's answer: the proof once every factor is checked, else what remains. */
data class ReauthenticationResult(
    val token: String? = null,
    val remaining: List<String>? = null,
)

/** A step-up passkey assertion begun: its ceremony and the options for the platform's prompt. */
data class ReauthenticationCeremony(
    val ceremony: String = "",
    val options: JsonObject = JsonObject(),
)

/** The OAuth providers linked to the user. */
data class ReauthenticationIdentities(val identities: List<ReauthenticationIdentity> = emptyList())

/** A linked OAuth provider; [verify] whether the server can confirm the user through it, null from a core that does not say. */
data class ReauthenticationIdentity(
    val provider: String = "",
    val verify: Boolean? = null,
)

/** An OAuth step-up begun: the consent to open and, for the app's own scheme, the nonce its return carries. */
data class ReauthenticationConsent(val url: String = "", val nonce: String? = null)
