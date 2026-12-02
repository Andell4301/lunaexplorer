package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
        divideTools = true,
    )
}

@Composable
private fun ShortcutSections(
    tools: List<HomeTool>,
    categories: List<MediaCategory>,
    onToolsChange: (List<HomeTool>) -> Unit,
    onCategoriesChange: (List<MediaCategory>) -> Unit,
    divideTools: Boolean = false,
) {
    SettingsSectionHeading("Tools", divider = divideTools)
    SettingsOrderList(
        choices = HomeTool.entries,
        shown = tools,
        title = HomeTool::label,
        icon = { it.shortcut.icon },
        onChange = onToolsChange,
        emptyLabel = "No shortcuts shown",
    )
    SettingsSectionHeading("On this device")
    SettingsOrderList(
        choices = MediaCategory.entries,
        shown = categories,
        title = MediaCategory::label,
        icon = ::categoryIcon,
        onChange = onCategoriesChange,
        emptyLabel = "No shortcuts shown",
    )
    Spacer(Modifier.height(32.dp))
}
