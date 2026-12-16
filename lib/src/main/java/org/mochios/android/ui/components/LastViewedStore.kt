// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.ui.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Persists the item id per feature the next launch lands on instead of a list
 * screen: for a list app, the one the user last picked in its drawer. Values
 * are opaque; [ALL] is the aggregate view.
 */
object LastViewedStore {

    private const val PREFS = "mochi_last_viewed"

    /** Special id meaning the feature's all-items aggregate view. */
    const val ALL = "__all__"

    /** The id each feature's router reopened at launch, until its screen asks [reopened]. */
    private val reopening = ConcurrentHashMap<String, String>()

    fun get(context: Context, feature: String): String? =
        prefs(context).getString(feature, null)?.takeIf { it.isNotBlank() }

    /**
     * The item a router opens at launch: the one stored, or [none]. Its
     * screen learns from [reopened] that nobody asked for it this time.
     */
    fun restore(context: Context, feature: String, none: String = ALL): String {
        val id = get(context, feature) ?: return none
        reopening[feature] = id
        return id
    }

    /**
     * Open the item a router opens at launch ([restore]) through [open], which
     * answers whether it opened it. A link opened in the router's place as the
     * app started answers false, and the item kept was then not reopened: its
     * mark goes, so the linked item, should it be the same one and be missing,
     * says so rather than giving way as a reopened one would.
     */
    fun reopen(context: Context, feature: String, none: String = ALL, open: (String) -> Boolean) {
        val id = restore(context, feature, none)
        if (!open(id)) reopened(feature, id)
    }

    /**
     * Whether [id] is the item [restore] reopened, rather than one opened from
     * a link, a notification or the drawer. Answers once: a later opening of
     * the same item was asked for.
     */
    fun reopened(feature: String, id: String): Boolean = reopening.remove(feature, id)

    /** Forget [id], gone from the server, if it is the one stored. */
    fun drop(context: Context, feature: String, id: String) {
        if (get(context, feature) == id) clear(context, feature)
    }

    /**
     * Forget the stored item if it is any of [names], one item's names: the
     * id its screen was opened by, its id, its fingerprint.
     */
    fun drop(context: Context, feature: String, names: Iterable<String?>) {
        names.filterNotNull().filter { name -> name.isNotBlank() }.forEach { name -> drop(context, feature, name) }
    }

    /**
     * Whether [id] has gone from the user's items: [notFound] on the server,
     * or not among [held], the names of the items the user holds once they
     * are read (null before). [ALL] and no item are never gone.
     */
    fun gone(id: String, notFound: Boolean, held: Collection<String>?): Boolean = when {
        id == ALL || id.isBlank() -> false
        notFound -> true
        held == null -> false
        else -> id !in held
    }

    fun set(context: Context, feature: String, id: String) {
        if (id.isBlank()) return
        prefs(context).edit().putString(feature, id).apply()
    }

    fun clear(context: Context, feature: String) {
        prefs(context).edit().remove(feature).apply()
    }

    /**
     * Forget every feature's item. They are the signed-in account's, on its
     * server: another one would be sent to a feed or forum it cannot find.
     */
    fun forget(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Forgets the item [feature] opens on once [id], on screen, has gone from the
 * user's items: [missing] from them, or [deleted] while on screen. Each of
 * [names] is checked, as the item may be stored under any. One the router
 * reopened and found missing gives way to every item at once ([onAll]), so no
 * launch lands on it again; one deleted while on screen keeps saying so.
 */
@Composable
fun ForgetGone(
    feature: String,
    id: String,
    missing: Boolean,
    deleted: Boolean = false,
    names: () -> List<String?> = { emptyList() },
    onAll: () -> Unit,
) {
    val context = LocalContext.current
    val reopened = rememberReopened(feature, id)
    LaunchedEffect(missing, deleted) {
        if (!missing && !deleted) return@LaunchedEffect
        LastViewedStore.drop(context, feature, listOf(id) + names())
        if (missing && reopened && !deleted) onAll()
    }
}
