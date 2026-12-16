// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.mochios.android.api.AssetHttpEntryPoint
import org.mochios.android.api.OwnedAddress
import org.mochios.android.api.assetHeaders
import org.mochios.android.api.resolved
import org.mochios.android.auth.SessionEntryPoint
import org.mochios.android.auth.SessionManager
import org.mochios.android.model.Attachment

/**
 * Downloads a session-gated attachment to the app cache and hands it to the
 * system viewer via [AttachmentFileProvider]. Images and videos have in-app
 * viewers; this is for everything else.
 */
object AttachmentOpener {

    private const val TAG = "AttachmentOpener"

    private const val AUTHORITY_SUFFIX = ".attachments"

    private const val CACHE_DIR = "attachments"

    private const val SHARED_DIR = "shared"

    /**
     * Where [cacheBytes] files the bytes a caller hands it, each copy in a
     * directory of its own under the name a server chose: at the top, a name
     * could take the place of [SHARED_DIR], [NONE] or an account's directory
     * ([holder]).
     */
    private const val BYTES_DIR = "bytes"

    /**
     * Where [download] files copies asked for with no account known. They are
     * asked for with the credential like any other, but never reused: the
     * sessions whose account is not known cannot be told apart.
     */
    private const val NONE = "none"

    /**
     * How long, in ms, a downloaded or staged file is kept after it was last
     * written or reused: a week. Older ones are deleted as the next is
     * written, so the directory stays bounded while one account stays
     * signed in; signing out deletes it whole ([forget]).
     */
    private const val AGE = 7L * 24 * 60 * 60 * 1000

    /** Outcome of an [open] attempt, so the caller can surface the right message. */
    enum class OpenResult { OPENED, NO_APP, FAILED, UNAVAILABLE }

    /**
     * A file already cached that no app on the device can open, kept so the
     * user can still save it or share it on.
     *
     * @property file The cached copy.
     * @property name The name to offer when saving, the attachment's own.
     * @property mime The type, coerced as for viewing.
     */
    data class UnopenedFile(val file: File, val name: String, val mime: String)

    /**
     * What [open] did: its [result], and for [OpenResult.NO_APP] the copy it
     * downloaded, to save or share.
     */
    data class Outcome(val result: OpenResult, val unopened: UnopenedFile? = null)

    /** A download the server answered with a non-success status, kept so [open] can classify it. */
    private class StatusException(val status: Int) : IOException("HTTP " + status)

    /**
     * Fetch [model] through the asset client, cache it, and launch an
     * `ACTION_VIEW`: one of the app's own addresses, an [OwnedAddress], with
     * its credential, any other URL without. Safe to call from the main
     * thread; the network and disk work runs on [Dispatchers.IO].
     */
    suspend fun open(context: Context, model: Any, attachment: Attachment): Outcome {
        val client = EntryPointAccessors
            .fromApplication(context.applicationContext, AssetHttpEntryPoint::class.java)
            .assetHttpClient()
        return open(context, File(context.cacheDir, CACHE_DIR), client, sessions(context), model, attachment)
    }

    /** [open], downloading into [cache] through [client] as the account [sessions] holds. */
    internal suspend fun open(
        context: Context,
        cache: File,
        client: OkHttpClient,
        sessions: SessionManager,
        model: Any,
        attachment: Attachment,
    ): Outcome {
        // Read once: the copy is asked for with this account's credential and
        // filed under it, whoever is signed in by the time it is written.
        val (server, account) = sessions.holding()
        val (file, named) = try {
            withContext(Dispatchers.IO) { fetch(cache, client, server, account, model, attachment) }
        } catch (e: StatusException) {
            Failures.log(TAG, "Downloading an attachment", e, e.status)
            // The server's failure class, as the web gallery reads it: its
            // source being unreachable (502/503/504, retried server-side
            // after a backoff) is worth telling apart from bytes that are
            // gone - a later attempt may simply work.
            return if (attachmentFailure(e.status) == AttachmentFailure.UNAVAILABLE) {
                Outcome(OpenResult.UNAVAILABLE)
            } else {
                Outcome(OpenResult.FAILED)
            }
        } catch (e: IOException) {
            // Never reached the server, or the transfer broke off: the
            // unavailable class, not a verdict about the bytes.
            Failures.log(TAG, "Downloading an attachment", e)
            return Outcome(OpenResult.UNAVAILABLE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "Downloading an attachment", e)
            return Outcome(OpenResult.FAILED)
        }

        val mime = mimeType(named)
        val result = launch(context, file, mime)
        if (result != OpenResult.NO_APP) return Outcome(result)
        // The copy this download wrote: the account held now may be another.
        return Outcome(result, UnopenedFile(file, named.name.ifBlank { named.id }, mime))
    }

