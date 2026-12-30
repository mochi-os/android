// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.words.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import org.mochios.android.auth.SessionManager
import org.mochios.android.ui.components.GameResults
import org.mochios.words.repository.WordsRepository
import javax.inject.Inject

/** The user's finished Words games, for the statistics screen. */
@HiltViewModel
class WordsStatsViewModel @Inject constructor(
    repository: WordsRepository,
    sessionManager: SessionManager,
) : ViewModel() {
    val results = GameResults(
        scope = viewModelScope,
        identity = { sessionManager.getBoundIdentity().orEmpty() },
        fetch = repository::results,
    )
}
