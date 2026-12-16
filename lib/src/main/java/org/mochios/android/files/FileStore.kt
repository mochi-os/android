// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.files

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Documents, cache staging and multipart building over `ContentResolver`. Every
 * upload goes through here so each part keeps the real filename and MIME type:
 * the server stores both, and losing them leaves an attachment unrecognisable.
 */
@Singleton
class FileStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {

    private val staging = Staging(context, Staging.PICKED)

    // ---- Documents ----

    /** What a bounded read of a document found. */
    sealed interface Reading {
        data class Text(val text: String) : Reading

        /** Longer than the limit asked for; nothing past it was kept. */
        data object Large : Reading

        /** Gone, not permitted, or failed part way. */
        data object Failed : Reading
    }

    /**
     * Reads the document at [uri] as UTF-8 text, but never more than [limit]
     * bytes of it: a longer one answers [Reading.Large] having read one byte
     * past the limit, so a large file picked by mistake is refused rather
     * than read whole into memory.
     */
    suspend fun readText(uri: Uri, limit: Int): Reading = context.contentResolver.readText(uri, limit)

    suspend fun writeText(uri: Uri, text: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val stream = openTruncated(uri) ?: return@withContext false
            stream.use { output -> output.write(text.toByteArray()) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Reads the document at [uri], unwrapping it first when it is a zip, and
     * never more than [limit] bytes of the text: a longer one, or a zip whose
     * text inflates past the limit, answers [Reading.Large].
     * Zip-ness is decided on the leading bytes: neither the name nor the
     * provider's type survives a trip through every file manager and mail app.
     */
    suspend fun readTextOrZipped(uri: Uri, limit: Int): Reading = withContext(Dispatchers.IO) {
        try {
            val input = context.contentResolver.openInputStream(uri) ?: return@withContext Reading.Failed
            input.use { opened ->
                val stream = opened.buffered()
                if (isZip(stream)) unzipText(stream, limit) else bounded(stream, limit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Reading.Failed
        }
    }

    /** True when the document at [uri] is a zip, judged on its leading bytes. */
    suspend fun isZipped(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> isZip(input.buffered()) } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Copies [source] into the document at [uri] as it arrives, so a
     * server-built export is never held in memory whole. Closing [source] is
     * the caller's job.
     */
    suspend fun writeStream(uri: Uri, source: InputStream): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val stream = openTruncated(uri) ?: return@withContext false
                stream.use { output -> source.copyTo(output) }
                true
            } catch (_: Exception) {
                false
            }
        }

    /**
     * The document at [uri] opened to be written from its start, emptied
     * first: a provider opening it "w" may keep what lies past the new end,
     * so a shorter file written over a longer one would keep the old one's
     * tail. A provider that refuses "wt" is asked for "w".
     */
    private fun openTruncated(uri: Uri): OutputStream? = try {
        context.contentResolver.openOutputStream(uri, "wt")
    } catch (_: FileNotFoundException) {
        context.contentResolver.openOutputStream(uri, "w")
    } catch (_: IllegalArgumentException) {
        context.contentResolver.openOutputStream(uri, "w")
    } catch (_: UnsupportedOperationException) {
        context.contentResolver.openOutputStream(uri, "w")
    }

    /**
     * Whether the document at [uri] is known to hold nothing: what the save
     * dialog makes for a new file, unlike one the user chose to replace.
     * False when its size cannot be read.
     */
    suspend fun empty(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            if (uri.scheme == "file") {
                val file = uri.path?.let(::File) ?: return@withContext false
                return@withContext file.isFile && file.length() == 0L
            }
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                index >= 0 && cursor.moveToFirst() && !cursor.isNull(index) && cursor.getLong(index) == 0L
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Names an export after its subject, e.g. `acme-design-2026-07-28.json`; a
     * blank [subject] becomes `unknown`.
     */
    fun exportFileName(
        subject: String?,
        kind: String,
        extension: String = "json",
        date: LocalDate = LocalDate.now()
    ): String {
        val slug = subject
            ?.lowercase()
            ?.replace(Regex("[^a-z0-9]+"), "-")
            ?.trim('-')
            ?.takeIf { value -> value.isNotEmpty() }
            ?: "unknown"
        return "$slug-$kind-$date.$extension"
    }

    /**
     * Names an export as the user wrote the subject: `Crm Testing.csv`. No
     * slug, kind or date - a spreadsheet is opened, not archived. Reserved
     * characters become spaces.
     */
    fun exportDisplayName(subject: String?, extension: String): String {
        val name = subject
            ?.replace(FILENAME_RESERVED, " ")
            ?.replace(WHITESPACE_RUN, " ")
            ?.trim()
            ?.takeIf { value -> value.isNotEmpty() }
            ?: "unknown"
        return "$name.$extension"
    }

    // ---- Names and types ----

    /**
     * A picked [uri]'s filename: the provider's display name, else the last
     * path segment, else [fallback]. An extension is added from the MIME type,
     * and `:` and `/` are stripped so the result is a valid cache filename.
     */
    suspend fun displayName(uri: Uri, fallback: String = "file"): String =
        withContext(Dispatchers.IO) { resolveName(uri, fallback) }

    /** MIME type the provider reports for [uri]; [DEFAULT_MIME] when unknown. */
    suspend fun mimeType(uri: Uri): String = withContext(Dispatchers.IO) {
        context.contentResolver.getType(uri) ?: DEFAULT_MIME
    }

    /** MIME type for [file], from its extension; [DEFAULT_MIME] when unknown. */
    fun mimeType(file: File): String {
        val ext = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: SUPPLEMENTAL_MIME_BY_EXT[ext]
            ?: DEFAULT_MIME
    }

    // ---- Cache staging ----

    /**
     * Copies [uri] into the app cache under its real name. Use this rather than
     * a hand-rolled copy: a temp file named from the document id loses the
     * extension, and the upload's MIME type degrades to [DEFAULT_MIME].
     */
    suspend fun cacheFile(uri: Uri, fallbackName: String = "file"): File? {
        var copied: File? = null
        try {
            return withContext(Dispatchers.IO) { copyToCache(uri, fallbackName).also { file -> copied = file } }
        } catch (e: CancellationException) {
            // The copy runs to its end, but a caller cancelled meanwhile is
            // thrown this instead of the file, so nothing else could delete it.
            copied?.let { file -> deleteAll(listOf(file)) }
            throw e
        }
    }

    /**
     * Copies each of [uris] into the cache in order; callers must [deleteAll]
     * them after the upload. Throws when one cannot be opened, so a picked
     * attachment is never silently dropped, and cleans up what was cached
     * first. A caller cancelled meanwhile is thrown the cancellation, and what
     * was copied is deleted, as no caller holds it to delete.
     */
    suspend fun cacheFiles(uris: List<Uri>, fallbackName: String = "file"): List<File> {
        val files = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                for (uri in uris) {
                    ensureActive()
                    val file = copyToCache(uri, fallbackName)
                    if (file == null) {
                        files.forEach { cached -> cached.delete() }
                        throw IOException("Cannot read $uri")
                    }
                    files.add(file)
                }
                files.toList()
            }
        } catch (e: CancellationException) {
            deleteAll(files)
            throw e
        }
    }

    /**
     * Deletes each temp [files], ignoring individual failures. It runs to its
     * end whatever cancels its caller, and returns as it would otherwise: it
     * is the cleanup a `finally` runs, and in a cancelled coroutine a plain
     * switch to the IO dispatcher throws before it begins, leaving the staged
     * copies in the cache.
     */
    suspend fun deleteAll(files: List<File>) {
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                files.forEach { file -> file.delete() }
            }
        }
    }

    // ---- Multipart ----

    /**
     * A multipart part from [file] under form field [field]. [mimeType]
     * overrides the type inferred from the extension. With a [tracker], the
     * file joins the upload it is showing and its bytes are counted as sent.
     */
    fun filePart(
        field: String,
        file: File,
        mimeType: String? = null,
        tracker: UploadTracker? = null,
    ): MultipartBody.Part {
        val type = mimeType ?: mimeType(file)
        val body = file.asRequestBody(type.toMediaTypeOrNull())
        return MultipartBody.Part.createFormData(
            field,
            file.name,
            counted(body, file.name, file.length(), tracker),
        )
    }

    /** [filePart] for each of [files], under the same form [field]. */
    fun fileParts(
        field: String,
        files: List<File>,
        tracker: UploadTracker? = null,
    ): List<MultipartBody.Part> =
        files.map { file -> filePart(field, file, tracker = tracker) }

    fun bytesPart(
        field: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        tracker: UploadTracker? = null,
    ): MultipartBody.Part {
        val body = bytes.toRequestBody(mimeType.toMediaTypeOrNull())
        return MultipartBody.Part.createFormData(
            field,
            fileName,
            counted(body, fileName, bytes.size.toLong(), tracker),
        )
    }

    // ---- Internals ----

    /** [body] counted into [tracker]'s upload as [name], or as it is without one. */
    private fun counted(body: RequestBody, name: String, size: Long, tracker: UploadTracker?): RequestBody =
        if (tracker == null) body else CountedBody(body, tracker.add(name, size))

    /** True when [stream] starts with a zip's local file header signature. */
    private fun isZip(stream: BufferedInputStream): Boolean {
        stream.mark(ZIP_MAGIC.size)
        val header = ByteArray(ZIP_MAGIC.size)
        val read = stream.read(header)
        stream.reset()
        return read == ZIP_MAGIC.size && header.contentEquals(ZIP_MAGIC)
    }

    /**
     * The text in a zipped export: the JSON entry, else the first real file,
     * each read no further than one byte past [limit]. Directories and
     * `__MACOSX` are skipped.
     */
    private suspend fun unzipText(stream: InputStream, limit: Int): Reading {
        val zip = ZipInputStream(stream)
        var fallback: Reading = Reading.Failed
        var entry = zip.nextEntry
        while (entry != null) {
            val name = entry.name
            if (!entry.isDirectory && !name.startsWith(MAC_METADATA_DIR)) {
                if (name.endsWith(".json", ignoreCase = true)) {
                    return bounded(zip, limit)
                }
                if (fallback == Reading.Failed) {
                    fallback = bounded(zip, limit)
                }
            }
            entry = zip.nextEntry
        }
        return fallback
    }

    private fun resolveName(uri: Uri, fallback: String): String {
        val resolver = context.contentResolver
        val displayName = resolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            }
        var name = (displayName ?: uri.lastPathSegment ?: fallback)
            .substringAfterLast('/')
            .replace(':', '_')
        if (!name.contains('.')) {
            val mime = resolver.getType(uri)
            val ext = mime?.let { type -> MimeTypeMap.getSingleton().getExtensionFromMimeType(type) }
                ?: mime?.let { type -> SUPPLEMENTAL_EXT_BY_MIME[type] }
            if (!ext.isNullOrBlank()) {
                name = "$name.$ext"
            }
        }
        return name.ifBlank { fallback }
    }

    /**
     * [uri] copied into the cache's staging directory ([Staging.PICKED]), or
     * null when it cannot be read: gone, no longer permitted, or failing part
     * way. The provider is another app's code and can fail any way it likes,
     * saying so by throwing (an unknown URI, a revoked grant, an unchecked
     * exception of its own) as often as by answering null, and a copy cut
     * short leaves nothing behind.
     */
    internal fun copyToCache(uri: Uri, fallbackName: String): File? {
        val resolver = context.contentResolver
        var target: File? = null
        return try {
            val directory = staging.directory()
            // Two picked files can share a display name; writing to the same
            // path would upload one file's bytes twice. Disambiguate with a
            // counter before the extension.
            var candidate = File(directory, resolveName(uri, fallbackName))
            var counter = 2
            while (candidate.exists()) {
                val extension = candidate.extension
                val stem = candidate.nameWithoutExtension
                val name = if (extension.isEmpty()) "$stem-$counter" else "$stem-$counter.$extension"
                candidate = File(directory, name)
                counter++
            }
            target = candidate
            resolver.openInputStream(uri)?.use { input ->
                candidate.outputStream().use { output -> input.copyTo(output) }
                candidate
            }
        } catch (e: CancellationException) {
            target?.delete()
            throw e
        } catch (e: Exception) {
            target?.delete()
            null
        }
    }

    companion object {

        /**
         * The most core takes in a request body that is not a file upload
         * (its web_body_maximum): a text sent in a form field is no longer.
         */
        const val FORM_LIMIT = 1 shl 20

        /** Fallback content type when a real MIME type can't be determined. */
        const val DEFAULT_MIME = "application/octet-stream"

        // "PK" — the signature every zip opens with.
        private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

        // Resource-fork folder a Mac adds when it re-zips an archive.
        private const val MAC_METADATA_DIR = "__MACOSX/"

        // Characters no common file system takes in a name, and control codes.
        private val FILENAME_RESERVED = Regex("""[\\/:*?"<>|]|\p{Cntrl}""")

        private val WHITESPACE_RUN = Regex("""\s+""")

        // Types Android's MimeTypeMap commonly omits (mainly Office formats).
        // Kept here so a File-based upload keeps the right type instead of
        // degrading to application/octet-stream when the extension round-trips
        // through MimeTypeMap.
        private val SUPPLEMENTAL_MIME_BY_EXT = mapOf(
            "doc" to "application/msword",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "xls" to "application/vnd.ms-excel",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "ppt" to "application/vnd.ms-powerpoint",
            "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "csv" to "text/csv",
        )
        private val SUPPLEMENTAL_EXT_BY_MIME =
            SUPPLEMENTAL_MIME_BY_EXT.entries.associate { (ext, mime) -> mime to ext }
    }
}
