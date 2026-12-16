// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID

// Sharing something an app holds hands over a copy of it: its words and the
// address of its page, through the system share sheet, with nothing tying
// what is sent back to where it came from, so a later edit never reaches an
// earlier share. Mochi is one of the sheet's destinations (ShareActivity),
// and posts it to a feed or sends it in a chat.

/**
 * What an app shares: its [text], the address [url] of its page, and for a
 * whole feed, forum, wiki, project or CRM the mochi:// [link] another server
 * joins it by, which is what other apps receive in its place.
 */
data class Shared(
    val text: String,
    val url: String = "",
    val link: String = "",
)

/** The words of a share as Mochi's own destination reads them, beside [Intent.EXTRA_TEXT]. */
const val EXTRA_WORDS = "org.mochios.share.WORDS"

/** The address of the shared item's page, as Mochi's own destination reads it. */
const val EXTRA_ADDRESS = "org.mochios.share.ADDRESS"

/**
 * A share as one message: its words, then after a blank line its address
 * where the words do not already hold it, as the web's shareMessage writes it.
 */
fun shareMessage(text: String, url: String): String {
    val words = text.trim()
    if (url.isEmpty() || words.contains(url)) return words
    return if (words.isEmpty()) url else "$words\n\n$url"
}

/**
 * The system share sheet for [shared]. Other apps receive its message, or the
 * mochi:// link of a whole entity; Mochi's own destination reads the words
 * and the address apart. Its first line names the sheet's preview: Android 10
 * and later ignore a chooser's title, and read "Sharing text" without one.
 */
fun chooser(shared: Shared): Intent {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shared.link.ifEmpty { shareMessage(shared.text, shared.url) })
        shared.text.lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
            putExtra(Intent.EXTRA_TITLE, title)
        }
        putExtra(EXTRA_WORDS, shared.text)
        putExtra(EXTRA_ADDRESS, shared.url)
    }
    return Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Open the system share sheet for [shared]. */
fun share(context: Context, shared: Shared) {
    context.startActivity(chooser(shared))
}

/**
 * Open the system share sheet for each share [shares] sends: what a view model
 * readies once it has read what it needs, such as a whole entity's link.
 */
@Composable
fun ShareSheet(shares: Flow<Shared>) {
    val context = LocalContext.current
    LaunchedEffect(shares) {
        shares.collect { shared -> share(context, shared) }
    }
}

/**
 * Feeds' new post screen, filled in with what [Shares] holds under [share]:
 * its words, then its address beneath them, and its images. Nothing is posted
 * until the user posts it.
 */
fun feedShareLink(share: String): String = link("feeds/share", share)

/**
 * Chat's choice of chat, whose message box the chosen one opens filled in
 * with what [Shares] holds under [share]. Nothing is sent until the user
 * sends it.
 */
fun chatShareLink(share: String): String = link("chat/share", share)

private fun link(base: String, share: String): String =
    if (share.isEmpty()) base else "$base?share=" + URLEncoder.encode(share, Charsets.UTF_8.name())

/** A share as the composer that takes it reads it: its [text], its [url], and this app's copies of its [images]. */
data class Taken(
    val text: String = "",
    val url: String = "",
    val images: List<Uri> = emptyList(),
)

/**
 * What is shared to Mochi, on its way to the composer that takes it, kept on
 * disk so a share outlives the process, as it does when signing in comes
 * between: each share's words and copies of its images sit in a folder of
 * this app's cache named by a random token, which the share's link carries
 * alone, so the link, and the intent, saved state and navigation argument
 * that carry it, stay a few dozen bytes whatever is shared. A link names only
 * a token, so one from anywhere else, a notification's included, can name no
 * file of its own; a share is taken once, and its files go once the composer
 * that took them lets them go. Anything left a day, a share never taken or
 * one whose composer's process died, is cleared as the next share is taken.
 */
object Shares {
    /** How long a share's files are kept, whether taken or not. */
    internal const val KEPT = 24 * 60 * 60 * 1000L

