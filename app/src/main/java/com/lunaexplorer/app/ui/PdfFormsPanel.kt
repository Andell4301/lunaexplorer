@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.TextFields
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditAnnotation
import com.lunaexplorer.app.storage.PdfEditBounds
import com.lunaexplorer.app.storage.PdfEditField
import com.lunaexplorer.app.storage.PdfEditFieldKind
import com.lunaexplorer.app.storage.PdfEditItemKey
import com.lunaexplorer.app.storage.PdfEditKind
import com.lunaexplorer.app.storage.PdfEditPageInfo
import com.lunaexplorer.app.storage.PdfEditPoint
import com.lunaexplorer.app.storage.existingPdfDatePattern
import com.lunaexplorer.app.storage.formatPdfDate
import com.lunaexplorer.app.storage.parsePdfDate
import java.time.LocalDate

internal enum class PdfFillTool { FIELD, TEXT, CHECK }

internal fun pdfFieldAt(fields: List<PdfEditField>, point: PdfEditPoint, toleranceX: Float, toleranceY: Float): PdfEditField? {
    fun distance(bounds: PdfEditBounds): Float {
        val x = maxOf(bounds.left - point.x, point.x - bounds.right, 0f)
        val y = maxOf(bounds.top - point.y, point.y - bounds.bottom, 0f)
        return if (x > toleranceX || y > toleranceY) Float.POSITIVE_INFINITY else x * x + y * y
    }
    return fields.asSequence().map { it to distance(it.bounds) }.filter { it.second.isFinite() }
        .minWithOrNull(compareBy({ it.second }, { (it.first.bounds.right - it.first.bounds.left) *
            (it.first.bounds.bottom - it.first.bounds.top) }))?.first
}

internal fun pdfCheckMark(page: Int, size: PdfEditPageInfo, point: PdfEditPoint, color: Int): PdfEditAnnotation {
    val width = (15f / size.width).coerceAtMost(.12f)
    val height = (12f / size.height).coerceAtMost(.12f)
    val left = (point.x - width / 2).coerceIn(0f, 1f - width)
    val top = (point.y - height / 2).coerceIn(0f, 1f - height)
    return PdfEditAnnotation(page, PdfEditKind.INK, PdfEditBounds(left, top, left + width, top + height), color,
        width = 1.8f, points = listOf(PdfEditPoint(left, top + height * .57f), PdfEditPoint(left + width * .34f, top + height),
            PdfEditPoint(left + width, top)))
}

internal val PdfEditField.displayLabel: String
    get() {
        val label = name.ifBlank {
            when (kind) {
                PdfEditFieldKind.TEXT -> "Text field"
                PdfEditFieldKind.CHECKBOX -> "Checkbox"
                PdfEditFieldKind.RADIO -> "Radio button"
                PdfEditFieldKind.CHOICE -> "Choice field"
                PdfEditFieldKind.OTHER -> "Field"
            }
        }
        return if (kind == PdfEditFieldKind.RADIO && button != null) "$label · ${button.option}" else label
    }

@Composable
internal fun PdfFillTools(tool: PdfFillTool, hasFields: Boolean, canAnnotate: Boolean, inkColor: Int?, onTool: (PdfFillTool) -> Unit,
    onSign: () -> Unit, onPickColor: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasFields) PdfWorkspaceButton("Fill fields", Icons.Outlined.CheckBox, tool == PdfFillTool.FIELD,
                Modifier.weight(1f).selectable(tool == PdfFillTool.FIELD, role = Role.Tab) { onTool(PdfFillTool.FIELD) })
            if (canAnnotate) {
                PdfWorkspaceButton("Text box", Icons.Outlined.TextFields, tool == PdfFillTool.TEXT,
                    Modifier.weight(1f).selectable(tool == PdfFillTool.TEXT, role = Role.Tab) { onTool(PdfFillTool.TEXT) })
                PdfWorkspaceButton("Check mark", Icons.Outlined.Check, tool == PdfFillTool.CHECK,
                    Modifier.weight(1f).selectable(tool == PdfFillTool.CHECK, role = Role.Tab) { onTool(PdfFillTool.CHECK) })
                PdfWorkspaceButton("Signature", Icons.Outlined.Gesture, false,
                    Modifier.weight(1f).clickable(role = Role.Button, onClick = onSign))
                if (inkColor != null) PdfInkColorButton(inkColor,
                    if (tool == PdfFillTool.CHECK) "Check mark color" else "Text box color", onClick = onPickColor)
            }
        }
    }
}

