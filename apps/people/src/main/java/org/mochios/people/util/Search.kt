// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.people.util

import java.text.Normalizer

/** The marks NFD splits off a letter: "é" as "e" and its accent. */
private val Combining = Regex("[\\u0300-\\u036f]")

private fun fold(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD).replace(Combining, "").lowercase()

/**
 * Whether [haystack] holds [needle], either case and accent, as the web's
 * searchMatches: "jose" finds "José". The spaces around a search are not
 * part of it, and a blank one matches everything.
 */
internal fun searchMatches(haystack: String, needle: String): Boolean {
    val query = needle.trim()
    if (query.isEmpty()) return true
    return fold(haystack).contains(fold(query))
}
