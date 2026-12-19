// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.files

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Reads the document at [uri] as UTF-8 text, but never more than [limit]
 * bytes of it: a longer one answers [FileStore.Reading.Large] having read one
 * byte past the limit, so a large file picked by mistake is refused rather
 * than read whole into memory.
 */
suspend fun ContentResolver.readText(uri: Uri, limit: Int): FileStore.Reading = withContext(Dispatchers.IO) {
    try {
        val input = openInputStream(uri) ?: return@withContext FileStore.Reading.Failed
        input.use { stream -> bounded(stream, limit) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        FileStore.Reading.Failed
    }
}

/**
 * Reads [stream] to its end as UTF-8 text, or answers
 * [FileStore.Reading.Large] once it has read one byte past [limit]. Never asks
 * the stream for more than that byte, and leaves it open.
 */
internal suspend fun bounded(stream: InputStream, limit: Int): FileStore.Reading {
    val kept = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = stream.read(chunk, 0, minOf(chunk.size, limit + 1 - kept.size()))
        if (read < 0) break
        // Refused before the byte past the limit is kept: a buffer already
        // the limit's size would double to hold it, so a file one byte too
        // large would take three times the limit in memory to be refused.
        if (kept.size() + read > limit) return FileStore.Reading.Large
        kept.write(chunk, 0, read)
    }
    return FileStore.Reading.Text(kept.toString(Charsets.UTF_8.name()))
}
