// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.lib

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONException
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The values the fields a design flags "remember" held on the last object of
 * each class created on this device, which the next new one of the class
 * starts with, as the web keeps them. Kept per project entity, then class,
 * then field; a field left empty is kept as "".
 */
@Singleton
class RememberedValuesStore @Inject constructor(
    @ApplicationContext context: Context,
) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The values remembered for [objectClass] in [project], by field id. */
    fun get(project: String, objectClass: String): Map<String, String> {
        if (project.isBlank() || objectClass.isBlank()) return emptyMap()
        val stored = prefs.getString(key(project, objectClass), null) ?: return emptyMap()
        return try {
            val values = JSONObject(stored)
            values.keys().asSequence().associateWith { field -> values.optString(field) }
        } catch (_: JSONException) {
            emptyMap()
        }
    }

    /** Remembers [values], by field id, for [objectClass] in [project]; the class's other fields keep theirs. */
    fun set(project: String, objectClass: String, values: Map<String, String>) {
        if (project.isBlank() || objectClass.isBlank() || values.isEmpty()) return
        val merged = JSONObject(get(project, objectClass) + values)
        prefs.edit { putString(key(project, objectClass), merged.toString()) }
    }

    // An entity id holds no "/", so the class after it cannot be mistaken for
    // another project's; the fields go in the value, whatever they are called.
    private fun key(project: String, objectClass: String) = "$project/$objectClass"

    private companion object {
        const val PREFS = "mochi_projects_remembered_values"
    }
}
