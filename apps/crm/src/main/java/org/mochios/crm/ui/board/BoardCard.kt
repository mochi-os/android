// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.crm.ui.board

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.foundation.border
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.mochios.android.i18n.Format
import org.mochios.android.model.canWrite
import org.mochios.android.ui.components.FieldChoice
import org.mochios.android.ui.components.FieldDisplay
import org.mochios.android.ui.components.FieldValue
import org.mochios.android.ui.components.MochiCard
import org.mochios.android.ui.components.fieldDisplay
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.dnd.DragEdge
import org.mochios.android.ui.components.dnd.DragState
import org.mochios.android.ui.components.dnd.DropOrientation
import org.mochios.android.ui.components.dnd.draggableItem
import org.mochios.android.ui.components.dnd.dropTarget
import org.mochios.android.ui.components.dnd.isDragging
import org.mochios.android.ui.components.dnd.rememberDragState
import org.mochios.crm.R
import org.mochios.crm.model.CrmDetails
import org.mochios.crm.model.CrmField
import org.mochios.crm.model.CrmObject
import org.mochios.crm.model.Person
import org.mochios.crm.ui.crm.CrmViewModel
import org.mochios.crm.ui.crm.drawnBeside
import org.mochios.android.R as MochiR
import org.mochios.android.i18n.LocalFormat

