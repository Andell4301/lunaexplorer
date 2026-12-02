package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.GroupWork
import androidx.compose.material.icons.outlined.LayersClear
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditExistingAnnotation
import com.lunaexplorer.app.storage.PdfEditGroupChange
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditMarkChanges
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.PdfEditPoint
import com.lunaexplorer.app.storage.supportsMarkColor
import com.lunaexplorer.app.storage.supportsMarkComment
import com.lunaexplorer.app.storage.supportsMarkOpacity
import kotlin.math.roundToInt

internal sealed interface PdfMarkRef {
    data class Added(val index: Int) : PdfMarkRef
    data class Existing(val key: PdfEditItemKey) : PdfMarkRef
}

internal data class PdfMarkTarget(
    val id: PdfMarkRef,
    val kind: PdfEditKind,
    val bounds: PdfEditBounds,
    val hitRegions: List<PdfEditBounds>,
    val locked: Boolean,
    val groupId: String?,
    val opacity: Float,
    val color: Int,
    val comment: String,
    val editable: Boolean,
    val movable: Boolean,
    val canRecolor: Boolean,
    val source: PdfEditExistingAnnotation? = null,
)

internal fun pdfMarksOnPage(plan: PdfEditPlan, page: Int, existing: List<PdfEditExistingAnnotation>): List<PdfMarkTarget> = buildList {
    for (mark in existing) {
        val kind = mark.kind ?: continue
        if (mark.key in plan.removeAnnotations) continue
        val change = plan.annotationProperties[mark.key]
        val bounds = change?.textBounds ?: change?.move?.let { mark.bounds.translated(it) } ?: mark.bounds
        add(PdfMarkTarget(PdfMarkRef.Existing(mark.key), kind, bounds, listOf(bounds), change?.locked ?: mark.locked,
            if (change?.group == null) mark.groupId else change.group.groupId, change?.opacity ?: mark.opacity, change?.color ?: mark.color,
            change?.comment ?: if (kind == PdfEditKind.NOTE) plan.annotationText[mark.key] ?: mark.comment else mark.comment,
            editable = !mark.readOnly, movable = mark.canMove && !mark.readOnly, canRecolor = mark.canRecolor, source = mark))
    }
    plan.annotations.forEachIndexed { index, mark ->
        if (mark.page != page) return@forEachIndexed
        add(PdfMarkTarget(PdfMarkRef.Added(index), mark.kind, mark.bounds, mark.quads.ifEmpty { listOf(mark.bounds) },
            mark.locked, mark.groupId, mark.opacity, mark.color, if (mark.kind == PdfEditKind.NOTE) mark.text else mark.comment,
            editable = true, movable = mark.kind != PdfEditKind.REPLACE_TEXT, canRecolor = mark.kind.supportsMarkColor))
    }
}

internal fun pdfMarkGroup(targets: List<PdfMarkTarget>, id: PdfMarkRef): Set<PdfMarkRef> {
    val group = targets.firstOrNull { it.id == id }?.groupId ?: return setOf(id)
    return targets.filter { it.groupId == group }.mapTo(linkedSetOf()) { it.id }
}

internal fun pdfMarkDelta(targets: List<PdfMarkTarget>, selection: Set<PdfMarkRef>, raw: PdfEditPoint): PdfEditPoint {
    val moving = targets.filter { it.id in selection }
    if (moving.isEmpty() || moving.any { it.locked || !it.movable }) return PdfEditPoint(0f, 0f)
    return PdfEditPoint(raw.x.coerceIn(-moving.minOf { it.bounds.left }.coerceAtLeast(0f),
        (1f - moving.maxOf { it.bounds.right }).coerceAtLeast(0f)),
        raw.y.coerceIn(-moving.minOf { it.bounds.top }.coerceAtLeast(0f),
            (1f - moving.maxOf { it.bounds.bottom }).coerceAtLeast(0f)))
}

internal fun PdfEditBounds.translated(delta: PdfEditPoint): PdfEditBounds =
    PdfEditBounds(left + delta.x, top + delta.y, right + delta.x, bottom + delta.y)

