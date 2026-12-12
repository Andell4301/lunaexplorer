package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

@Composable
internal fun PhotoTextTools(
    texts: List<PhotoText>,
    selected: PhotoText?,
    onSelect: (Int) -> Unit,
    onEdit: (PhotoText?) -> Unit,
    onRemove: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState())) {
            TextButton(onClick = { onEdit(null) }) { Text("Add text") }
            if (selected != null) {
                TextButton(onClick = { onEdit(selected) }) { Text("Edit text") }
                TextButton(onClick = { onRemove(selected.id) }) { Text("Remove text") }
            }
        }
        if (texts.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (layer in texts) key(layer.id) {
                    FilterChip(selected = selected?.id == layer.id, onClick = { onSelect(layer.id) }, label = {
                        Text(layer.text.lineSequence().firstOrNull(String::isNotBlank).orEmpty(), Modifier.widthIn(max = 160.dp),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    })
                }
            }
        }
    }
}

@Composable
internal fun PhotoTextDialog(
    draft: PhotoText,
    shortSide: Int,
    vaultId: String?,
    onApply: (PhotoText) -> Unit,
    onDismiss: () -> Unit,
) {
    val adding = draft.text.isEmpty()
    var text by remember(draft) { mutableStateOf(draft.text) }
    var style by remember(draft) { mutableStateOf(draft.style) }
    var hex by remember(draft) { mutableStateOf(photoTextHex(draft.style.color)) }
    var chooseFont by remember { mutableStateOf(false) }
    val color = parsePdfAnnotationHex(hex)
    val minimum = maxOf(1f, shortSide * .008f)
    val maximum = maxOf(minimum + 1f, shortSide * .5f)
    val pixels = (style.size * shortSide).coerceIn(minimum, maximum)
    val sizeLabel = "${pixels.roundToInt()} px"
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = LocalVaultScreenshots.current.dialog(vaultId)),
        title = { Text(if (adding) "Add text" else "Edit text") },
        text = vaultDialogContent(vaultId != null) {
            Column(Modifier.fillMaxWidth().fastVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { if (it.length <= 1_000) text = it }, Modifier.fillMaxWidth(),
                    label = { Text("Text") }, maxLines = 4)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Text size", style = MaterialTheme.typography.labelLarge)
                    Text(sizeLabel, style = MaterialTheme.typography.labelLarge)
                }
                Slider(ln(pixels), { style = style.copy(size = exp(it).roundToInt().toFloat() / shortSide) },
                    modifier = Modifier.semantics {
                        contentDescription = "Text size"
                        stateDescription = sizeLabel
                    }, valueRange = ln(minimum)..ln(maximum))
                Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        OutlinedButton(onClick = { chooseFont = true },
                            modifier = Modifier.semantics { contentDescription = "Font" }) { Text(style.font.label) }
                        FastDropdownMenu(expanded = chooseFont, onDismissRequest = { chooseFont = false }) {
                            for (font in PhotoTextFont.entries) {
                                DropdownMenuItem(text = { Text(font.label) }, onClick = {
                                    style = style.copy(font = font)
                                    chooseFont = false
                                })
                            }
                        }
                    }
                    FilterChip(style.bold, { style = style.copy(bold = !style.bold) }, label = { Text("Bold") })
                    FilterChip(style.italic, { style = style.copy(italic = !style.italic) }, label = { Text("Italic") })
                }
                PhotoTextColors(color) { hex = photoTextHex(it) }
                OutlinedTextField(hex, { if (it.length <= 7) hex = it }, Modifier.fillMaxWidth(),
                    label = { Text("Color hex") }, singleLine = true, isError = color == null,
                    trailingIcon = color?.let { value ->
                        {
                            Box(Modifier.size(24.dp).background(Color(value), CircleShape)
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
                        }
                    },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (color != null) onApply(draft.copy(text = text, style = style.copy(color = color)))
            }, enabled = text.isNotBlank() && color != null) { Text(if (adding) "Add" else "Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PhotoTextColors(selected: Int?, onColor: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().fastHorizontalScroll(rememberScrollState()).selectableGroup(),
        verticalAlignment = Alignment.CenterVertically) {
        for ((name, color) in pdfAnnotationColors) {
            val checked = selected == color
            val outline = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
            Box(Modifier.size(48.dp).selectable(checked, role = Role.RadioButton, onClick = { onColor(color) })
                .semantics { contentDescription = "$name text color" }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp).border(if (checked) 2.dp else 1.dp, outline, CircleShape)
                    .padding(4.dp).background(Color(color), CircleShape))
            }
        }
    }
}

private fun photoTextHex(color: Int) = "#%06X".format(color and 0xFFFFFF)
