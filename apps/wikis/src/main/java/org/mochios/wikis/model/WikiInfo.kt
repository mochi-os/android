// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.model

data class WikiInfo(
    val id: String = "",
    val name: String = "",
    val home: String = "",
    val fingerprint: String? = null,
    val source: String? = null,
    /** 1 on a copy whose source wiki has been deleted: its pages stay to read
     *  and there is nothing left to sync from. */
    val gone: Int = 0,
    /** Pages the wiki holds, and when one of them last changed. Both are 0 on
     *  a response that doesn't carry them, which the card reads as "say nothing
     *  about the time". */
    val pages: Int = 0,
    val updated: Long = 0,
    /** Pages a schema step moved off a name the app keeps for its own
     *  screens, old name to new, so a link in page text to the old name still
     *  reaches the page. Sent by the wiki's own info only; null from a server
     *  that predates it. */
    val moves: Map<String, String>? = null,
)

data class WikiInfoResponse(
    val entity: Boolean = false,
    val wiki: WikiInfo? = null,
    val wikis: List<WikiInfo>? = null,
    val permissions: WikiPermissions? = null,
    val fingerprint: String? = null,
)
