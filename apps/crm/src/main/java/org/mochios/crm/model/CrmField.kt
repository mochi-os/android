// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.model

data class CrmField(
    val id: String = "",
    val name: String = "",
    val fieldtype: String = "",
    val flags: String = "",
    val rank: Int = 0,
    val card: Int = 0,
    val position: String = "",
    val rows: Int = 0,
    val min: String = "",
    val max: String = "",
    val pattern: String = "",
    val minlength: Int = 0,
    val maxlength: Int = 0
) {
    val showOnCard get() = card != 0
    val isRequired get() = has("required")
    val isReadonly get() = has("readonly")
    val isSortable get() = has("sort")
    val isFilterable get() = has("filter")

    /**
     * Whether the field is flagged "remember": a select's value the next new
     * item takes from the last one created on this device.
     */
    val isRemembered get() = has("remember")

    // A whole flag of the comma-separated list: a word inside another flag
    // ("sort" in "unsorted") is not it.
    private fun has(flag: String) = flags.split(",").any { each -> each.trim() == flag }
}
