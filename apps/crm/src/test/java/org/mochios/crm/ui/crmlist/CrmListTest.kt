// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.crmlist

import android.net.Uri
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.crm.CrmServer
import org.mochios.crm.R
import org.mochios.crm.until
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.mochios.android.R as MochiR

/**
 * The CRM list says when an unsubscribe or a pull fails over it, and a new
 * CRM starts unlisted and for its members, one switch listing it and another
 * letting anyone view it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrmListTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private lateinit var server: CrmServer
    private val failures = mutableListOf<MochiError>()
    private val jobs = mutableListOf<Job>()

    @Before
    fun begin() {
        server = CrmServer(context)
        server.data("-/list", """{"crms": [{"id": "c1", "fingerprint": "fp1", "name": "Sales"}, {"id": "c2", "fingerprint": "fp2", "name": "Support"}]}""")
        server.data("-/create", """{"id": "c9", "fingerprint": "fp9"}""")
    }

    @After
    fun end() {
        jobs.forEach { job -> job.cancel() }
        server.stop()
    }

    private fun list(): CrmListViewModel {
        val model = CrmListViewModel(server.repository())
        jobs += CoroutineScope(Dispatchers.Main).launch { model.actionFailed.collect { failures += it } }
        until("the list") { model.uiState.value.crm.size == 2 }
        return model
    }

    @Test
    fun `a refused unsubscribe is said, and the row stays`() {
        val model = list()
        server.refuse("-/unsubscribe", "Owner cannot unsubscribe")
        model.unsubscribe("c2")
        until("the failure") { failures.isNotEmpty() }
        assertEquals("Owner cannot unsubscribe", failures.single().message)
        assertEquals(2, model.uiState.value.crm.size)
        assertNull(model.uiState.value.error)
    }

    @Test
    fun `a pull that fails over the list is said`() {
        val model = list()
        server.refuse("-/list", "Server busy", 503)
        model.refresh()
        until("the failure") { failures.isNotEmpty() }
        assertNull(model.uiState.value.error)
        assertEquals(2, model.uiState.value.crm.size)
    }

    // The form's two switches in the order it shows them: the listing, then
    // who may view. A row's label and switch are not one node, so the label
    // cannot pick its switch.
    private fun listing() = rule.onAllNodes(isToggleable())[0]
    private fun viewing() = rule.onAllNodes(isToggleable())[1]

    private fun create(search: Boolean, view: Boolean): String {
        val model = CreateCrmViewModel(server.repository())
        rule.setContent { CreateCrmScreen(onBack = {}, onCreated = {}, viewModel = model) }
        rule.waitForIdle()
        listing().assertIsOff()
        viewing().assertIsOff()
        if (search) listing().performClick()
        if (view) viewing().performClick()
        rule.onNode(hasSetTextAction()).performTextReplacement("Leads")
        rule.onNodeWithText(context.getString(R.string.crm_create_action)).performClick()
        until("the create") { server.of("-/create").isNotEmpty() }
        return server.of("-/create").single().body
    }

    @Test
    fun `a new CRM is unlisted and for its members unless a switch is turned on`() {
        val body = create(search = false, view = false)
        assertTrue(body, body.contains("privacy=private"))
        assertTrue("THE POINT: members only: $body", body.contains("readable=false"))
    }

    @Test
    fun `the search switch lists it and lets no one in`() {
        val body = create(search = true, view = false)
        assertTrue(body, body.contains("privacy=public"))
        assertTrue("THE POINT: listing grants nothing: $body", body.contains("readable=false"))
    }

    @Test
    fun `the view switch lets anyone view it, unlisted`() {
        val body = create(search = false, view = true)
        assertTrue(body, body.contains("privacy=private"))
        assertTrue("THE POINT: anyone may view: $body", body.contains("readable=true"))
    }

    @Test
    fun `the switches say what they do`() {
        val model = CreateCrmViewModel(server.repository())
        rule.setContent { CreateCrmScreen(onBack = {}, onCreated = {}, viewModel = model) }
        rule.waitForIdle()
        assertEquals("Allow anyone to search for CRM", context.getString(R.string.crm_create_allow_search))
        assertEquals("Allow anyone to view CRM", context.getString(R.string.crm_create_public))
        assertTrue(rule.onAllNodesWithText(context.getString(R.string.crm_create_allow_search)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(rule.onAllNodesWithText(context.getString(R.string.crm_create_public)).fetchSemanticsNodes().isNotEmpty())
    }

    /** A picked document the test serves as [bytes]. */
    private fun document(name: String, bytes: ByteArray): Uri {
        val uri = Uri.parse("content://org.example.documents/$name")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        return uri
    }

    @Test
    fun `a backup past what the server imports is refused unread, and one that is no backup says so`() {
        // A zip whose JSON inflates one megabyte past the server's import limit.
        val bomb = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("crm.json"))
                val block = ByteArray(1 shl 20) { ' '.code.toByte() }
                repeat((BACKUP_LIMIT shr 20) + 1) { zip.write(block) }
                zip.closeEntry()
            }
        }.toByteArray()
        val model = CreateCrmViewModel(server.repository())
        model.readBackup(document("large.zip", bomb))
        // Inflating 64 MB on a background thread outruns the default wait on
        // a busy machine; a passing run ends the wait as soon as it is said.
        until("the large backup's refusal", rounds = 6000) { model.uiState.value.backupReadFailed != null }
        assertEquals("THE POINT: said too large", MochiR.string.file_too_large, model.uiState.value.backupReadFailed)
        assertNull(model.uiState.value.backupPrefill)

        model.consumeBackupReadFailed()
        model.readBackup(document("notes.txt", "not a backup".toByteArray()))
        until("the stray file's refusal") { model.uiState.value.backupReadFailed != null }
        assertEquals(R.string.crm_design_import_failed, model.uiState.value.backupReadFailed)
    }
}
