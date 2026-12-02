package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditDocument
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditExistingAnnotation
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditPlan
import com.lunaexplorer.app.storage.editPageInfo
import com.lunaexplorer.app.storage.supportsMarkComment

@Composable
internal fun PdfCommentsPanel(
    document: PdfEditDocument,
    plan: PdfEditPlan,
    modifier: Modifier,
    canAnnotate: Boolean,
    onOpen: (Int, PdfEditBounds, PdfMarkRef) -> Unit,
    onEditAdded: (Int) -> Unit,
    onEditExisting: (PdfEditExistingAnnotation) -> Unit,
    onRemoveAdded: (Int) -> Unit,
    onRemoveExisting: (PdfEditItemKey) -> Unit,
) {
    val positions = remember(plan.pages) { plan.pages.mapIndexed { index, page -> page.sourceIndex to index + 1 }.toMap() }
    val added = remember(plan.annotations, positions) {
        plan.annotations.withIndex().filter { it.value.page in positions }.sortedBy { positions[it.value.page] }
    }
    val existing = remember(plan.removeAnnotations, positions) {
        plan.pages.flatMap { page -> document.editPageInfo(page).annotations }
            .filterNot { it.key in plan.removeAnnotations }
    }
    if (added.isEmpty() && existing.isEmpty()) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Text("No annotations") }
        return
    }
    FastLazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        if (added.isNotEmpty()) item { SectionHeading("Added") }
        items(added, key = { "added-${it.index}" }) { (index, mark) ->
            val text = if (mark.kind.supportsMarkComment && mark.kind != PdfEditKind.NOTE) mark.comment else mark.text
            val editable = !mark.locked && (canAnnotate || mark.kind == PdfEditKind.REDACTION)
            PdfCommentRow(mark.kind.label, text, positions.getValue(mark.page),
                onOpen = { onOpen(mark.page, mark.bounds, PdfMarkRef.Added(index)) },
                onEdit = if (editable && mark.kind.isPdfCommentEditable) { { onEditAdded(index) } } else null,
                onDelete = if (editable) { { onRemoveAdded(index) } } else null)
        }
        if (existing.isNotEmpty()) item { SectionHeading("In document") }
        items(existing, key = { "source-${it.key.page}-${it.key.index}" }) { mark ->
            val change = plan.annotationProperties[mark.key]
            val editable = canAnnotate && !mark.readOnly && !(change?.locked ?: mark.locked)
            val text = if (mark.kind?.supportsMarkComment == true) change?.comment ?: mark.comment
                else plan.annotationText[mark.key] ?: mark.text
            val bounds = change?.textBounds ?: change?.move?.let { mark.bounds.translated(it) } ?: mark.bounds
            PdfCommentRow(mark.kind?.label ?: "Annotation", text,
                positions.getValue(mark.key.page), onOpen = { onOpen(mark.key.page, bounds, PdfMarkRef.Existing(mark.key)) },
                onEdit = if (editable && mark.kind?.isPdfCommentEditable == true) { { onEditExisting(mark) } } else null,
                onDelete = if (editable) { { onRemoveExisting(mark.key) } } else null)
        }
    }
}

private val PdfEditKind.isPdfCommentEditable: Boolean
    get() = supportsMarkComment || this == PdfEditKind.FREE_TEXT || this == PdfEditKind.REPLACE_TEXT

@Composable
private fun PdfCommentRow(label: String, text: String, page: Int, onOpen: () -> Unit,
    onEdit: (() -> Unit)?, onDelete: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(start = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("$label · Page $page", style = MaterialTheme.typography.titleSmall)
            if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodyMedium,
                maxLines = 3, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ToolIcon(Icons.Outlined.Place, "Go to annotation", onClick = onOpen)
        if (onEdit != null) ToolIcon(Icons.Outlined.Edit, "Edit annotation", onClick = onEdit)
        if (onDelete != null) ToolIcon(Icons.Outlined.DeleteOutline, "Remove annotation", onClick = onDelete)
    }
    HorizontalDivider()
}
