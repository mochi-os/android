// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.lib

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The value each field a CRM's design flags "remember" held on the last item
 * created on this device, by the CRM's entity id, the class and the field, as
 * the web keeps them. A new item of the class starts with it. Kept on this
 * device only.
 */
@Singleton
class RememberedValuesStore @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The value [fieldId] of [classId] in [crmId] held on the last item
     * created, "" for one left empty, null if none is kept.
     */
    fun get(crmId: String, classId: String, fieldId: String): String? =
        prefs.getString(key(crmId, classId, fieldId), null)

    /** Keeps [values], by field id, as those the fields of [classId] in [crmId] last held. */
    fun set(crmId: String, classId: String, values: Map<String, String>) {
        if (crmId.isBlank() || classId.isBlank() || values.isEmpty()) return
        prefs.edit {
            values.forEach { (fieldId, value) ->
                if (fieldId.isNotBlank()) putString(key(crmId, classId, fieldId), value)
            }
        }
    }

    /** Each part encoded, so a "/" inside an id cannot make two keys meet. */
    private fun key(crmId: String, classId: String, fieldId: String): String =
        listOf(crmId, classId, fieldId).joinToString("/") { part -> Uri.encode(part) }

    private companion object {
        const val PREFS = "mochi_crm_remembered_values"
    }
}
