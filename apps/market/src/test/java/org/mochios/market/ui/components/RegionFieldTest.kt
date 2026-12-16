// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.android.ui.components.MochiTextField
import org.mochios.market.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What is typed in a region field is a search while the field has focus; once
 * the reader moves on, the field shows the region chosen, not the typing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RegionFieldTest {

    @get:Rule
    val rule = createComposeRule()

    private val context = RuntimeEnvironment.getApplication()

    private fun field(index: Int) = rule.onAllNodes(hasSetTextAction())[index]

    private fun text(index: Int): String =
        field(index).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun count(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().size

    @Test
    fun `opening the field draws the countries on screen, not every one, and typing still narrows to a pick`() {
        val countries = java.util.Locale.getISOCountries().toList()
        val picked = mutableListOf<String>()
        rule.setContent {
            RegionField(value = "", choices = countries, label = "Country", onChange = { code -> picked += code })
        }
        field(0).performClick()
        rule.waitForIdle()
        val drawn = countries.count { code -> count(java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH)) > 0 }
        assertTrue("THE POINT: $drawn of ${countries.size} rows composed at once", drawn in 1..30)
        field(0).performTextInput("Germ")
        rule.waitForIdle()
        rule.onNodeWithText("Germany").performClick()
        rule.waitForIdle()
        assertEquals(listOf("DE"), picked)
    }

    @Test
    fun `typing that matches nothing says so, and moving on shows the country chosen`() {
        rule.setContent {
            Column {
                RegionField(value = "DE", choices = listOf("DE", "FR", "GB"), label = "Country", onChange = {})
                var other by remember { mutableStateOf("") }
                MochiTextField(value = other, onValueChange = { other = it })
            }
        }
        assertEquals("Germany", text(0))
        // A tap opens the field for typing, empty, as a reader does.
        field(0).performClick()
        rule.waitForIdle()
        field(0).performTextInput("Grmany")
        rule.waitForIdle()
        assertEquals("Grmany", text(0))
        assertEquals(1, count(context.getString(R.string.market_region_field_no_results)))

        field(1).performSemanticsAction(SemanticsActions.RequestFocus)
        rule.waitForIdle()
        assertEquals("THE POINT (#354): the field shows the country the choice holds", "Germany", text(0))
        assertEquals(0, count(context.getString(R.string.market_region_field_no_results)))
    }
}