@Composable
internal fun PdfFieldBar(field: PdfEditField?, index: Int, count: Int, onShow: () -> Unit, onMove: (Int) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateBefore, "Previous field", enabled = index > 0) { onMove(index - 1) }
            TextButton(onShow, Modifier.weight(1f)) {
                Icon(Icons.AutoMirrored.Outlined.FormatListBulleted, null, Modifier.size(18.dp))
                Text(field?.displayLabel ?: "Fields ($count)", Modifier.padding(start = 6.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ToolIcon(Icons.AutoMirrored.Outlined.NavigateNext, "Next field", enabled = index < count - 1) { onMove(index + 1) }
        }
    }
}

@Composable
internal fun PdfFieldList(fields: List<Pair<Int, PdfEditField>>, values: Map<PdfEditItemKey, String>,
    active: PdfEditItemKey?, onDismiss: () -> Unit, onOpen: (PdfEditField) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text("Form fields") }, text = {
        FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
            items(fields, key = { (_, field) -> "${field.key.page}-${field.key.index}" }) { (page, field) ->
                val value = values[field.key] ?: field.value
                val status = when (field.kind) {
                    PdfEditFieldKind.CHECKBOX, PdfEditFieldKind.RADIO -> if (value == "true") "Selected" else "Clear"
                    else -> value.ifBlank { "Empty" }
                }
                ListItem(headlineContent = { Text(field.displayLabel, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text("Page $page · $status", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    trailingContent = if (field.key == active) { { Icon(Icons.Outlined.Check, null) } } else null,
                    modifier = Modifier.clickable { onOpen(field) })
            }
        }
    }, confirmButton = { TextButton(onDismiss) { Text("Close") } })
}

@Composable
internal fun PdfFieldChoices(field: PdfEditField, value: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(), title = { Text(field.displayLabel) }, text = {
        FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
            items(field.options) { option ->
                Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { onPick(option) }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(option == value, onClick = null)
                    Text(option, Modifier.padding(start = 10.dp))
                }
            }
        }
    }, confirmButton = { TextButton(onDismiss) { Text("Cancel") } })
}

private const val millisecondsPerDay = 86_400_000L

@Composable
internal fun PdfDatePickerDialog(value: String = "", pattern: String? = null, onDismiss: () -> Unit, onApply: (String) -> Unit) {
    val datePattern = remember(value, pattern) { pattern ?: existingPdfDatePattern(value) }
    val today = remember { LocalDate.now() }
    val current = remember(value, datePattern) { parsePdfDate(value, datePattern) ?: today }
    val state = rememberDatePickerState(initialSelectedDateMillis = current.toEpochDay() * millisecondsPerDay,
        yearRange = minOf(current.year, 1900)..maxOf(current.year, 2100))
    DatePickerDialog(onDismissRequest = onDismiss, properties = vaultDialogProperties(usePlatformDefaultWidth = false),
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { onApply(formatPdfDate(today, datePattern)) }) { Text("Today") }
            }
        }, confirmButton = {
            TextButton(enabled = state.selectedDateMillis != null, onClick = {
                state.selectedDateMillis?.let { onApply(formatPdfDate(LocalDate.ofEpochDay(Math.floorDiv(it, millisecondsPerDay)), datePattern)) }
            }) { Text("Choose") }
        }) { DatePicker(state) }
}
