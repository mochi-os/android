// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.settings.ui.domains

import android.content.ClipboardManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.api.MochiError
import org.mochios.android.i18n.AppContext
import org.mochios.android.util.fingerprint
import org.mochios.settings.R
import org.mochios.settings.api.Domain
import org.mochios.settings.api.DomainDetailsData
import org.mochios.settings.api.Route
import org.mochios.settings.api.UserSearchResult
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.mochios.android.R as MochiR

/**
 * A domain's card, its verification record, the route editor and the
 * delegation dialog. Plain
 * @Config: a MochiAlertDialog with text fields never idles under display
 * qualifiers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DomainCardTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private fun text(id: Int): String = context.getString(id)

    private val domain = Domain(domain = "a.example", verified = 0, token = "t0k3n")

    @Before
    fun begin() {
        AppContext.set(context)
    }

    private fun card(
        error: MochiError? = null,
        verifying: Boolean = false,
        onExpand: () -> Unit = {},
        shown: Domain = domain,
        details: DomainDetailsData? = null,
        admin: Boolean = true,
        onAutomatic: (Boolean) -> Unit = {},
        onTls: (Boolean) -> Unit = {},
    ) {
        rule.setContent {
            DomainCard(
                domain = shown,
                details = details,
                isLoadingDetails = false,
                detailsError = error,
                isVerifying = verifying,
                isAdmin = admin,
                isDelegating = false,
                apps = emptyList(),
                entities = emptyList(),
                userResults = emptyList(),
                onExpand = onExpand,
                onLoadRouteTargets = {},
                onUserSearch = {},
                onClearUserResults = {},
                onVerify = {},
                onTls = onTls,
                onAutomatic = onAutomatic,
                onDelete = {},
                onRouteCreate = { _, _, _, _ -> },
                onRouteUpdate = { _, _, _, _, _ -> },
                onRouteDelete = {},
                onDelegationCreate = { _, _, _ -> },
                onDelegationDelete = { _, _ -> },
            )
        }
    }

    /** An expanded card whose details failed to load used to be empty, with no way to try again. */
    @Test
    fun `a card whose details could not be read says why and reads them again on Retry`() {
        var reads = 0
        card(error = MochiError.ServerError(500, "Database locked"), onExpand = { reads++ })
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.waitForIdle()
        assertEquals(1, reads)
        rule.onNodeWithText("Database locked").assertExists()
        rule.onNodeWithText(text(MochiR.string.common_retry)).performClick()
        rule.waitForIdle()
        assertEquals(2, reads)
        rule.onNodeWithContentDescription(text(MochiR.string.common_collapse)).assertExists()
    }

    /** The record was two plain lines that could not be selected, so the token had to be retyped. */
    @Test
    fun `the verification record's name and value are copied with a tap`() {
        rule.setContent { VerificationBlock(domain = domain, isVerifying = false, onVerify = {}) }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.onNodeWithText("_mochi-verify.a.example").performClick()
        rule.waitForIdle()
        assertEquals("_mochi-verify.a.example", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        rule.onNodeWithText("mochi-verify=t0k3n").performClick()
        rule.waitForIdle()
        assertEquals("mochi-verify=t0k3n", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `the verify button waits while the record is looked up`() {
        rule.setContent { VerificationBlock(domain = domain, isVerifying = true, onVerify = {}) }
        rule.onNodeWithText(text(R.string.domain_verify)).assertIsNotEnabled()
    }

    /** An edit used to open on "Select" until the lists loaded, and for good for another user's entity. */
    @Test
    fun `an edited route names its own target before the lists have loaded`() {
        val route = Route(domain = "a.example", path = "/blog", method = "entity", target = "e".repeat(50), targetName = "Bob's feed")
        rule.setContent {
            RouteDialog(initial = route, apps = emptyList(), entities = emptyList(), onDismiss = {}, onConfirm = { _, _, _, _, _ -> })
        }
        rule.onNodeWithText(pickerOf(R.string.route_target_entity, "Bob's feed")).assertExists()
    }

    private fun pickerOf(label: Int, value: String) = context.getString(R.string.route_picker_value, text(label), value)

    /** The dialog closed on its button, so a step-up backed out of or a refusal lost what was typed and the user picked. */
    @Test
    fun `the delegation dialog keeps what was typed until the delegation is made`() {
        val asked = mutableListOf<Pair<String, String>>()
        var made: ((String?) -> Unit)? = null
        var delegating by mutableStateOf(false)
        rule.setContent {
            DomainCard(
                domain = domain.copy(verified = 1),
                details = DomainDetailsData(domain = domain.copy(verified = 1), admin = true),
                isLoadingDetails = false,
                detailsError = null,
                isVerifying = false,
                isAdmin = true,
                isDelegating = delegating,
                apps = emptyList(),
                entities = emptyList(),
                userResults = listOf(UserSearchResult(uid = "u2", username = "bob")),
                onExpand = {},
                onLoadRouteTargets = {},
                onUserSearch = {},
                onClearUserResults = {},
                onVerify = {},
                onTls = {},
                onAutomatic = {},
                onDelete = {},
                onRouteCreate = { _, _, _, _ -> },
                onRouteUpdate = { _, _, _, _, _ -> },
                onRouteDelete = {},
                onDelegationCreate = { path, owner, onDone ->
                    asked += path to owner
                    made = onDone
                },
                onDelegationDelete = { _, _ -> },
            )
        }
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.onNodeWithText(text(R.string.domain_delegation_add)).performClick()
        rule.onNodeWithText(text(R.string.domain_delegation_user)).performTextInput("bo")
        rule.onNodeWithText("bob").performClick()
        rule.onNodeWithText(text(R.string.domain_delegation_path)).performTextInput("/blog")
        rule.onNode(hasText(text(R.string.domain_delegation_add)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        assertEquals(listOf("/blog" to "u2"), asked)
        // THE POINT: asked for, the dialog keeps the path and the user until
        // the delegation is made; a step-up backed out of or a refusal never
        // says it was.
        rule.onNodeWithText(text(R.string.domain_delegation_add_title)).assertExists()
        rule.onNodeWithText("/blog").assertExists()
        rule.onNodeWithText("bob").assertExists()
        // While it is being made, the dialog cannot be dismissed.
        delegating = true
        rule.onNode(hasText(text(MochiR.string.common_cancel)) and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        delegating = false
        // Refused: the reason is said in the dialog, which keeps what was typed.
        made!!("That path is delegated already")
        rule.waitForIdle()
        rule.onNodeWithText("That path is delegated already").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        rule.onNodeWithText("/blog").assertExists()
        // Tried again, the reason goes; made, the dialog closes.
        rule.onNode(hasText(text(R.string.domain_delegation_add)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("That path is delegated already").assertDoesNotExist()
        made!!(null)
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.domain_delegation_add_title)).assertDoesNotExist()
    }

    @Test
    fun `a failed user search is said on the user field, and a failed read of the targets in the route dialog`() {
        val shown = domain.copy(verified = 1)
        rule.setContent {
            DomainCard(
                domain = shown,
                details = DomainDetailsData(domain = shown, admin = true),
                isLoadingDetails = false,
                detailsError = null,
                isVerifying = false,
                isAdmin = true,
                isDelegating = false,
                apps = emptyList(),
                entities = emptyList(),
                userResults = emptyList(),
                onExpand = {},
                onLoadRouteTargets = {},
                onUserSearch = {},
                onClearUserResults = {},
                onVerify = {},
                onTls = {},
                onAutomatic = {},
                onDelete = {},
                onRouteCreate = { _, _, _, _ -> },
                onRouteUpdate = { _, _, _, _, _ -> },
                onRouteDelete = {},
                onDelegationCreate = { _, _, _ -> },
                onDelegationDelete = { _, _ -> },
                routeTargetsError = "Apps could not be read",
                userSearchError = "Search is down",
            )
        }
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.onNodeWithText(text(R.string.domain_delegation_add)).performClick()
        rule.onNodeWithText("Search is down").assertExists()
        rule.onNode(hasText(text(MochiR.string.common_cancel)) and hasAnyAncestor(isDialog())).performClick()
        rule.onNodeWithText(text(R.string.route_add)).performClick()
        rule.onNodeWithText("Apps could not be read").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
    }

    @Test
    fun `an automatic domain no route owns is opened to everyone's handles from its card`() {
        val asked = mutableListOf<Boolean>()
        val shown = domain.copy(verified = 1, automatic = true)
        card(
            shown = shown,
            details = DomainDetailsData(domain = shown, routes = listOf(Route(domain = "a.example", path = "/blog")), admin = true),
            onAutomatic = { asked += it },
        )
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.onNodeWithText(text(R.string.domain_handles)).assertExists()
        rule.onNodeWithText(text(R.string.domain_handles_open)).performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), asked)
    }

    @Test
    fun `a delegate is not offered opening an automatic domain`() {
        val shown = domain.copy(verified = 1, automatic = true)
        card(shown = shown, details = DomainDetailsData(domain = shown), admin = false)
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.waitForIdle()
        rule.onNodeWithText(text(R.string.domain_handles_open)).assertDoesNotExist()
    }

    @Test
    fun `only an automatic domain with no route over the whole of it may be opened`() {
        val automatic = Domain(domain = "a.example", automatic = true)
        val under = Route(domain = "a.example", path = "/blog")
        assertTrue(openable(automatic, DomainDetailsData(routes = listOf(under))))
        assertTrue(openable(automatic, DomainDetailsData()))
        // Set up by hand, or by a core that sends no field.
        assertFalse(openable(automatic.copy(automatic = false), DomainDetailsData(routes = listOf(under))))
        // Owned by a route at /, as stored now and in an older row.
        assertFalse(openable(automatic, DomainDetailsData(routes = listOf(under, under.copy(path = "/")))))
        assertFalse(openable(automatic, DomainDetailsData(routes = listOf(under.copy(path = "")))))
    }

    /** A route the server has no name for used to print its target's raw entity id. */
    @Test
    fun `a target with no name is shown by its fingerprint, never its id`() {
        val id = "1" + "a".repeat(49)
        assertEquals(fingerprint(id), routeTarget(Route(method = "entity", target = id)))
        assertEquals(fingerprint(id), routeTarget(Route(method = "app", target = id)))
        assertEquals("feeds", routeTarget(Route(method = "app", target = "feeds")))
        assertEquals("https://example.org/a", routeTarget(Route(method = "redirect", target = "https://example.org/a")))
        assertEquals("Feeds", routeTarget(Route(method = "app", target = id, targetName = "Feeds")))
    }

    @Test
    fun `turning automatic certificates off with none installed by hand asks first`() {
        val asked = mutableListOf<Boolean>()
        val shown = domain.copy(verified = 1, tls = 1)
        card(shown = shown, details = DomainDetailsData(domain = shown, admin = true), onTls = { asked += it })
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.onNode(isToggleable()).performClick()
        rule.waitForIdle()
        assertEquals("THE POINT: nothing changes before it is confirmed", emptyList<Boolean>(), asked)
        rule.onNodeWithText(text(R.string.domain_tls_off_title)).assertExists()
        rule.onNode(hasText(text(MochiR.string.common_cancel)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        assertEquals("backed out of, nothing changes", emptyList<Boolean>(), asked)
        rule.onNode(isToggleable()).performClick()
        rule.onNode(hasText(text(R.string.domain_tls_off)) and hasAnyAncestor(isDialog())).performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), asked)
        rule.onNodeWithText(text(R.string.domain_tls_off_title)).assertDoesNotExist()
    }

    @Test
    fun `turning them off with a certificate installed by hand, or on, asks nothing`() {
        val asked = mutableListOf<Boolean>()
        var shown by mutableStateOf(domain.copy(verified = 1, tls = 1, certificate = true))
        rule.setContent {
            DomainCard(
                domain = shown,
                details = DomainDetailsData(domain = shown, admin = true),
                isLoadingDetails = false,
                detailsError = null,
                isVerifying = false,
                isAdmin = true,
                isDelegating = false,
                apps = emptyList(),
                entities = emptyList(),
                userResults = emptyList(),
                onExpand = {},
                onLoadRouteTargets = {},
                onUserSearch = {},
                onClearUserResults = {},
                onVerify = {},
                onTls = { asked += it },
                onAutomatic = {},
                onDelete = {},
                onRouteCreate = { _, _, _, _ -> },
                onRouteUpdate = { _, _, _, _, _ -> },
                onRouteDelete = {},
                onDelegationCreate = { _, _, _ -> },
                onDelegationDelete = { _, _ -> },
            )
        }
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.onNode(isToggleable()).performClick()
        rule.waitForIdle()
        assertEquals(listOf(false), asked)
        rule.onNodeWithText(text(R.string.domain_tls_off_title)).assertDoesNotExist()
        shown = shown.copy(tls = 0, certificate = false)
        rule.onNode(isToggleable()).performClick()
        rule.waitForIdle()
        assertEquals(listOf(false, true), asked)
        rule.onNodeWithText(text(R.string.domain_tls_off_title)).assertDoesNotExist()
    }

    @Test
    fun `a route the caller may not change offers no edit or delete`() {
        val shown = domain.copy(verified = 1)
        val routes = listOf(
            Route(domain = "a.example", path = "/admin", manageable = false),
            Route(domain = "a.example", path = "/mine"),
        )
        card(shown = shown, details = DomainDetailsData(domain = shown, routes = routes), admin = false)
        rule.onNodeWithContentDescription(text(MochiR.string.common_expand)).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("/admin").assertExists()
        // One pair of buttons, for the delegate's own route.
        rule.onAllNodesWithContentDescription(text(R.string.route_edit)).assertCountEquals(1)
        rule.onAllNodesWithContentDescription(text(R.string.route_delete)).assertCountEquals(1)
    }
}
