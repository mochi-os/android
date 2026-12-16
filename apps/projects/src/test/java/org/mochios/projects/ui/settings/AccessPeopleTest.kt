// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.settings

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.auth.SessionManager
import org.mochios.android.files.FileStore
import org.mochios.android.format.formatFingerprint
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.fingerprint
import org.mochios.projects.api.ProjectsApi
import org.mochios.projects.model.Person
import org.mochios.projects.repository.ProjectsRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/** The access tab's people: one with no name is named by their fingerprint, as the web names them, never by their id. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccessPeopleTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val server = MockWebServer()
    private lateinit var repository: ProjectsRepository

    @Before
    fun begin() {
        AppContext.set(context)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("""{"data": {}}""")
        }
        server.start()
        val api = Retrofit.Builder()
            .baseUrl(server.url("/projects/"))
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ProjectsApi::class.java)
        repository = ProjectsRepository(api, FileStore(context), context, SessionManager(context))
    }

    @After
    fun end() = server.shutdown()

    @Test
    fun `a person with no name is named by their fingerprint, never their id`() {
        val id = "1PersonEntityIdWithNoName"
        val model = ProjectSettingsViewModel(SavedStateHandle(mapOf("projectId" to "p1")), repository)
        val state = ProjectSettingsUiState(people = listOf(Person(id = id, name = ""), Person(id = "2Other", name = "Ann")))
        rule.setContent { AccessTab(uiState = state, viewModel = model) }
        rule.waitForIdle()
        // THE POINT
        rule.onNodeWithText(formatFingerprint(fingerprint(id))).assertExists()
        rule.onNodeWithText(id, substring = true).assertDoesNotExist()
        rule.onNodeWithText("Ann").assertExists()
    }
}
