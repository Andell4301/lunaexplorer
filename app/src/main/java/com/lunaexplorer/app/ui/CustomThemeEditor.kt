package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import com.lunaexplorer.app.model.CustomTheme
import com.lunaexplorer.app.model.Preferences
import java.util.Locale

internal enum class ThemeColor(val label: String) {
    BACKGROUND("Background"), CARDS("Cards"), ACCENT("Accent"), TEXT("Text");

    fun requested(theme: CustomTheme): Int? = when (this) {
        BACKGROUND -> theme.background
        CARDS -> theme.cards
        ACCENT -> theme.accent
        TEXT -> theme.text
    }

    fun displayed(colors: ColorScheme): Int = when (this) {
        BACKGROUND -> colors.background
        CARDS -> colors.surfaceContainer
        ACCENT -> colors.primary
        TEXT -> colors.onSurface
    }.toArgb()

    fun change(theme: CustomTheme, value: Int?) = when (this) {
        BACKGROUND -> theme.copy(background = value ?: CustomTheme().background)
        CARDS -> theme.copy(cards = value)
        ACCENT -> theme.copy(accent = value)
        TEXT -> theme.copy(text = value)
    }
}

private fun Int.colorHex() = String.format(Locale.ROOT, "#%06X", this and 0xFFFFFF)

@Stable
internal class ColorDraft(initial: Int) {
    var color by mutableIntStateOf(initial)
        private set
    var hex by mutableStateOf(initial.colorHex())
        private set
    var valid by mutableStateOf(true)
        private set
    var hue by mutableFloatStateOf(0f)
        private set
    var saturation by mutableFloatStateOf(0f)
        private set
    var lightness by mutableFloatStateOf(0f)
        private set

    init { readColor(initial) }

    private fun readColor(value: Int) {
        color = value
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(value, hsl)
        // A gray has no hue. Keep the previous one until the user adds saturation.
        if (hsl[1] != 0f) hue = hsl[0]
        saturation = hsl[1]
        lightness = hsl[2]
    }

    fun type(value: String): Boolean {
        hex = value
        val digits = value.trim().removePrefix("#")
        valid = (digits.length == 3 || digits.length == 6) && digits.all { it.digitToIntOrNull(16) != null }
        if (!valid) return false
        val rgb = if (digits.length == 3) digits.map { "$it$it" }.joinToString("") else digits
        readColor(rgb.toInt(16) or 0xff000000.toInt())
        return true
    }

    fun adjust(hue: Float = this.hue, saturation: Float = this.saturation, lightness: Float = this.lightness): Int {
        this.hue = hue
        this.saturation = saturation
        this.lightness = lightness
        color = ColorUtils.HSLToColor(floatArrayOf(hue, saturation, lightness))
        hex = color.colorHex()
        valid = true
        return color
    }
}

private val presets = listOf(
    "Black" to Color.Black.toArgb(), "Charcoal" to CustomTheme().background, "Gray" to 0xff77797e.toInt(),
    "Paper" to 0xfff6f2e9.toInt(), "White" to Color.White.toArgb(),
    "Red" to 0xffcc4343.toInt(), "Orange" to 0xffdc6f22.toInt(), "Amber" to 0xffce9414.toInt(),
    "Green" to 0xff408443.toInt(), "Teal" to 0xff00857b.toInt(),
    "Blue" to 0xff3277c8.toInt(), "Indigo" to 0xff575dc3.toInt(), "Violet" to 0xff9353b6.toInt(),
    "Rose" to 0xffc74679.toInt(), "Slate" to 0xff607481.toInt(),
)

@Composable
internal fun CustomThemeColors(theme: CustomTheme, onEdit: (ThemeColor) -> Unit, onChange: (CustomTheme) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Colors", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        TextButton(onClick = { onChange(CustomTheme()) }, enabled = theme != CustomTheme()) { Text("Reset") }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 292.dp && LocalDensity.current.fontScale <= 1.3f) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (group in ThemeColor.entries.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (field in group) {
                        val effective = field.displayed(colors)
                        Row(Modifier.weight(1f).heightIn(min = 62.dp).settingsSearchAnchor(field.label)
                            .clip(MaterialTheme.shapes.medium).background(colors.surfaceContainer)
                            .clickable(role = Role.Button) { onEdit(field) }.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ColorDot(Color(effective))
                            Column(Modifier.weight(1f)) {
                                Text(field.label, style = MaterialTheme.typography.labelLarge)
                                Text(if (field.requested(theme) == null) "Auto" else effective.colorHex(),
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorDot(color: Color, checked: Boolean = false) {
    Box(Modifier.size(32.dp).background(color, CircleShape)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape), contentAlignment = Alignment.Center) {
        if (checked) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp),
            tint = if (color.usesLightInk()) Color.White else Color.Black)
    }
}

@Composable
internal fun ThemeColorEditor(
    preferences: Preferences,
    field: ThemeColor,
    onDismiss: () -> Unit,
    onApply: (CustomTheme) -> Unit,
) {
    val theme = preferences.customTheme
    val colors = MaterialTheme.colorScheme
    val draft = remember(theme, field) { ColorDraft(field.requested(theme) ?: field.displayed(colors)) }
    val candidate = field.change(theme, draft.color)
    val preview = rememberColorScheme(preferences, customTheme = candidate)
    Column(Modifier.fillMaxWidth().imePadding().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemePreview(preview, adjusted = field.displayed(preview) != draft.color)
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = 5, horizontalArrangement = Arrangement.SpaceEvenly) {
            for ((name, color) in presets) {
                val checked = draft.valid && color == draft.color
                IconButton(onClick = { draft.type(color.colorHex()) }, modifier = Modifier.semantics {
                    contentDescription = name
                    selected = checked
                }) { ColorDot(Color(color), checked) }
            }
        }
        ColourPicker(draft)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { onApply(field.change(theme, null)) }) { Text("Default") }
            TextButton(onClick = onDismiss) { Text("Cancel") }
            Button(onClick = { onApply(candidate) }, enabled = draft.valid) { Text("Apply") }
        }
    }
}

@Composable
private fun ThemePreview(colors: ColorScheme, adjusted: Boolean) {
    val shape = MaterialTheme.shapes.medium
    Box(Modifier.fillMaxWidth().background(colors.background, shape)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(12.dp)) {
        Row(Modifier.fillMaxWidth().background(colors.surfaceContainer, MaterialTheme.shapes.small).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.Folder, null, Modifier.size(32.dp), tint = colors.primary)
            Column(Modifier.weight(1f)) {
                Text("Downloads", color = colors.onSurface, style = MaterialTheme.typography.bodyLarge)
                Text(if (adjusted) "Adjusted for contrast" else "Folder  ·  128 items",
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