    /**
     * Cache [body] under [fileName] and open it, for a caller that already
     * holds the bytes rather than a URL. [mime] is coerced as for an
     * attachment, so a hostile or absent type cannot become something the
     * viewer will execute.
     */
    suspend fun openBytes(
        context: Context,
        fileName: String,
        mime: String?,
        body: ResponseBody,
    ): OpenResult {
        val file = try {
            withContext(Dispatchers.IO) { cacheBytes(context, fileName, body) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failures.log(TAG, "Saving a download", e)
            return OpenResult.FAILED
        }
        return launch(context, file, coerceMimeType(mime.orEmpty()))
    }

    /**
     * Write [body] into the attachment cache under a sanitised [fileName] and
     * return the file, for the caller to open ([openCached]). Each copy is
     * kept apart: found by its name, bytes fetched for one account and
     * written late would be opened as another's of the same name. Blocking:
     * call it off the main thread.
     */
    fun cacheBytes(context: Context, fileName: String, body: ResponseBody): File {
        val cache = File(context.cacheDir, CACHE_DIR)
        prune(cache, System.currentTimeMillis())
        val dir = File(bytes(context), UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(dir, safeName(fileName))
        body.use { source ->
            target.outputStream().use { out -> source.byteStream().copyTo(out) }
        }
        return target
    }

    /**
     * Open [file], written by [cacheBytes]. [mime] is coerced, so a hostile or
     * absent type cannot become something the viewer will execute.
     */
    fun openCached(context: Context, file: File, mime: String?): OpenResult {
        if (!file.exists()) return OpenResult.FAILED
        return launch(context, file, coerceMimeType(mime.orEmpty()))
    }

    /** [file], written by [cacheBytes], to save or share. */
    fun unopened(file: File, mime: String?): UnopenedFile = UnopenedFile(
        file = file,
        name = file.name,
        mime = coerceMimeType(mime.orEmpty()),
    )

    /** The directory [cacheBytes] writes in. */
    private fun bytes(context: Context): File = File(File(context.cacheDir, CACHE_DIR), BYTES_DIR)

    /**
     * Copy [unopened] to [target], a document the user chose in the system's
     * save picker. Blocking work runs on [Dispatchers.IO].
     *
     * @return whether the copy was written.
     */
    suspend fun save(context: Context, unopened: UnopenedFile, target: Uri): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val out = context.contentResolver.openOutputStream(target)
                    ?: return@withContext false
                out.use { stream ->
                    unopened.file.inputStream().use { input -> input.copyTo(stream) }
                }
                true
            } catch (e: IOException) {
                Failures.log(TAG, "Saving an attachment", e)
                false
            } catch (e: SecurityException) {
                Failures.log(TAG, "Saving an attachment", e)
                false
            }
        }

