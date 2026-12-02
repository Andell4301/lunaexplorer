package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.StickyNote2
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditKind
import kotlin.math.roundToInt

internal val pdfTextMarkup = setOf(PdfEditKind.HIGHLIGHT, PdfEditKind.UNDERLINE, PdfEditKind.STRIKEOUT, PdfEditKind.SQUIGGLY,
    PdfEditKind.REDACTION, PdfEditKind.REPLACE_TEXT)

internal enum class PdfMarkupMode { TEXT, BOX }

internal val PdfEditKind.label: String
    get() = when (this) {
        PdfEditKind.INK -> "Ink"
        PdfEditKind.HIGHLIGHT -> "Highlight"
        PdfEditKind.UNDERLINE -> "Underline"
        PdfEditKind.STRIKEOUT -> "Strikeout"
        PdfEditKind.SQUIGGLY -> "Squiggly"
        PdfEditKind.NOTE -> "Note"
        PdfEditKind.FREE_TEXT -> "Text box"
        PdfEditKind.REPLACE_TEXT -> "Replace text"
        PdfEditKind.RECTANGLE -> "Rectangle"
        PdfEditKind.ELLIPSE -> "Ellipse"
        PdfEditKind.LINE -> "Line"
        PdfEditKind.ARROW -> "Arrow"
        PdfEditKind.REDACTION -> "Redact"
    }

private val PdfEditKind.icon: ImageVector
    get() = when (this) {
        PdfEditKind.INK -> Icons.Outlined.Draw
        PdfEditKind.HIGHLIGHT -> Icons.Outlined.BorderColor
        PdfEditKind.UNDERLINE -> Icons.Outlined.FormatUnderlined
        PdfEditKind.STRIKEOUT -> Icons.Outlined.StrikethroughS
        PdfEditKind.SQUIGGLY -> Icons.Outlined.Waves
        PdfEditKind.NOTE -> Icons.AutoMirrored.Outlined.StickyNote2
        PdfEditKind.FREE_TEXT -> Icons.Outlined.TextFields
        PdfEditKind.REPLACE_TEXT -> Icons.Outlined.FindReplace
        PdfEditKind.RECTANGLE -> Icons.Outlined.CropSquare
        PdfEditKind.ELLIPSE -> Icons.Outlined.Circle
        PdfEditKind.LINE -> Icons.Outlined.HorizontalRule
        PdfEditKind.ARROW -> Icons.Outlined.NorthEast
        PdfEditKind.REDACTION -> Icons.Outlined.VisibilityOff
    }

internal val pdfAnnotationColors = listOf(
    "Black" to 0xff202124.toInt(), "Blue" to 0xff205eea.toInt(), "Red" to 0xffd73141.toInt(),
    "Yellow" to 0xffffd64c.toInt(), "Green" to 0xff219d72.toInt(), "Purple" to 0xff9352cc.toInt(),
    "White" to 0xffffffff.toInt(),
)

@Composable
internal fun PdfAnnotationTools(
    selected: PdfEditKind?,
    color: Int,
    colorTouched: Boolean,
    width: Float,
    textSize: Float,
    canAnnotate: Boolean,
    canRedact: Boolean,
    onTool: (PdfEditKind?) -> Unit,
    onSize: (Float) -> Unit,
    onSign: () -> Unit,
    markupMode: PdfMarkupMode,
    onMarkupMode: (PdfMarkupMode) -> Unit,
    moveMode: Boolean,
    onMoveMode: () -> Unit,
    onCustomColor: () -> Unit,
) {
    if (!canAnnotate && !canRedact) return
    var choosing by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                IconToggleButton(selected == null && !moveMode, { onTool(null) }) {
                    Icon(Icons.Outlined.PanToolAlt, "Hand")
                }
                FilterChip(moveMode, onMoveMode, label = { Text("Move marks") },
                    leadingIcon = { Icon(Icons.Outlined.OpenWith, null, Modifier.size(18.dp)) })
                FilterChip(selected != null, { choosing = true }, label = { Text(selected?.label ?: "Tools") },
                    leadingIcon = { Icon(selected?.icon ?: Icons.Outlined.Edit, null, Modifier.size(18.dp)) },
                    trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, null, Modifier.size(18.dp)) })
                if (selected != null && selected != PdfEditKind.REDACTION) {
                    val actual = if (!colorTouched && selected == PdfEditKind.HIGHLIGHT) 0xffffd64c.toInt() else color
                    PdfInkColorButton(actual, "Annotation color", onClick = onCustomColor)
                }
            }
            if (selected in pdfTextMarkup && selected != PdfEditKind.REPLACE_TEXT) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(markupMode == PdfMarkupMode.TEXT, { onMarkupMode(PdfMarkupMode.TEXT) }, label = { Text("Text") })
                    FilterChip(markupMode == PdfMarkupMode.BOX, { onMarkupMode(PdfMarkupMode.BOX) }, label = { Text("Box") })
                }
            }
            if (selected == PdfEditKind.FREE_TEXT || selected in pdfStrokeTools) {
                val size = if (selected == PdfEditKind.FREE_TEXT) textSize else width
                val range = if (selected == PdfEditKind.FREE_TEXT) 8f..42f else 1f..16f
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val label = if (selected == PdfEditKind.FREE_TEXT) "Text size" else "Stroke"
                    Text(label, style = MaterialTheme.typography.labelMedium)
                    Slider(size, onSize, Modifier.weight(1f).semantics { contentDescription = label }, valueRange = range)
                    Text("${size.roundToInt()} pt", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
    if (choosing) AlertDialog(onDismissRequest = { choosing = false }, properties = vaultDialogProperties(),
        title = { Text("Tools") },
        text = {
            Column(Modifier.fastVerticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (canAnnotate) PdfToolSection("Draw", pdfStrokeTools, selected, onPick = {
                    choosing = false
                    onTool(it)
                })
                if (canAnnotate || canRedact) PdfToolSection("Markup", pdfTextMarkup.filter {
                    when (it) {
                        PdfEditKind.REPLACE_TEXT -> false
                        PdfEditKind.REDACTION -> canRedact
                        else -> canAnnotate
                    }
                }, selected, onPick = { choosing = false; onTool(it) })
                if (canAnnotate) {
                    SectionHeading("Text and signatures")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (kind in listOf(PdfEditKind.NOTE, PdfEditKind.FREE_TEXT)) {
                            PdfToolChip(kind, selected) { choosing = false; onTool(kind) }
                        }
                        FilterChip(false, { choosing = false; onSign() }, label = { Text("Signature") },
                            leadingIcon = { Icon(Icons.Outlined.Gesture, null, Modifier.size(18.dp)) })
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { choosing = false }) { Text("Close") } })
}

@Composable
private fun PdfToolSection(label: String, kinds: Iterable<PdfEditKind>, selected: PdfEditKind?, onPick: (PdfEditKind) -> Unit) {
    SectionHeading(label)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (kind in kinds) PdfToolChip(kind, selected) { onPick(kind) }
    }
}

@Composable
private fun PdfToolChip(kind: PdfEditKind, selected: PdfEditKind?, onClick: () -> Unit) {
    FilterChip(kind == selected, onClick, label = { Text(kind.label) },
        leadingIcon = { Icon(kind.icon, null, Modifier.size(18.dp)) })
}

private val pdfStrokeTools = setOf(
    PdfEditKind.INK, PdfEditKind.RECTANGLE, PdfEditKind.ELLIPSE, PdfEditKind.LINE, PdfEditKind.ARROW,
)
