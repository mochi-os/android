// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.router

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
import org.mochios.projects.R
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.model.Project
import org.mochios.projects.repository.ProjectsRepository
import org.mochios.projects.ui.project.ProjectScreen
import org.mochios.projects.ui.projectlist.ProjectListViewModel
import org.mochios.projects.ui.projectlist.ProjectListUiState
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * The project the app opens on is the one last picked in the drawer or the
 * All projects list: leaving or deleting it forgets it, and so does finding it
 * gone from the user's projects. Opening one from a notification or a link
 * leaves the pick alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectPickTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val item = Project(id = "1EntityId", fingerprint = "fp")
    private lateinit var server: MockWebServer

    @Before
    fun begin() {
        LastViewedStore.forget(context)
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path.orEmpty().startsWith("/projects/-/list")) {
                    MockResponse().setBody("""{"data": {"projects": [{"id": "1EntityId", "fingerprint": "fp", "name": "Mine"}]}}""")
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

    /** The screen with nothing chosen, its drawer open on the user's projects; [onSelect] hears each it moves to, "all" for All. */
    private fun drawer(onSelect: (String) -> Unit): ProjectListViewModel {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        val session = SessionManager(context)
        runBlocking { session.setServerUrl(server.url("/").toString().trimEnd('/')) }
        val list = ProjectListViewModel(ProjectsRepository(api, FileStore(context), context, session))
        rule.setContent {
            ProjectScreen(
                projectId = "",
                onSelectProject = onSelect,
                onSelectAll = { onSelect("all") },
                onFindProjects = {},
                onCreateProject = {},
                onSettings = {},
                onDesign = {},
                onAddColumn = { _, _, _ -> },
                onViewDiff = { _, _, _, _ -> },
                onOpenNotifications = {},
                listViewModel = list,
            )
        }
        until { list.uiState.value.loaded }
        return list
    }

    @Test
    fun `a project picked in the drawer is the one the app opens on`() {
        val moved = mutableListOf<String>()
        drawer { id -> moved += id }
        rule.onNodeWithText("Mine").performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: the pick is kept", "fp", LastViewedStore.get(context, PROJECTS_FEATURE))
        assertEquals(listOf("fp"), moved)
    }

    @Test
    fun `All projects picked in the drawer is what the app opens on`() {
        val moved = mutableListOf<String>()
        drawer { id -> moved += id }
        LastViewedStore.set(context, PROJECTS_FEATURE, "fp")
        assertEquals("CONTROL: the project seeded is held", "fp", LastViewedStore.get(context, PROJECTS_FEATURE))
        rule.onNodeWithText(context.getString(R.string.projects_all_projects)).performClick()
        rule.waitForIdle()
        assertEquals(LastViewedStore.ALL, LastViewedStore.get(context, PROJECTS_FEATURE))
        assertEquals(listOf("all"), moved)
    }

    @Test
    fun `the list says when it has read the user's projects`() {
        assertFalse(ProjectListUiState().loaded)
        drawer {}
    }

    @Test
    fun `a router with no project picked opens All projects`() {
        assertEquals(LastViewedStore.ALL, LastViewedStore.restore(context, PROJECTS_FEATURE))
    }

    @Test
    fun `leaving the picked project forgets it, whichever of its names was picked`() {
        LastViewedStore.set(context, PROJECTS_FEATURE, "fp")
        assertEquals("CONTROL: the project seeded is held", "fp", LastViewedStore.get(context, PROJECTS_FEATURE))
        forgetProject(context, "1EntityId", item)
        assertNull(LastViewedStore.get(context, PROJECTS_FEATURE))
        LastViewedStore.set(context, PROJECTS_FEATURE, "1EntityId")
        forgetProject(context, "fp", item)
        assertNull(LastViewedStore.get(context, PROJECTS_FEATURE))
    }

    @Test
    fun `leaving another project keeps the pick`() {
        LastViewedStore.set(context, PROJECTS_FEATURE, "other")
        forgetProject(context, "fp", item)
        assertEquals("other", LastViewedStore.get(context, PROJECTS_FEATURE))
    }

    @Test
    fun `a project is gone once the server has none, or the user's projects are read without it`() {
        assertTrue(projectMissing("fp", notFound = true, projects = null))
        assertTrue(projectMissing("fp", notFound = false, projects = listOf(Project(id = "other", fingerprint = "op"))))
    }

    @Test
    fun `a project is not gone while the user's projects are unread, or when they hold it by either name`() {
        assertFalse(projectMissing("fp", notFound = false, projects = null))
        assertFalse(projectMissing("fp", notFound = false, projects = listOf(item)))
        assertFalse(projectMissing("1EntityId", notFound = false, projects = listOf(item)))
        assertFalse(projectMissing(LastViewedStore.ALL, notFound = true, projects = emptyList()))
    }
}