    /**
     * Offer [unopened] to the share sheet, so another app can take it - a
     * cloud drive, mail, or another device. The cache names files after their
     * id, so a copy under the attachment's own name is what is shared: that
     * name is what the receiving app shows and keeps. Each copy is staged in
     * a directory of its own. The type stays coerced, as for viewing.
     *
     * @return whether the share sheet opened.
     */
    suspend fun share(context: Context, unopened: UnopenedFile): Boolean {
        val named = try {
            withContext(Dispatchers.IO) {
                val cache = File(context.cacheDir, CACHE_DIR)
                // The grant a recipient is handed names the copy's path, which
                // the provider resolves on every read: a later share of the
                // same name at the same path, for this account or the next,
                // would be read through every earlier recipient's grant.
                val dir = File(File(cache, SHARED_DIR), UUID.randomUUID().toString()).apply { mkdirs() }
                val copy = unopened.file.copyTo(File(dir, safeName(unopened.name)))
                // Pruned after the copy: the file being shared may be old
                // enough to go itself.
                prune(cache, System.currentTimeMillis())
                copy
            }
        } catch (e: IOException) {
            Failures.log(TAG, "Staging an attachment for sharing", e)
            return false
        }
        val uri = try {
            FileProvider.getUriForFile(
                context,
                context.packageName + AUTHORITY_SUFFIX,
                named,
            )
        } catch (e: IllegalArgumentException) {
            Failures.log(TAG, "Serving a shared attachment through the FileProvider", e)
            return false
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = unopened.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(unopened.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, unopened.name).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(chooser)
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }

    /**
     * The on-disk name for a caller-supplied one: a name carrying `../` would
     * otherwise resolve outside the cache directory the FileProvider serves,
     * and `.` or `..` alone, which the replacement keeps, names the directory
     * itself or its parent rather than a file in it.
     */
    internal fun safeName(fileName: String): String {
        val safe = fileName.replace(UNSAFE_FILENAME, "_").takeLast(120)
        return if (safe.isBlank() || safe == "." || safe == "..") "download" else safe
    }

    /**
     * Delete every file downloaded or staged here, for an account signing out
     * or another taking its place: [download] hands a held copy to a viewer
     * without asking the server. Blocking: call it off the main thread.
     */
    fun forget(context: Context) {
        File(context.cacheDir, CACHE_DIR).deleteRecursively()
    }

    /**
     * Delete the files in [dir], and in the directories under it (each
     * account's downloads, the shared copies, the bytes handed to
     * [cacheBytes]), last written more than [AGE] before [now], and the
     * directories [cacheBytes] and [share] made, one for each copy, that this
     * leaves empty, or that are as old and empty: one made since may be about
     * to be written in.
     */
    internal fun prune(dir: File, now: Long) {
        val apart = setOf<File?>(File(dir, BYTES_DIR), File(dir, SHARED_DIR))
        val emptied = HashSet<File>()
        for (file in dir.walkBottomUp()) {
            if (file.isFile) {
                if (now - file.lastModified() > AGE && file.delete()) file.parentFile?.let { parent -> emptied += parent }
            } else if (file.parentFile in apart && file.list().isNullOrEmpty() && (file in emptied || now - file.lastModified() > AGE)) {
                file.delete()
            }
        }
    }

    /**
     * The directory in [cache] that [download] files [account]'s copies in,
     * so a copy fetched with one account's credential is never handed to
     * another's view, even one an account switch it raced left behind. Named
     * by a digest of the account: no account can name another directory, and
     * a viewer handed a copy is not handed the account with it.
     */
    internal fun holder(cache: File, account: String?): File {
        if (account == null) return File(cache, NONE)
        val digest = MessageDigest.getInstance("SHA-256").digest(account.toByteArray())
        return File(cache, digest.take(16).joinToString("") { byte -> "%02x".format(byte) })
    }

    private fun sessions(context: Context) = EntryPointAccessors
        .fromApplication(context.applicationContext, SessionEntryPoint::class.java)
        .sessionManager()

    /**
     * Hand [file] to a viewer through the FileProvider: [OpenResult.FAILED]
     * for a file outside the provider's roots, which it refuses.
     */
    internal fun launch(context: Context, file: File, mime: String): OpenResult {
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                context.packageName + AUTHORITY_SUFFIX,
                file,
            )
            // launch-ok: content: FileProvider URI, with the type held to the MimeSafety allowlist
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(view)
            OpenResult.OPENED
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No app can open $mime")
            OpenResult.NO_APP
        } catch (e: IllegalArgumentException) {
            // FileProvider refuses a path outside its configured roots.
            Failures.log(TAG, "Serving an attachment through the FileProvider", e)
            OpenResult.FAILED
        }
    }

    /** Anything outside this class is replaced before a value reaches a path. */
    private val UNSAFE_FILENAME = Regex("[^A-Za-z0-9._-]")

    /**
     * The request for [model] on [server]: one of the app's own addresses is
     * marked for the asset client to send with [account]'s credential.
     */
    internal fun downloadRequest(model: Any, server: String, account: String?): Request {
        val own = model as? OwnedAddress
        val request = Request.Builder().url(resolved(server, own?.address ?: model.toString()))
        for ((name, value) in assetHeaders(own, account)) request.header(name, value)
        return request.build()
    }

    /**
     * A download: the copy written, and the attachment as the response named
     * and typed it ([answered]).
     */
    internal data class Download(val file: File, val attachment: Attachment)

    /** [model], [attachment]'s bytes, from [server] through [client] as [account], in [cache]. */
    internal fun download(cache: File, client: OkHttpClient, server: String, account: String?, model: Any, attachment: Attachment): File =
        fetch(cache, client, server, account, model, attachment).file

    /** [download], with the attachment as the response named and typed it. */
    internal fun fetch(cache: File, client: OkHttpClient, server: String, account: String?, model: Any, attachment: Attachment): Download {
        val now = System.currentTimeMillis()
        prune(cache, now)
        val holder = holder(cache, account).apply { mkdirs() }
        val kept = File(holder, cacheName(attachment))
        // Reuse an already-downloaded copy when its size matches the server's,
        // and keep it from the next prune. With no account known, sessions
        // cannot be told apart, so none reuses another's copy.
        if (account != null && kept.exists() && attachment.size > 0 && kept.length() == attachment.size) {
            kept.setLastModified(now)
            return Download(kept, attachment)
        }
        client.newCall(downloadRequest(model, server, account)).execute().use { response ->
            if (!response.isSuccessful) {
                throw StatusException(response.code)
            }
            val named = answered(attachment, response.header("Content-Type"), response.header("Content-Disposition"))
            val target = File(holder, cacheName(named))
            target.outputStream().use { out -> response.body.byteStream().copyTo(out) }
            return Download(target, named)
        }
    }

    /**
     * [attachment] as the response serving it names and types it, for one
     * the caller knows only by its address, with no type of its own (a link
     * in a page's text, named by the link's words): the [type] the server
     * sent, and the name its [disposition] gives, else the given name with
     * the type's extension where it has none, so a viewer is offered and a
     * copy saved or shared keeps an extension. An attachment that has a type
     * is the server's own record and stays as it is. Both values remain
     * peer-controlled: [cacheName] and [safeName] clean the name before it
     * reaches a path, [mimeType] coerces the type, and only a type that
     * survives coercion lends its extension.
     */
    internal fun answered(attachment: Attachment, type: String?, disposition: String?): Attachment {
        if (attachment.type.isNotBlank()) return attachment
        val stated = type?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val base = disposition?.let(::dispositionName).orEmpty().ifBlank { attachment.name }.ifBlank { attachment.id }
        val types = MimeTypeMap.getSingleton()
        val safe = coerceMimeType(stated)
        val extension = if (safe == OPAQUE_MIME) null else types.getExtensionFromMimeType(safe)
        val known = types.getMimeTypeFromExtension(base.substringAfterLast('.', "").lowercase()) != null
        val name = if (extension != null && !known) "$base.$extension" else base
        return attachment.copy(name = name, type = stated)
    }

    /**
     * The file name a Content-Disposition [header] gives: `filename*`'s
     * (RFC 5987, percent-encoded in the charset it names) before
     * `filename`'s, quoted or not; "" when it gives none.
     */
    internal fun dispositionName(header: String): String {
        var plain = ""
        for (match in DISPOSITION_NAME.findAll(header)) {
            val starred = match.groupValues[1].isNotEmpty()
            val quoted = match.groups[2]?.value
            val value = quoted?.replace(ESCAPED, "$1") ?: match.groupValues[3].trim()
            if (starred) {
                val charset = value.substringBefore('\'', "UTF-8").ifBlank { "UTF-8" }
                val encoded = value.substringAfter("''", value.substringAfterLast('\''))
                val decoded = try {
                    URLDecoder.decode(encoded.replace("+", "%2B"), charset)
                } catch (e: Exception) {
                    ""
                }
                if (decoded.isNotBlank()) return decoded
            } else if (plain.isEmpty()) {
                plain = value
            }
        }
        return plain
    }

    /** A `filename` or `filename*` parameter: whether starred, then its quoted or bare value. */
    private val DISPOSITION_NAME = Regex("""(?i);\s*filename(\*?)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;]*))""")

    /** A backslash escape inside a quoted parameter value. */
    private val ESCAPED = Regex("""\\(.)""")

    /**
     * Stable per-attachment cache filename, id-prefixed to avoid collisions.
     * The id is server-supplied and lands in a path written before any
     * FileProvider check, so it is sanitised like the name - a `../` would
     * escape the cache directory.
     */
    private fun cacheName(attachment: Attachment): String {
        val safe = attachment.name.ifBlank { attachment.id }
            .replace(UNSAFE_FILENAME, "_")
            .takeLast(100)
        val id = attachment.id.replace(UNSAFE_FILENAME, "_").takeLast(64)
        return "${id}_$safe"
    }

    /**
     * The server MIME type, else one inferred from the filename, coerced to
     * something safe to view. Both inputs are peer-controlled; see
     * [coerceMimeType].
     */
    private fun mimeType(attachment: Attachment): String {
        val stated = attachment.type.ifBlank {
            val ext = attachment.name.substringAfterLast('.', "").lowercase()
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).orEmpty()
        }
        return coerceMimeType(stated)
    }
}