private const val MAX_NESTING_DEPTH = 3

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun BoardCard(
    obj: CrmObject,
    viewModel: CrmViewModel,
    // Passed in, not read from viewModel.uiState.value: a direct read is not
    // subscribed, so the card kept rendering stale class definitions when its
    // own parameters had not changed.
    crmDetails: CrmDetails?,
    people: List<Person>,
    borderFieldId: String?,
    childrenByParent: Map<String, List<CrmObject>>,
    columnFieldId: String = "",
    rowFieldId: String? = null,
    depth: Int = 0,
    cardDragState: DragState? = null,
    cardIndexInColumn: Int = -1,
    targetColumnId: String = "",
    /** The lane this card sits in, sent as row_value so a drop changes lane. */
    targetRowId: String = "",
    /**
     * The ids of the cards drawn in this card's lane, or its column on a
     * board without lanes, in the order drawn: a drop names the one on its
     * far side as well as this card.
     */
    neighbours: List<String> = emptyList(),
    onObjectClick: (String) -> Unit
) {
    var showMoveSheet by rememberSaveable(obj.id) { mutableStateOf(false) }
    var showOverflow by remember(obj.id) { mutableStateOf(false) }
    var collapsed by rememberSaveable(obj.id) { mutableStateOf(false) }

    val children = childrenByParent[obj.id] ?: emptyList()
    val hasChildren = children.isNotEmpty()
    val isNested = depth > 0

    val borderColor = if (borderFieldId != null) {
        val borderValue = obj.stringValue(borderFieldId)
        if (borderValue.isNotBlank()) {
            val options = viewModel.getOptionsForObject(obj.objectClass, borderFieldId)
            val option = options.find { it.id == borderValue }
            if (option != null && option.colour.isNotBlank()) {
                parseColor(option.colour)
            } else null
        } else null
    } else null

    val cls = crmDetails?.classes?.find { it.id == obj.objectClass }
    val titleFieldId = cls?.title?.takeIf { it.isNotBlank() }
    val untitled = stringResource(R.string.crm_untitled)
    val title = titleFieldId?.let { obj.stringValue(it) }.orEmpty().ifBlank { untitled }
    val cardFields = viewModel.getCardFields(obj.objectClass)

    // Moving a card is writing: without write access it neither drags nor
    // offers Move to column, as on the web.
    val writable = canWrite(crmDetails?.crm?.access)

    // Drag-drop wiring — only top-level cards participate. Nested children stay
    // visual-only to avoid confusing dual-target situations (the parent and
    // the child both being valid drop targets at the same point).
    val isDragSource = writable && cardDragState != null && !isNested && cardIndexInColumn >= 0
    val isBeingDragged by remember(cardDragState, obj.id, isDragSource) {
        derivedStateOf { isDragSource && cardDragState!!.isDragging(obj.id) }
    }
    val dropEdge by remember(cardDragState, obj.id, isDragSource) {
        derivedStateOf {
            val dragged = cardDragState?.draggingItemId
            if (isDragSource && cardDragState!!.targetItemId == obj.id &&
                dragged != null && dragged != obj.id
            ) {
                cardDragState.targetEdge
            } else {
                null
            }
        }
    }

    val dragHintLabel = if (isDragSource) stringResource(R.string.crm_drag_card) else ""
    val dragModifier = if (isDragSource) {
        Modifier
            .semantics { contentDescription = dragHintLabel }
            .draggableItem(state = cardDragState!!, itemId = obj.id)
            .dropTarget(
                state = cardDragState,
                itemId = obj.id,
                orientation = DropOrientation.Vertical,
                acceptedEdges = setOf(DragEdge.Top, DragEdge.Bottom),
                onDrop = { sourceId, edge ->
                    // Directly below or above this card, as the board shows it,
                    // between it and the card drawn on the drop's far side.
                    // rowField/rowValue carry the lane, which the view model
                    // sends only when it is not the one the card is drawn in.
                    val below = edge == DragEdge.Bottom
                    viewModel.moveBeside(
                        objectId = sourceId,
                        target = obj.id,
                        below = below,
                        field = columnFieldId,
                        value = targetColumnId,
                        rowField = rowFieldId,
                        rowValue = if (rowFieldId != null) targetRowId else null,
                        other = drawnBeside(neighbours, obj.id, below, sourceId),
                    )
                }
            )
    } else Modifier

    val edgeBorderModifier = if (dropEdge != null) {
        when (dropEdge) {
            DragEdge.Top -> Modifier.border(
                width = 2.dp,
                color = MaterialTheme.colorScheme.primary,
                shape = MaterialTheme.shapes.small
            )
            DragEdge.Bottom -> Modifier.border(
                width = 2.dp,
                color = MaterialTheme.colorScheme.primary,
                shape = MaterialTheme.shapes.small
            )
            else -> Modifier
        }
    } else Modifier

    // The board draws the lifted card under the pointer; this one stands in
    // for it where it came from.
    val visualModifier = if (isBeingDragged) Modifier.alpha(0.4f) else Modifier

    MochiCard(
        modifier = Modifier
            .fillMaxWidth()
            .then(dragModifier)
            .then(visualModifier)
            .then(edgeBorderModifier)
            // Every card carries a visible outline (matching web, where each
            // Card has a default border); the border-field colour overrides the
            // default subtle outline when one is set.
            .border(
                2.dp,
                borderColor ?: MaterialTheme.colorScheme.outlineVariant,
                MaterialTheme.shapes.small,
            )
            .clickable { onObjectClick(obj.id) },
        shape = MaterialTheme.shapes.small,
        colors = CardDefaults.cardColors(
            containerColor = if (!isNested) MaterialTheme.colorScheme.surface
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(modifier = Modifier.padding(if (!isNested) 12.dp else 8.dp)) {
                // Header row: [chevron] [title] [child count] [overflow]
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (hasChildren) {
                        Icon(
                            imageVector = if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore,
                            contentDescription = if (collapsed) stringResource(MochiR.string.common_expand) else stringResource(MochiR.string.common_collapse),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { collapsed = !collapsed }
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                    }
                    Text(
                        text = title,
                        style = if (!isNested) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (hasChildren && collapsed) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = LocalFormat.current.formatNumber(children.size),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    // Overflow menu — accessible fallback for the
                    // MoveObjectSheet now that long-press is reserved for
                    // drag-start.
                    if (!isNested && writable) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Box {
                            MochiIconButton(
                                onClick = { showOverflow = true },
                                modifier = Modifier.size(20.dp)
                            ) {
                                Icon(
                                    Icons.Default.MoreHoriz,
                                    contentDescription = stringResource(MochiR.string.common_more_options),
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            MochiDropdownMenu(
                                expanded = showOverflow,
                                onDismissRequest = { showOverflow = false }
                            ) {
                                MochiDropdownMenuItem(
                                    text = { Text(stringResource(R.string.crm_move_to_column)) },
                                    onClick = {
                                        showOverflow = false
                                        showMoveSheet = true
                                    },
                                    leadingIcon = { Icon(Icons.Outlined.SwapHoriz, contentDescription = null) },
                                )
                            }
                        }
                    }
                }

                // Body fields (top-level only, matching web's !isNested check).
                // A field with nothing to show, such as an unticked box, takes
                // no place.
                if (!isNested) {
                    val format = LocalFormat.current
                    val objects = viewModel.uiState.collectAsState().value.objects
                    val named: (String) -> String? = { id -> objectNamed(id, objects, crmDetails, untitled) }
                    val shown = cardFields
                        .filter { field ->
                            field.id != columnFieldId && field.id != rowFieldId && field.id != titleFieldId
                        }
                        .mapNotNull { field -> fieldShown(field, obj, viewModel, people, format, named) }
                    if (shown.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            shown.forEach { display -> FieldValue(display, compact = true) }
                        }
                    }
                }

                // Nested children
                if (hasChildren && !collapsed) {
                    Spacer(modifier = Modifier.height(8.dp))
                    HorizontalDivider()
                    Spacer(modifier = Modifier.height(8.dp))
                    if (depth < MAX_NESTING_DEPTH) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            children.sortedBy { it.rank }.forEach { child ->
                                BoardCard(
                                    obj = child,
                                    viewModel = viewModel,
                                    crmDetails = crmDetails,
                                    people = people,
                                    borderFieldId = borderFieldId,
                                    childrenByParent = childrenByParent,
                                    columnFieldId = columnFieldId,
                                    rowFieldId = rowFieldId,
                                    depth = depth + 1,
                                    onObjectClick = onObjectClick
                                )
                            }
                        }
                    } else {
                        val deepCount = countDeepChildren(obj.id, childrenByParent)
                        Text(
                            text = nestedCount(deepCount),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
        }
    }

    if (showMoveSheet) {
        MoveObjectSheet(
            obj = obj,
            viewModel = viewModel,
            onDismiss = { showMoveSheet = false }
        )
    }
}

/**
 * How [field]'s value on [obj] shows on a card or a tree row, by the field's
 * type: an option of [obj]'s class by its name and colour, a person by the
 * name [people] gives them (else their fingerprint, never the id), a date as
 * its calendar day, a number in the user's format, a checklist as its
 * progress, another object by the title [named] gives it (never its id).
 * Null when there is nothing to show.
 */
internal fun fieldShown(
    field: CrmField,
    obj: CrmObject,
    viewModel: CrmViewModel,
    people: List<Person>,
    format: Format,
    named: (String) -> String? = { null },
): FieldDisplay? = fieldDisplay(
    type = field.fieldtype,
    value = obj.stringValue(field.id),
    format = format,
    name = field.name,
    choice = { id ->
        viewModel.getOptionsForObject(obj.objectClass, field.id)
            .find { option -> option.id == id }
            ?.let { option -> FieldChoice(option.name, option.colour) }
    },
    person = { id -> people.find { person -> person.id == id }?.name },
    title = named,
)

/**
 * What a card or a row calls the object [id] names among [objects]: its
 * title, else [untitled]; null for an object the CRM does not hold.
 */
internal fun objectNamed(id: String, objects: List<CrmObject>, crmDetails: CrmDetails?, untitled: String): String? {
    val other = objects.find { candidate -> candidate.id == id } ?: return null
    val field = crmDetails?.classes?.find { cls -> cls.id == other.objectClass }?.title.orEmpty()
    return (if (field.isNotBlank()) other.stringValue(field) else "").ifBlank { untitled }
}

/** "+N nested": the cards folded under one past the deepest level drawn. */
@Composable
internal fun nestedCount(count: Int): String =
    stringResource(R.string.crm_board_nested_count, LocalFormat.current.formatNumber(count))

private fun countDeepChildren(parentId: String, childrenByParent: Map<String, List<CrmObject>>): Int {
    val direct = childrenByParent[parentId] ?: return 0
    return direct.size + direct.sumOf { countDeepChildren(it.id, childrenByParent) }
}

/**
 * The drag state the board's cards share. A card takes a drop anywhere on
 * it, above or below by the half the pointer is in, as the web decides by
 * the card's midpoint: a card takes no drop "on" it, so a middle zone for
 * one let a release there fall through to the column, which sent the card
 * to the column's end.
 */
@Composable
internal fun rememberCardDragState(): DragState = rememberDragState(onZoneFraction = 0f)
