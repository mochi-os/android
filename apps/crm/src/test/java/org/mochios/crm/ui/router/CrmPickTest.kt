// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.router

import android.os.Looper
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.ui.components.LastViewedStore
import org.mochios.crm.R
import org.mochios.crm.api.CrmsApi
import org.mochios.crm.model.Crm
import org.mochios.crm.repository.CrmsRepository
import org.mochios.crm.ui.crm.CrmScreen
import org.mochios.crm.ui.crmlist.CrmListViewModel
import org.mochios.crm.ui.crmlist.CrmListUiState
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * The CRM the app opens on is the one last picked in the drawer or the
 * All CRMs list: leaving or deleting it forgets it, and so does finding it
 * gone from the user's CRMs. Opening one from a notification or a link
 * leaves the pick alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrmPickTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val item = Crm(id = "1EntityId", fingerprint = "fp")
    private lateinit var server: MockWebServer

    @Before
    fun begin() {
        LastViewedStore.forget(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path.orEmpty().startsWith("/crm/-/list")) {
                    MockResponse().setBody("""{"data": {"crms": [{"id": "1EntityId", "fingerprint": "fp", "name": "Mine"}]}}""")
                } else {
                    MockResponse().setResponseCode(404)
                }
        }
        server.start()
    }

    @After
    fun end() {
        server.shutdown()
    }

    /** Runs the main looper the network's answers resume on until [done]. */
    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!done()) {
            rule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /** The screen with nothing chosen, its drawer open on the user's CRMs; [onSelect] hears each it moves to, "all" for All. */
    private fun drawer(onSelect: (String) -> Unit): CrmListViewModel {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/crm/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(CrmsApi::class.java)
        val session = SessionManager(context)
        runBlocking { session.setServerUrl(server.url("/").toString().trimEnd('/')) }
        val list = CrmListViewModel(CrmsRepository(api, FileStore(context), context, session))
        rule.setContent {
            CrmScreen(
                crmId = "",
                onSelectCrm = onSelect,
                onSelectAll = { onSelect("all") },
                onFindCrms = {},
                onCreateCrm = {},
                onSettings = {},
                onDesign = {},
                onAddColumn = { _, _, _ -> },
                onOpenNotifications = {},
                listViewModel = list,
            )
        }
        until { list.uiState.value.loaded }
        return list
    }

    @Test
    fun `a CRM picked in the drawer is the one the app opens on`() {
        val moved = mutableListOf<String>()
        drawer { id -> moved += id }
        rule.onNodeWithText("Mine").performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: the pick is kept", "fp", LastViewedStore.get(context, CRM_FEATURE))
        assertEquals(listOf("fp"), moved)
    }

    @Test
    fun `All CRMs picked in the drawer is what the app opens on`() {
        val moved = mutableListOf<String>()
        drawer { id -> moved += id }
        LastViewedStore.set(context, CRM_FEATURE, "fp")
        assertEquals("CONTROL: the CRM seeded is held", "fp", LastViewedStore.get(context, CRM_FEATURE))
        rule.onNodeWithText(context.getString(R.string.crm_all_crms)).performClick()
        rule.waitForIdle()
        assertEquals(LastViewedStore.ALL, LastViewedStore.get(context, CRM_FEATURE))
        assertEquals(listOf("all"), moved)
    }

    @Test
    fun `the list says when it has read the user's CRMs`() {
        assertFalse(CrmListUiState().loaded)
        drawer {}
    }

    @Test
    fun `a router with no CRM picked opens the drawer, not All CRMs`() {
        assertEquals("", LastViewedStore.restore(context, CRM_FEATURE, none = ""))
    }

    @Test
    fun `leaving the picked CRM forgets it, whichever of its names was picked`() {
        LastViewedStore.set(context, CRM_FEATURE, "fp")
        assertEquals("CONTROL: the CRM seeded is held", "fp", LastViewedStore.get(context, CRM_FEATURE))
        forgetCrm(context, "1EntityId", item)
        assertNull(LastViewedStore.get(context, CRM_FEATURE))
        LastViewedStore.set(context, CRM_FEATURE, "1EntityId")
        forgetCrm(context, "fp", item)
        assertNull(LastViewedStore.get(context, CRM_FEATURE))
    }

    @Test
    fun `leaving another CRM keeps the pick`() {
        LastViewedStore.set(context, CRM_FEATURE, "other")
        forgetCrm(context, "fp", item)
        assertEquals("other", LastViewedStore.get(context, CRM_FEATURE))
    }

    @Test
    fun `a CRM is gone once the server has none, or the user's CRMs are read without it`() {
        assertTrue(crmMissing("fp", notFound = true, crms = null))
        assertTrue(crmMissing("fp", notFound = false, crms = listOf(Crm(id = "other", fingerprint = "op"))))
    }

    @Test
    fun `a CRM is not gone while the user's CRMs are unread, or when they hold it by either name`() {
        assertFalse(crmMissing("fp", notFound = false, crms = null))
        assertFalse(crmMissing("fp", notFound = false, crms = listOf(item)))
        assertFalse(crmMissing("1EntityId", notFound = false, crms = listOf(item)))
        assertFalse(crmMissing(LastViewedStore.ALL, notFound = true, crms = emptyList()))
    }
}
