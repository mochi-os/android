// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.projects.ui.`object`

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.mochios.android.api.OwnedAddress
import org.mochios.android.R as MochiR
import org.mochios.android.files.Upload
import org.mochios.android.model.Attachment
import org.mochios.android.ui.components.AttachmentGallery
import org.mochios.android.ui.components.InlineErrorState
import org.mochios.android.ui.components.LoadState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.UploadFiles
import org.mochios.android.util.attachmentAddress
import org.mochios.projects.R
import java.io.File

/**
 * Inline attachments section inside PropertiesTab, matching the web's
 * object-detail-panel (no separate tab). The picker uploads straight away, so
 * the files of an [upload] in flight show above the gallery until it ends.
 * Null callbacks, for a reader who may not write, leave out adding and
 * deleting.
 */
@Composable
fun AttachmentsSection(
    attachments: List<Attachment>,
    projectId: String,
    upload: Upload?,
    onAddAttachments: ((List<Uri>) -> Unit)?,
    onDeleteAttachment: ((String) -> Unit)?,
    /** Where the first reading of [attachments] stands; [onRetry] asks for them again after a failed one. */
    load: LoadState = LoadState.Idle,
    onRetry: () -> Unit = {},
) {
    val context = LocalContext.current
    val defaultName = stringResource(R.string.projects_attachment_default_name)
    var pendingDelete by remember { mutableStateOf<Attachment?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            onAddAttachments?.invoke(uris)
        }
    }

    // An id no segment can carry has no address, and the gallery leaves it out.
    val urlBuilder: (Attachment) -> OwnedAddress? = { attachment ->
        attachmentAddress("projects", projectId, attachment.id)
    }
    val thumbnailUrlBuilder: (Attachment) -> OwnedAddress? = { attachment ->
        attachmentAddress("projects", projectId, attachment.id, "thumbnail")
    }
    // The lightbox shows the server's 1280px variant, not the original.
    val previewUrlBuilder: (Attachment) -> OwnedAddress? = { attachment ->
        attachmentAddress("projects", projectId, attachment.id, "preview")
    }

    // Newest first.
    val ordered = remember(attachments) { attachments.sortedByDescending { it.created } }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.projects_attachments),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (onAddAttachments != null) {
                MochiIconButton(onClick = { filePicker.launch("*/*") }, enabled = upload == null) {
                    if (upload != null) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.projects_attachment_add))
                    }
                }
            }
        }

        UploadFiles(upload, modifier = Modifier.padding(vertical = 8.dp))

        if (ordered.isEmpty() && load is LoadState.Failed) {
            InlineErrorState(error = load.error, onRetry = onRetry)
        } else if (ordered.isEmpty() && load == LoadState.Loading) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        } else if (ordered.isEmpty() && upload == null) {
            Text(
                stringResource(R.string.projects_attachment_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (ordered.isNotEmpty()) {
            AttachmentGallery(
                attachments = ordered,
                urlBuilder = urlBuilder,
                thumbnailUrlBuilder = thumbnailUrlBuilder,
                previewUrlBuilder = previewUrlBuilder,
                onDelete = if (onDeleteAttachment != null) {
                    { attachment -> pendingDelete = attachment }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
        }
    }

    val toDelete = pendingDelete
    if (toDelete != null) {
        MochiAlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = stringResource(R.string.projects_attachment_delete_confirm_title),
            text = stringResource(R.string.projects_attachment_delete_confirm_message),
            confirmText = stringResource(MochiR.string.common_delete),
            onConfirm = {
                onDeleteAttachment?.invoke(toDelete.id)
                pendingDelete = null
            },
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
        )
    }
}
