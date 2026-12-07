// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.wikis.ui

import android.app.Application
import android.content.Intent
import android.text.Spanned
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager
import io.noties.markwon.core.spans.LinkSpan
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.AssetHttpEntryPoint
import org.mochios.android.api.OWNED
import org.mochios.android.auth.SessionEntryPoint
import org.mochios.android.auth.SessionManager
import org.mochios.android.ui.components.ClickableLinkTextView
import org.mochios.wikis.model.Attachment
import org.mochios.wikis.model.WikiInfo
import org.mochios.wikis.model.WikiPermissions
import org.mochios.wikis.ui.comments.CommentAttachments
import org.mochios.wikis.ui.components.LocalWikiContext
import org.mochios.wikis.ui.components.MarkdownContent
import org.mochios.wikis.ui.components.WikiContextValue
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * A wiki serves its files only to those who may read it, so a file opened
 * from a comment or from a page's link is fetched with the reader's
 * credential and handed to a viewer on the device; given to the browser, the
 * address answered "access denied" on every wiki not open to all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = WikiFilesTest.FilesApplication::class)
class WikiFilesTest {

    /**
     * The application the tests run in. The file opener asks the application
     * for its HTTP client and session through Hilt's entry points, which only
     * the app's generated application answers, so under a plain Application
     * every open threw before it fetched anything. This one answers them
     * itself; its client records each request and answers it with a file, so
     * nothing reaches a network.
     */
    class FilesApplication : Application(), GeneratedComponentManager<Any> {
        val requests = CopyOnWriteArrayList<Request>()

        private val component by lazy {
            object : GeneratedComponent, AssetHttpEntryPoint, SessionEntryPoint {
                private val sessions = SessionManager(this@FilesApplication)
                private val client = OkHttpClient.Builder().addInterceptor { chain ->
                    requests += chain.request()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("%PDF-1.4".toResponseBody("application/pdf".toMediaType()))
                        .build()
                }.build()

                override fun assetHttpClient(): OkHttpClient = client

                override fun sessionManager(): SessionManager = sessions
            }
        }

        override fun generatedComponent(): Any = component
    }

    @get:Rule
    val rule = createComposeRule()

    private val wiki = WikiContextValue("w1", WikiInfo(id = "w1"), WikiPermissions(view = true), "https://server")

    private var root: View? = null

    private fun show(content: @Composable () -> Unit) {
        rule.setContent {
            root = LocalView.current
            CompositionLocalProvider(LocalWikiContext provides wiki) {
                Box(Modifier.width(320.dp)) { content() }
            }
        }
        rule.waitForIdle()
    }

    private fun find(view: View): TextView? {
        if (view is ClickableLinkTextView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    /**
     * Whether the file was fetched with the reader's credential for a viewer
     * on the device, and no app was handed the server's address.
     */
    private fun assertFetched() {
        rule.waitForIdle()
        assertTrue("the reader is told the file is opening", ShadowToast.showedToast("Opening file…"))
        val application = RuntimeEnvironment.getApplication() as FilesApplication
        // The fetch runs off the main thread, and the viewer is started once it is back.
        rule.waitUntil(TIMEOUT) { application.requests.isNotEmpty() }
        rule.waitUntil(TIMEOUT) { shadowOf(application).peekNextStartedActivity() != null || ShadowToast.shownToastCount() > 1 }
        val request = application.requests.singleOrNull() ?: error("one fetch expected, made ${application.requests}")
        assertEquals("THE POINT: the file is fetched from the wiki", "/wikis/w1/-/attachments/a9", request.url.encodedPath)
        assertTrue("THE POINT: and marked for the reader's credential", request.header(OWNED) != null)
        val started = shadowOf(application).nextStartedActivity
        assertTrue(
            "only a viewer on the device was handed the file, as a content: copy, never the server's address: $started",
            started == null || (started.action == Intent.ACTION_VIEW && started.data?.scheme == "content"),
        )
    }

    @Test
    fun `a comment's file is fetched with the reader's credential`() {
        show { CommentAttachments(attachments = listOf(Attachment(id = "a9", name = "report.pdf", type = "application/pdf"))) }
        rule.onNodeWithText("report.pdf", substring = true).performClick()
        assertFetched()
    }

    @Test
    fun `a page's link to one of the wiki's files fetches it with the reader's credential`() {
        show { MarkdownContent(content = "Read [report.pdf](attachments/a9) first") }
        val textView = find(root!!.rootView) ?: error("no text view")
        val text = textView.text as Spanned
        val span = text.getSpans(0, text.length, LinkSpan::class.java).single()
        rule.runOnUiThread { span.onClick(textView) }
        assertFetched()
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
