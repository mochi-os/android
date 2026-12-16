// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.files

import android.content.Context
import java.io.File

/**
 * The directory of the app's cache that one kind of transfer stages its
 * copies in while it runs: a picked document for an upload ([FileStore]), a
 * file fetched for a save ([Downloads]). A transfer deletes its copy when it
 * ends, but it ends with its process, which can end at any point (the user
 * swipes the app away, the system reclaims it, an update installs) and leave
 * the copy, whole or in part. So the first use in a process empties the
 * directory, as no running transfer can own what a process before left
 * there, and the account's sign-out deletes it ([forget]). The owner is a
 * singleton, so its first use is the process's.
 */
class Staging(private val context: Context, private val name: String) {

    private var swept = false

    /** The directory, emptied of what an earlier process left on the first call. */
    @Synchronized
    fun directory(): File {
        val directory = File(context.cacheDir, name)
        if (!swept) {
            directory.deleteRecursively()
            swept = true
        }
        directory.mkdirs()
        return directory
    }

    companion object {
        /** Where [Downloads] stages a file fetched from the user's server. */
        const val DOWNLOADS = "downloads"

        /** Where [FileStore] stages a document the user picked. */
        const val PICKED = "picked"

        /** Deletes every staging directory with what is in it: the account's sign-out. */
        fun forget(context: Context) {
            for (name in listOf(DOWNLOADS, PICKED)) File(context.cacheDir, name).deleteRecursively()
        }
    }
}
