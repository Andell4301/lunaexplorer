@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.data.SettingsRegistry
import com.lunaexplorer.app.model.*
import com.lunaexplorer.app.storage.ViewerAdvertising

internal enum class FileSettingsDetail(val title: String) {
    MEDIA("Media categories"), DEFAULTS("Default apps"), FOLDERS("Per-folder display settings")
}

internal data class SettingsLocation(
    val page: SettingsPage? = null,
    val network: NetworkKind? = null,
    val detail: FileSettingsDetail? = null,
    val exportCategory: String? = null,
) {
    val path = if (exportCategory != null) "Export › $exportCategory"
        else listOfNotNull(page?.title, network?.title, detail?.title).joinToString(" › ")
}

internal data class SettingsHit(
    val title: String,
    val location: SettingsLocation,
    val anchor: String = title,
    val keywords: String = "",
) {
    val context = location.path
    val terms = searchText("$title ${context.takeUnless { it == SettingsPage.TRANSFER.title }.orEmpty()} $keywords")
}

private val whitespace = Regex("\\s+")

private fun searchText(text: String) = text.lowercase().replace("colour", "color")

private val settingsIndex by lazy {
    buildList<SettingsHit> {
        fun addHit(page: SettingsPage, title: String, anchor: String = title, keywords: String = "",
            network: NetworkKind? = null, detail: FileSettingsDetail? = null, exportCategory: String? = null) {
            add(SettingsHit(title, SettingsLocation(page, network, detail, exportCategory), anchor, keywords))
        }

        for (page in SettingsPage.entries) addHit(page, page.title,
            keywords = if (page == SettingsPage.VAULTS) "encrypted gocryptfs" else "")
        for (detail in FileSettingsDetail.entries) addHit(SettingsPage.FILES, detail.title, detail = detail)
        for (kind in NetworkKind.entries) {
            addHit(SettingsPage.NETWORK, kind.title, network = kind)
            if (kind != NetworkKind.SSH) addHit(SettingsPage.NETWORK, "Network thumbnails",
                keywords = "MB per thumbnail download budget size limit", network = kind)
            addHit(SettingsPage.NETWORK, if (kind == NetworkKind.B2) "Add a B2 account" else "Add an ${kind.title} server",
                anchor = if (kind == NetworkKind.B2) "Accounts" else "Servers",
                keywords = if (kind == NetworkKind.B2) "bucket application key" else "host account credentials password",
                network = kind)
        }
        addHit(SettingsPage.NETWORK, "Clear cached lists", "Cached lists", "cache", NetworkKind.B2)
        addHit(SettingsPage.NETWORK, "Deleting on B2", "Deleting",
            VersionedDelete.entries.joinToString(" ") { it.label }, NetworkKind.B2)
        addHit(SettingsPage.NETWORK, "Lock behind biometrics or device credential", keywords = "network credential vault fingerprint PIN")
        addHit(SettingsPage.VAULTS, "Vault thumbnails", keywords = "optional gocryptfs previews")
        addHit(SettingsPage.VAULTS, "Forget saved vault passwords", keywords = "gocryptfs credentials fingerprint")
        addHit(SettingsPage.ACCESS, "Turn on full access", keywords = "storage permission")
        addHit(SettingsPage.ACCESS, "Add a location", keywords = "storage grant")
        addHit(SettingsPage.TRANSFER, "Export settings", anchor = "Export", keywords = "backup settings file")
        addHit(SettingsPage.TRANSFER, "Import settings", anchor = "Import",
            keywords = "restore backup settings file credentials gocryptfs " +
                SettingsRegistry.units.filter { it.sensitive }.joinToString(" ") { it.label })
        addHit(SettingsPage.ABOUT, "Reset all settings")
        addHit(SettingsPage.LOGS, "View log")
        for (kind in ViewerAdvertising.kinds) addHit(SettingsPage.OPEN_WITH, kind.label)

        for (unit in SettingsRegistry.units) {
            if (unit.sensitive || unit.page == "Bookmarks") {
                addHit(SettingsPage.TRANSFER, unit.label, exportCategory = unit.page, keywords = when (unit.page) {
                    "Vaults" -> "gocryptfs encrypted vault credentials"
                    "Network" -> "network account credentials"
                    else -> ""
                })
                continue
            }
            val detail = when (unit.page) {
                "Media categories" -> FileSettingsDetail.MEDIA
                "Default apps" -> FileSettingsDetail.DEFAULTS
                else -> null
            }
            val page = when {
                detail != null -> SettingsPage.FILES
                unit.page == "Subtitles" -> SettingsPage.PLAYER
                else -> SettingsPage.entries.firstOrNull { it.title == unit.page } ?: continue
            }
            if (page == SettingsPage.NETWORK || unit.id == "files.folderViews") continue
            val title = when (unit.id) {
                "files.vaultThumbnailsMaxMb" -> "Maximum vault file size (MB)"
                "subtitles.enabled" -> "Custom appearance"
                "subtitles.bold" -> "Bold text"
                "subtitles.edge" -> "Text edge"
                else -> unit.label.replace("colour", "color")
            }
            val anchor = when (unit.id) {
                "files.view", "files.gridCell" -> "Default view"
                "files.descending" -> "Sort by"
                "appearance.accentSeed" -> "Accent"
                "appearance.hiddenIconFade", "appearance.hiddenTextFade" -> "Hidden items"
                "start.path" -> "Custom folder"
                "documents.folders" -> "Add a folder"
                "deleting.largeDeleteGb" -> "Large deletion warning"
                "subtitles.edgeColor", "subtitles.outlineThicknessPercent" -> "Text edge"
                "files.vaultThumbnailsMaxMb" -> "Vault thumbnails"
                else -> title
            }
            val keywords = when (unit.id) {
                "openWith.offerSoundPicker" -> "alarm ringtone notification"
                "files.vaultLockTimeoutMinutes" -> "gocryptfs automatic background autolock"
                "files.vaultThumbnailsMaxMb" -> "gocryptfs thumbnails preview limit"
                "vaults.thumbnailOverrides" -> "gocryptfs thumbnail previews override per vault"
                "appearance.theme" -> "dark light follow system"
                "appearance.accentSeed" -> "custom hex hue saturation lightness"
                "appearance.syntaxScheme" -> SyntaxScheme.entries.joinToString(" ") { it.label }
                "files.view" -> ViewMode.entries.joinToString(" ") { it.label }
                "files.sort" -> SortOrder.entries.joinToString(" ") { it.label }
                "files.dropAction" -> DropAction.entries.joinToString(" ") { it.label }
                "video.exitBehavior" -> VideoExitBehavior.entries.joinToString(" ") { it.label }
                "pdf.direction" -> PdfDirection.entries.joinToString(" ") { it.label }
                "pdf.pageLayout" -> PdfPageLayout.entries.joinToString(" ") { it.label }
                else -> ""
            }
            addHit(page, title, anchor, "${unit.page} ${unit.label} $keywords", detail = detail)
        }
    }.distinctBy { it.location to it.title }
}

