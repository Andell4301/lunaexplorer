package com.lunaexplorer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.PackageInfoCompat
import com.lunaexplorer.app.R
import com.lunaexplorer.app.model.Accent
import com.lunaexplorer.app.model.ThemeMode
import com.lunaexplorer.app.model.Preferences

@Composable
internal fun LunaAbout(onLicenses: () -> Unit) {
    val context = LocalContext.current
    val info = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${stringResource(R.string.app_name)} ${info.versionName.orEmpty()}",
                    Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                Text("Build ${PackageInfoCompat.getLongVersionCode(info)}", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text("GPL-3.0-only", style = MaterialTheme.typography.bodyMedium)
                val source = "https://github.com/Andell4301/lunaexplorer"
                Text(buildAnnotatedString { withLink(LinkAnnotation.Url(source)) { append(source) } },
                    style = MaterialTheme.typography.bodyMedium, color = colors.primary)
            }
        }
        HorizontalDivider(Modifier.padding(top = 16.dp))
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClick = onLicenses),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.Description, null, tint = colors.primary)
            Text("Open source licenses", Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun LunaColors(preferences: Preferences, onChange: (Preferences) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Text("Theme", Modifier.settingsSearchAnchor("Theme"), style = MaterialTheme.typography.titleSmall)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (mode in ThemeMode.entries) {
                FilterChip(selected = mode == preferences.theme,
                    onClick = { onChange(preferences.copy(theme = mode)) },
                    label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) })
            }
        }
        Row(Modifier.fillMaxWidth().settingsSearchAnchor("Accent").padding(top = 8.dp)) {
            Text("Accent", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (preferences.accent != Accent.CUSTOM) {
                Text(preferences.accent.label, color = colors.primary, style = MaterialTheme.typography.titleSmall)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val count = Accent.entries.size
            val capacity = (maxWidth / 48.dp).toInt().coerceAtLeast(1)
            val rows = (count + capacity - 1) / capacity
            FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = (count + rows - 1) / rows,
                horizontalArrangement = Arrangement.SpaceEvenly) {
                for (value in Accent.entries) {
                    val swatch = rememberColorScheme(preferences.theme, value, preferences.accentSeed).primary
                    val selected = value == preferences.accent
                    val custom = value == Accent.CUSTOM
                    val icon = when {
                        selected -> Icons.Outlined.Check
                        custom -> Icons.Outlined.Edit
                        value == Accent.SYSTEM -> Icons.Outlined.Palette
                        else -> null
                    }
                    val outline = when {
                        selected -> Modifier.border(2.dp, swatch, CircleShape)
                        custom -> Modifier.border(1.dp, colors.outlineVariant, CircleShape)
                        else -> Modifier
                    }
                    Row(Modifier.clip(CircleShape)
                        .selectable(selected, role = Role.RadioButton) { onChange(preferences.copy(accent = value)) }
                        .semantics { contentDescription = "${value.label} accent" }
                        .padding(4.dp).then(outline), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(40.dp).padding(4.dp).background(swatch, CircleShape),
                            contentAlignment = Alignment.Center) {
                            if (icon != null) {
                                Icon(icon, null, Modifier.size(18.dp),
                                    tint = if (swatch.luminance() > .18f) Color.Black else Color.White)
                            }
                        }
                        if (custom) Text(value.label, Modifier.padding(start = 4.dp, end = 12.dp),
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
