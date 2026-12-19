// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.android.files

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A text file read with a limit is read no further than one byte past it: a
 * large file picked by mistake is refused rather than read whole into memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BoundedReadTest {
    private val context = RuntimeEnvironment.getApplication()
    private val store = FileStore(context)

    private fun document(name: String, open: () -> InputStream): Uri {
        val uri = Uri.parse("content://org.example.documents/$name")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { open() }
        return uri
    }

    /** A stream that never ends, counting what it gave. */
    private class Endless : InputStream() {
        var given = 0L

        override fun read(): Int {
            given++
            return 'x'.code
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            buffer.fill('x'.code.toByte(), offset, offset + length)
            given += length
            return length
        }
    }

    @Test
    fun `a file within the limit is read whole`() {
        val text = "{\"type\": \"service_account\", \"name\": \"Zoë\"}"
        val uri = document("small.json") { ByteArrayInputStream(text.toByteArray()) }
        assertEquals(FileStore.Reading.Text(text), runBlocking { store.readText(uri, text.toByteArray().size) })
    }

    @Test
    fun `a file past the limit is refused, read no further than one byte past it`() {
        val endless = Endless()
        val uri = document("endless.json") { endless }
        assertEquals(FileStore.Reading.Large, runBlocking { store.readText(uri, 100_000) })
        assertEquals(100_001L, endless.given)
    }

    @Test
    fun `a file past the limit is refused before its buffer grows past what the limit needs`() {
        val limit = 4 shl 20
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.currentThreadAllocatedBytes
        assertEquals(FileStore.Reading.Large, runBlocking { bounded(Endless(), limit) })
        val allocated = threads.currentThreadAllocatedBytes - before
        // Growing to the limit's size allocates about twice the limit, every
        // smaller buffer along the way included; doubling once more to keep
        // the byte past it would take the total to four times.
        assertTrue("THE POINT: allocated $allocated bytes for a $limit byte limit", allocated < 3L * limit)
    }

    @Test
    fun `a file that cannot be opened is a failed read`() {
        val uri = document("gone.json") { throw FileNotFoundException("gone") }
        assertEquals(FileStore.Reading.Failed, runBlocking { store.readText(uri, 10) })
    }

    private fun zipped(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun `a plain backup past the limit is refused, read no further than a buffer past it`() {
        val endless = Endless()
        val uri = document("endless.json") { endless }
        assertEquals(FileStore.Reading.Large, runBlocking { store.readTextOrZipped(uri, 100_000) })
        // THE POINT: the read stops at the limit, not at the end of a file that has none.
        assertTrue(endless.given <= 100_001L + 8192)
    }

    @Test
    fun `a zipped backup whose JSON inflates past the limit is refused`() {
        // A megabyte of one letter deflates to about a kilobyte: the zip is small, its text is not.
        val bomb = zipped("backup.json" to ByteArray(1 shl 20) { 'x'.code.toByte() })
        assertTrue(bomb.size < 10_000)
        val uri = document("bomb.zip") { ByteArrayInputStream(bomb) }
        assertEquals(FileStore.Reading.Large, runBlocking { store.readTextOrZipped(uri, 100_000) })
    }

    @Test
    fun `a zipped backup within the limit answers its JSON entry`() {
        val json = "{\"name\": \"Zoë\"}"
        val archive = zipped(
            "__MACOSX/._backup.json" to "metadata".toByteArray(),
            "readme.txt" to "not the backup".toByteArray(),
            "backup.json" to json.toByteArray(),
        )
        val uri = document("backup.zip") { ByteArrayInputStream(archive) }
        assertEquals(FileStore.Reading.Text(json), runBlocking { store.readTextOrZipped(uri, 100_000) })
    }
}
