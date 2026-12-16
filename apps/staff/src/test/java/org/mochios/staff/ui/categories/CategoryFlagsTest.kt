// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.staff.ui.categories

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mochios.staff.StaffServer
import org.mochios.staff.StaffServer.Companion.ok
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The harness every staff view-model test shares parses answers as the app
 * does: a category row as the Comptroller sends it, its flags SQLite's 0/1
 * integers, reaches the view model with its flags read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CategoryFlagsTest {

    private val server = StaffServer { request ->
        val path = request.requestUrl!!.encodedPath
        when {
            path.endsWith("-/categories/list") ->
                ok("""[{"id": "c1", "name": "Books", "slug": "books", "digital": 1, "physical": 0, "active": 0, "parent": null}]""")
            else -> null
        }
    }

    @Before
    fun begin() {
        server.start()
    }

    @After
    fun end() = server.stop()

    @Test
    fun `a category's 0 and 1 flags reach the view model as the app reads them`() {
        val model = CategoriesViewModel(server.repository)
        server.until { model.state.value.categories.isNotEmpty() || model.state.value.error != null }
        assertNull("THE POINT: the row is not refused", model.state.value.error)
        val category = model.state.value.categories.single()
        assertEquals(Triple(true, false, false), Triple(category.digital, category.physical, category.active))
    }
}