internal fun findSettings(query: String): List<SettingsHit> {
    val words = searchText(query).split(whitespace).filter(String::isNotEmpty)
    if (words.isEmpty()) return SettingsPage.entries.map { SettingsHit(it.title, SettingsLocation(it)) }
    val phrase = words.joinToString(" ")
    return settingsIndex.filter { hit -> words.all { it in hit.terms } }
        .sortedBy { hit -> when {
            searchText(hit.title) == phrase -> 0
            words.all { it in searchText(hit.title) } -> 1
            else -> 2
        } }
}

@Composable
internal fun SettingsSearchField(query: String, modifier: Modifier, onQueryChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        OutlinedTextField(query, onQueryChange, singleLine = true, placeholder = { Text("Search settings") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            modifier = modifier.focusRequester(focus).testTag("settingsSearchQuery"))
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
internal fun SettingsSearchResults(query: String, onOpen: (SettingsHit) -> Unit) {
    val hits = remember(query) { findSettings(query) }
    val keyboard = LocalSoftwareKeyboardController.current
    if (hits.isEmpty()) Text("No matching settings", Modifier.padding(vertical = 16.dp),
        style = MaterialTheme.typography.bodyMedium)
    hits.forEach { hit ->
        SettingsLink(hit.title, hit.context.takeUnless { it == hit.title }.orEmpty()) {
            keyboard?.hide()
            onOpen(hit)
        }
    }
}

internal val LocalSettingsSearchAnchor = compositionLocalOf<String?> { null }

@Composable
internal fun Modifier.settingsSearchAnchor(label: String): Modifier {
    if (LocalSettingsSearchAnchor.current != label) return this
    val requester = remember { BringIntoViewRequester() }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(placed) { if (placed) requester.bringIntoView() }
    return bringIntoViewRequester(requester).onGloballyPositioned { placed = true }
}