    /**
     * The key under which a composer notes in its saved state that it took
     * its share, so that restored after its process ended it reads the share
     * again ([take]) rather than finding it gone.
     */
    const val TAKEN = "taken"

    /** A token as [hold] makes one: nothing that could name another folder. */
    private val TOKEN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** The file of a share holding its words and address. */
    private const val WORDS = "words.json"

    /** The start of the name of each image a share holds. */
    private const val IMAGE = "image-"

    /** The cache folder shares are kept in. */
    fun folder(context: Context): File = File(context.cacheDir, "shares")

    private fun taken(context: Context, token: String): File = File(folder(context), "$token.taken")

    /**
     * Hold [received]: its words and address, and copies of its images, each
     * named by its place and its type, never by the name its source gives
     * it; answers the share's token, or "" when it holds nothing that could
     * be kept.
     */
    fun hold(context: Context, received: Received): String {
        if (received.text.isEmpty() && received.url.isEmpty() && received.images.isEmpty()) return ""
        val token = UUID.randomUUID().toString()
        val share = File(folder(context), token)
        if (!share.mkdirs()) return ""
        if (received.text.isNotEmpty() || received.url.isNotEmpty()) {
            val written = try {
                File(share, WORDS).writeText(JSONObject().put("text", received.text).put("url", received.url).toString())
                true
            } catch (_: IOException) {
                false
            }
            if (!written) {
                share.deleteRecursively()
                return ""
            }
        }
        val resolver = context.contentResolver
        received.images.forEachIndexed { index, image ->
            val extension = resolver.getType(image)?.let { type -> MimeTypeMap.getSingleton().getExtensionFromMimeType(type) }
            val file = File(share, "$IMAGE${index + 1}" + if (extension.isNullOrEmpty()) "" else ".$extension")
            // Another app's provider can fail any way it likes; that image is left out.
            val copied = try {
                resolver.openInputStream(image)?.use { input -> file.outputStream().use { output -> input.copyTo(output) } } != null
            } catch (_: Exception) {
                false
            }
            if (!copied) file.delete()
        }
        if (share.listFiles().isNullOrEmpty()) {
            share.deleteRecursively()
            return ""
        }
        return token
    }

    /**
     * The share [token] names, once, for this app's composers to read; null
     * for a token not held or already taken. Each image keeps the extension
     * of its type, which names it and its upload. The composer [release]s the
     * share when it is done. [again] reads a share already taken: the
     * composer's own, which it took before its process ended ([TAKEN]).
     */
    fun take(context: Context, token: String?, again: Boolean = false): Taken? {
        sweep(context)
        if (token == null || !TOKEN.matches(token)) return null
        val taken = taken(context, token)
        if (!again) {
            val held = File(folder(context), token)
            if (!held.isDirectory || !held.renameTo(taken)) return null
            // Kept a day from now, while the composer has it.
            taken.setLastModified(System.currentTimeMillis())
        } else if (!taken.isDirectory) {
            return null
        }
        val words = try {
            File(taken, WORDS).takeIf { file -> file.isFile }?.let { file -> JSONObject(file.readText()) }
        } catch (_: Exception) {
            null
        }
        // In the order shared, by each one's place: by name, the tenth would come second.
        val images = taken.listFiles().orEmpty()
            .filter { file -> file.name.startsWith(IMAGE) }
            .sortedBy { file -> file.name.removePrefix(IMAGE).substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE }
            .map { file -> Uri.fromFile(file) }
        return Taken(words?.optString("text").orEmpty(), words?.optString("url").orEmpty(), images)
    }

    /** Delete the files the share [token] named, once the composer that took them is done. */
    fun release(context: Context, token: String?) {
        if (token == null || !TOKEN.matches(token)) return
        taken(context, token).deleteRecursively()
    }

    /** Clear every share left longer than [KEPT]. */
    private fun sweep(context: Context) {
        val now = System.currentTimeMillis()
        folder(context).listFiles()?.forEach { share ->
            if (now - share.lastModified() > KEPT) share.deleteRecursively()
        }
    }
}
