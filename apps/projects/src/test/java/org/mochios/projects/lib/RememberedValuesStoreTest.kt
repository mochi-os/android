// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.lib

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RememberedValuesStoreTest {

    private fun store() = RememberedValuesStore(RuntimeEnvironment.getApplication())

    @Test
    fun `remembered values outlive the store, per project and class`() {
        store().set("e1", "card", mapOf("stage" to "shipped"))
        store().set("e1", "bug", mapOf("stage" to "triaged"))
        store().set("e2", "card", mapOf("stage" to "planned"))
        assertEquals(mapOf("stage" to "shipped"), store().get("e1", "card"))
        assertEquals(mapOf("stage" to "triaged"), store().get("e1", "bug"))
        assertEquals(mapOf("stage" to "planned"), store().get("e2", "card"))
    }

    @Test
    fun `a value kept again replaces the old one and leaves the class's other fields`() {
        val store = store()
        store.set("e1", "card", mapOf("stage" to "shipped", "lane" to "fast"))
        store.set("e1", "card", mapOf("stage" to ""))
        assertEquals(mapOf("stage" to "", "lane" to "fast"), store.get("e1", "card"))
    }
}
