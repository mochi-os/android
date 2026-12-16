// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.crmlist

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mochios.android.api.MochiError
import org.mochios.android.api.toMochiError
import org.mochios.android.R as MochiR
import org.mochios.android.files.FileStore
import org.mochios.android.files.Upload
import org.mochios.android.files.UploadTracker
import org.mochios.android.util.catching
import org.mochios.crm.R
import org.mochios.crm.model.Crm
import org.mochios.crm.repository.CrmsRepository
import javax.inject.Inject

private fun JsonObject.jsonString(key: String): String? =
    get(key)
        ?.takeIf { element -> element.isJsonPrimitive }
        ?.asString
        ?.takeIf { value -> value.isNotBlank() }

/** The most of a backup's text the server imports (its IMPORT_MAXIMUM); a longer file is refused unread. */
internal const val BACKUP_LIMIT = 64 shl 20

/**
 * @property name The name typed, or the picked backup's until changed.
 * @property privacy "private", or "public", which lists the CRM in the
 *   directory and does nothing else.
 * @property readable Whether anyone may view the CRM; off, it is for its
 *   members alone.
 */
data class CreateCrmUiState(
    val name: String = "",
    val privacy: String = "private",
    val readable: Boolean = false,
    val isCreating: Boolean = false,
    val error: MochiError? = null,
    val backupPrefill: BackupPrefill? = null,
    // What to say, once, of a picked file not taken as a backup: unreadable or too large.
    val backupReadFailed: Int? = null,
    val createdCrmId: String? = null
)

/**
 * A picked backup file, ready to seed the create screen; [json] is restored
 * after the CRM is made.
 */
data class BackupPrefill(
    val json: String,
    val fileName: String,
    val name: String?,
    // The picked document when it is an archive: restored whole, so the
    // attachments it carries survive.
    val archive: Uri?
)

/** Drives the create-CRM screen: backup import and the create call. */
@HiltViewModel
class CreateCrmViewModel @Inject constructor(
    private val repository: CrmsRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(CreateCrmUiState())
    val uiState: StateFlow<CreateCrmUiState> = _uiState.asStateFlow()

    private val tracker = UploadTracker()

    /** The backup being uploaded into the new CRM, while it goes. */
    val upload: StateFlow<Upload?> = tracker.state

    /**
     * Reads the backup file the user picked and pulls the CRM's name out of it,
     * so the screen can seed itself.
     */
    fun readBackup(uri: Uri) {
        viewModelScope.launch {
            val read = repository.readTextOrZippedFile(uri, BACKUP_LIMIT)
            val content = (read as? FileStore.Reading.Text)?.text
            val root = content
                ?.let { text -> runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() }
            if (content == null || root == null) {
                _uiState.value = _uiState.value.copy(
                    backupReadFailed = if (read == FileStore.Reading.Large) MochiR.string.file_too_large
                    else R.string.crm_design_import_failed
                )
                return@launch
            }
            val fileName = repository.fileName(uri)
            // Exports name the top-level object after the app that wrote them;
            // older project-shaped backups still say "project".
            val crm = root.getAsJsonObject("crm") ?: root.getAsJsonObject("project")
            val archive = uri.takeIf { repository.isArchive(uri) }
            val name = crm?.jsonString("name")
            _uiState.value = _uiState.value.copy(
                // The backup names the CRM until the user names it otherwise.
                name = name ?: _uiState.value.name,
                backupPrefill = BackupPrefill(
                    json = content,
                    fileName = fileName,
                    name = name,
                    archive = archive
                )
            )
        }
    }

    /** The name typed. */
    fun setName(name: String) {
        _uiState.value = _uiState.value.copy(name = name)
    }

    /** "public" or "private". */
    fun setPrivacy(privacy: String) {
        _uiState.value = _uiState.value.copy(privacy = privacy)
    }

    /** Whether anyone may view the CRM. */
    fun setReadable(readable: Boolean) {
        _uiState.value = _uiState.value.copy(readable = readable)
    }

    /** The screen has shown the unreadable-backup notice. */
    fun consumeBackupReadFailed() {
        _uiState.value = _uiState.value.copy(backupReadFailed = null)
    }

    /** Clears the pending-navigation id once the screen has opened the CRM. */
    fun consumeCreatedCrm() {
        _uiState.value = _uiState.value.copy(createdCrmId = null)
    }

    /**
     * Creates a CRM, then restores [backupJson] into it when one was picked.
     */
    fun createCrm(name: String, privacy: String, readable: Boolean, backupJson: String?, backupArchive: Uri? = null) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isCreating = true, error = null)
            try {
                val created = if (backupJson.isNullOrBlank()) {
                    repository.createCrm(
                        name = name,
                        description = null,
                        privacy = privacy,
                        readable = readable
                    )
                } else {
                    restored(name, privacy, readable, backupJson, backupArchive)
                }
                val newCrmId = created.fingerprint.ifEmpty { created.id }
                _uiState.value = _uiState.value.copy(
                    isCreating = false,
                    // Open the new CRM straight after creation. Only when the
                    // backend returned an id — navigating to a blank id would
                    // land on the empty-CRM placeholder.
                    createdCrmId = newCrmId.takeIf { id -> id.isNotBlank() }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isCreating = false,
                    error = e.toMochiError()
                )
            }
        }
    }

    /**
     * Creates a CRM and restores [backupJson] into it. Once the create is
     * sent, it, the restore and the rollback of a failed restore run to their
     * end whatever cancels the caller: a screen left part way would otherwise
     * leave an empty CRM, made by a create whose answer was never read, or
     * one half restored. A caller cancelled meanwhile is thrown the
     * cancellation, not the outcome.
     */
    private suspend fun restored(name: String, privacy: String, readable: Boolean, backupJson: String, archive: Uri?): Crm {
        // A caller cancelled before the create is sent has nothing to finish.
        currentCoroutineContext().ensureActive()
        val outcome = withContext(NonCancellable) {
            catching {
                val created = repository.createCrm(
                    name = name,
                    description = null,
                    privacy = privacy,
                    readable = readable
                )
                restoreBackup(created, backupJson, archive)
                created
            }
        }
        currentCoroutineContext().ensureActive()
        return outcome.getOrThrow()
    }

    /**
     * Restores a backup into the new CRM: design, then objects. On failure the
     * CRM is deleted and the error rethrown. Run by [restored], apart from its
     * caller's cancellation.
     */
    private suspend fun restoreBackup(created: Crm, backupJson: String, archive: Uri?) {
        val crmId = created.fingerprint.ifEmpty { created.id }
        try {
            if (archive != null) {
                // The archive carries design, objects and attachment bytes;
                // one upload restores all three.
                tracker.track { repository.importArchive(crmId, archive, tracker) }
                return
            }
            val root = JsonParser.parseString(backupJson).asJsonObject
            val design = root.getAsJsonObject("design") ?: root
            repository.importDesign(
                crmId,
                data = design.toString(),
                template = "",
                templateVersion = 0
            )
            if (hasData(root)) {
                tracker.track { repository.importData(crmId, backupJson, tracker) }
            }
        } catch (e: Exception) {
            // delete rejects a fingerprint, so roll back with the canonical id
            // — see CrmSettingsViewModel.entityId().
            catching { repository.deleteCrm(created.id.ifEmpty { crmId }) }
            throw e
        }
    }

    private fun hasData(root: JsonObject): Boolean {
        val objects = root.getAsJsonArray("objects")?.size() ?: 0
        val links = root.getAsJsonArray("links")?.size() ?: 0
        return objects > 0 || links > 0
    }
}