internal fun PdfEditPlan.movePdfMarks(selection: Set<PdfMarkRef>, delta: PdfEditPoint): PdfEditPlan {
    if (delta.x == 0f && delta.y == 0f) return this
    return changePdfMarks(selection, { it.moveOnPdf(delta.x, delta.y) }) { edit ->
        val before = edit.move ?: PdfEditPoint(0f, 0f)
        edit.copy(move = PdfEditPoint(before.x + delta.x, before.y + delta.y).takeUnless { it.x == 0f && it.y == 0f },
            textBounds = edit.textBounds?.translated(delta))
    }
}

internal fun PdfEditPlan.changePdfMarks(
    selection: Set<PdfMarkRef>,
    added: (PdfEditAnnotation) -> PdfEditAnnotation,
    existing: (PdfEditMarkChanges) -> PdfEditMarkChanges,
): PdfEditPlan {
    val sourceChanges = annotationProperties.toMutableMap()
    for (id in selection.filterIsInstance<PdfMarkRef.Existing>()) {
        val changes = existing(sourceChanges[id.key] ?: PdfEditMarkChanges())
        if (changes.isEmpty) sourceChanges.remove(id.key) else sourceChanges[id.key] = changes
    }
    return copy(annotations = annotations.mapIndexed { index, mark ->
        if (PdfMarkRef.Added(index) in selection) added(mark) else mark
    }, annotationProperties = sourceChanges)
}

private fun PdfMarkTarget.withoutUnchangedProperties(edit: PdfEditMarkChanges): PdfEditMarkChanges {
    val base = source ?: return edit
    return edit.copy(locked = edit.locked?.takeUnless { it == base.locked },
        group = edit.group?.takeUnless { it.groupId == base.groupId },
        opacity = edit.opacity?.takeUnless { it == base.opacity },
        color = edit.color?.takeUnless { it == base.color },
        comment = edit.comment?.takeUnless { it == base.comment })
}

internal fun PdfEditPlan.cleanPdfMarkChanges(targets: List<PdfMarkTarget>): PdfEditPlan {
    val changes = annotationProperties.toMutableMap()
    for (target in targets) {
        val id = target.id as? PdfMarkRef.Existing ?: continue
        val current = changes[id.key] ?: continue
        val edit = target.withoutUnchangedProperties(current)
        if (edit.isEmpty) changes.remove(id.key) else changes[id.key] = edit
    }
    return copy(annotationProperties = changes)
}

internal fun PdfEditPlan.groupPdfMarks(selection: Set<PdfMarkRef>, id: String?): PdfEditPlan =
    changePdfMarks(selection, { it.copy(groupId = id) }) { it.copy(group = PdfEditGroupChange(id)) }

internal fun PdfEditPlan.recolorPdfMarks(targets: List<PdfMarkTarget>, color: Int): PdfEditPlan {
    val selection = targets.filter { it.canRecolor && it.editable && !it.locked }.mapTo(hashSetOf()) { it.id }
    return changePdfMarks(selection, { it.copy(color = color) }) { it.copy(color = color) }.cleanPdfMarkChanges(targets)
}

internal fun copyPdfMarks(marks: List<PdfEditAnnotation>, dx: Float, dy: Float, group: String): List<PdfEditAnnotation> {
    if (marks.isEmpty()) return emptyList()
    val left = marks.minOf { it.bounds.left }
    val top = marks.minOf { it.bounds.top }
    val right = marks.maxOf { it.bounds.right }
    val bottom = marks.maxOf { it.bounds.bottom }
    fun offset(before: Float, after: Float, step: Float): Float = when {
        after >= step -> step
        before >= step -> -step
        after >= before -> after
        else -> -before
    }
    val x = offset(left, 1f - right, dx)
    val y = offset(top, 1f - bottom, dy)
    return marks.map { it.moveOnPdf(x, y).copy(groupId = group.takeIf { marks.size > 1 }, locked = false) }
}

