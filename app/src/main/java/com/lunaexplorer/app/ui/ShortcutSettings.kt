package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.model.HomeTool
import com.lunaexplorer.app.model.Preferences
import com.lunaexplorer.app.model.RECENT_LOCATION_LIMIT
import com.lunaexplorer.app.storage.MediaCategory
import kotlin.math.roundToInt

@Composable
internal fun HomeSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    ShortcutSections(
        tools = preferences.homeTools,
        categories = preferences.homeCategories,
        onToolsChange = { onChange(preferences.copy(homeTools = it)) },
        onCategoriesChange = { onChange(preferences.copy(homeCategories = it)) },
    )
}

@Composable
internal fun SidebarSettings(preferences: Preferences, onChange: (Preferences) -> Unit) {
    val recentCount = preferences.sidebarRecentCount.coerceIn(0, RECENT_LOCATION_LIMIT)
    val recentLabel = "Recent locations"
    Row(Modifier.fillMaxWidth().settingsSearchAnchor(recentLabel).padding(top = 16.dp)) {
        Text(recentLabel, Modifier.weight(1f))
        Text(recentCount.toString())
    }
    Slider(
        value = recentCount.toFloat(),
        onValueChange = { onChange(preferences.copy(sidebarRecentCount = it.roundToInt())) },
        valueRange = 0f..RECENT_LOCATION_LIMIT.toFloat(),
        steps = RECENT_LOCATION_LIMIT - 1,
        modifier = Modifier.semantics { contentDescription = recentLabel },
    )

    ShortcutSections(
        tools = preferences.sidebarTools,
        categories = preferences.sidebarCategories,
        onToolsChange = { onChange(preferences.copy(sidebarTools = it)) },
        onCategoriesChange = { onChange(preferences.copy(sidebarCategories = it)) },
    )
}

@Composable
private fun ShortcutSections(
    tools: List<HomeTool>,
    categories: List<MediaCategory>,
    onToolsChange: (List<HomeTool>) -> Unit,
    onCategoriesChange: (List<MediaCategory>) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 240.dp
        Column {
            SectionHeading("Tools")
            OrderedShortcuts(HomeTool.entries, tools, HomeTool::label, narrow, onToolsChange)
            SectionHeading("On this device")
            OrderedShortcuts(MediaCategory.entries, categories, MediaCategory::label, narrow, onCategoriesChange)
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun <T> OrderedShortcuts(
    choices: List<T>,
    visible: List<T>,
    title: (T) -> String,
    narrow: Boolean,
    onChange: (List<T>) -> Unit,
) {
    (visible + choices.filterNot { it in visible }).forEachIndexed { index, item ->
        key(item) {
            val shown = index < visible.size
            val label = title(item)
            fun move(to: Int) {
                val moved = visible.toMutableList()
                moved.add(to, moved.removeAt(index))
                onChange(moved)
            }
            val toggle: @Composable () -> Unit = {
                SwitchRow(label, shown) { onChange(if (shown) visible - item else visible + item) }
            }
            val reorder: @Composable () -> Unit = {
                ToolIcon(Icons.Outlined.ArrowUpward, "Move $label up", enabled = index > 0) { move(index - 1) }
                ToolIcon(Icons.Outlined.ArrowDownward, "Move $label down", enabled = index < visible.lastIndex) { move(index + 1) }
            }
            if (narrow) {
                toggle()
                if (shown) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { reorder() }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { toggle() }
                    if (shown) reorder() else Spacer(Modifier.width(96.dp))
                }
            }
        }
    }
}