@Composable
internal fun PdfMarkActions(
    selected: List<PdfMarkTarget>,
    multi: Boolean,
    onMulti: () -> Unit,
    onLock: (Boolean) -> Unit,
    onGroup: () -> Unit,
    onUngroup: () -> Unit,
    onProperties: () -> Unit,
    onColor: () -> Unit,
    onEdit: ((PdfMarkTarget) -> Unit)?,
    onDuplicate: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    var expanded by remember(selected.map { it.id }) { mutableStateOf(false) }
    val editable = selected.isNotEmpty() && selected.all { it.editable }
    val unlocked = editable && selected.none { it.locked }
    val locked = selected.isNotEmpty() && selected.all { it.locked }
    val groupable = unlocked && selected.size > 1 && selected.all { it.movable } && selected.map { it.groupId }.distinct().let {
        it.size > 1 || it.singleOrNull() == null
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(multi, onMulti, label = { Text("Select multiple", maxLines = 1) })
            if (selected.isNotEmpty()) {
                Text(selected.singleOrNull()?.kind?.label ?: selected.size.toString(), Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ToolIcon(if (locked) Icons.Outlined.LockOpen else Icons.Outlined.Lock, if (locked) "Unlock marks" else "Lock marks",
                    editable) { onLock(!locked) }
                if (groupable) ToolIcon(Icons.Outlined.GroupWork, "Group marks", onClick = onGroup)
                else if (unlocked && selected.any { it.groupId != null }) {
                    ToolIcon(Icons.Outlined.LayersClear, "Ungroup marks", onClick = onUngroup)
                }
                if (unlocked) Box {
                    ToolIcon(Icons.Outlined.MoreVert, "Mark actions") { expanded = true }
                    FastDropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                        val mark = selected.singleOrNull()
                        if (mark != null && onEdit != null && (mark.kind.supportsMarkComment ||
                                mark.kind == PdfEditKind.FREE_TEXT || mark.kind == PdfEditKind.REPLACE_TEXT)) {
                            DropdownMenuItem(text = { Text(if (mark.kind.supportsMarkComment) "Edit comment" else "Edit text") },
                                onClick = { expanded = false; onEdit(mark) })
                        }
                        if (selected.all { it.kind.supportsMarkOpacity }) DropdownMenuItem(
                            text = { Text("Mark properties") }, onClick = { expanded = false; onProperties() })
                        if (selected.all { it.canRecolor }) DropdownMenuItem(
                            text = { Text("Color") }, onClick = { expanded = false; onColor() },
                            leadingIcon = { PdfInkColorIcon(selected.first().color) })
                        if (onDuplicate != null) DropdownMenuItem(text = { Text("Duplicate") },
                            onClick = { expanded = false; onDuplicate() })
                        DropdownMenuItem(text = { Text("Delete") }, onClick = { expanded = false; onDelete() })
                    }
                }
            }
        }
    }
}

@Composable
internal fun PdfMarkPropertiesDialog(selected: List<PdfMarkTarget>, onDismiss: () -> Unit,
    onApply: (opacity: Float?, comment: String?) -> Unit) {
    val mark = selected.singleOrNull()
    val originalOpacity = selected.first().opacity
    val originalComment = mark?.comment.orEmpty()
    var opacity by remember(selected) { mutableStateOf<Float?>(null) }
    var comment by remember(selected) { mutableStateOf(originalComment) }
    var discard by remember(selected) { mutableStateOf(false) }
    val changed = opacity != null || comment != originalComment
    fun leave() { if (changed) discard = true else onDismiss() }
    AlertDialog(onDismissRequest = ::leave, properties = vaultDialogProperties(),
        title = { Text(mark?.kind?.label ?: "${selected.size} marks") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val value = opacity ?: originalOpacity
                val mixed = opacity == null && selected.any { it.opacity != originalOpacity }
                Text(if (mixed) "Opacity · Mixed" else "Opacity · ${(value * 100).roundToInt()}%")
                Slider(value, { opacity = it }, steps = 99, modifier = Modifier.semantics { contentDescription = "Opacity" })
                if (mark?.kind?.supportsMarkComment == true) {
                    OutlinedTextField(comment, { if (it.length <= 12_000) comment = it }, Modifier.fillMaxWidth(),
                        label = { Text("Comment") }, maxLines = 5)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(opacity, comment.takeIf { it != originalComment }) },
                enabled = changed) { Text("Apply") }
        }, dismissButton = { TextButton(::leave) { Text("Cancel") } })
    if (discard) AlertDialog(onDismissRequest = { discard = false }, properties = vaultDialogProperties(),
        title = { Text("Discard mark changes?") },
        confirmButton = { TextButton(onDismiss) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } })
}
