@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.model.BrowserState
import com.lunaexplorer.app.storage.b2.B2Account
import com.lunaexplorer.app.storage.smb.SmbAccount
import com.lunaexplorer.app.storage.transfer.TransferAccount

@Composable
internal fun SettingsScreen(
    state: BrowserState,
    viewModel: BrowserViewModel,
    actions: LunaActions,
    onRecycleBin: () -> Unit,
    initialPage: SettingsPage? = null,
    onDismiss: () -> Unit,
) {
    val preferences = state.preferences
    val onChange = viewModel::setPreferences
    var location by remember(initialPage) { mutableStateOf(SettingsLocation(initialPage)) }
    val page = location.page
    val network = location.network
    val vaultKind = location.vaultKind
    val mediaCategories = location.detail == SettingsDetail.MEDIA
    var credentialOrigin by remember { mutableStateOf<SettingsLocation?>(null) }
    fun navigate(to: SettingsLocation) {
        if (to.page == SettingsPage.CREDENTIALS && page != SettingsPage.CREDENTIALS) credentialOrigin = location
        location = to
    }
    val onCredentials = { navigate(SettingsLocation(SettingsPage.CREDENTIALS)) }
    var searchOrigin by remember { mutableStateOf<SettingsLocation?>(null) }
    var searchResult by remember { mutableStateOf<SettingsHit?>(null) }
    var query by remember { mutableStateOf("") }
    val searching = searchOrigin != null && searchResult == null
    fun showResults() {
        searchResult = null
        searchOrigin?.let { location = it }
    }
    var confirmReset by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Pair<SmbAccount, Boolean>?>(null) }
    var editingB2 by remember { mutableStateOf<Pair<B2Account, Boolean>?>(null) }
    var editingTransfer by remember { mutableStateOf<Pair<TransferAccount, Boolean>?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var viewingLog by remember { mutableStateOf(false) }
    val procedureBack = remember { ProcedureSettingsBack() }
    val recordingLog by viewModel.debugLog.recording.collectAsState()
    val leave: () -> Unit = {
        when {
            searching -> {
                searchOrigin = null
                query = ""
            }
            page == SettingsPage.PROCEDURES && procedureBack.action != null -> procedureBack.action?.invoke()
            searchResult?.location == location -> showResults()
            location.networkCredentials -> location = location.copy(networkCredentials = false)
            page == SettingsPage.CREDENTIALS && credentialOrigin != null -> {
                location = requireNotNull(credentialOrigin)
                credentialOrigin = null
            }
            vaultKind != null -> location = location.copy(vaultKind = null)
            location.detail != null || network != null || location.vaultFormat != null -> location = SettingsLocation(page)
            page == initialPage && initialPage != null -> onDismiss()
            page != null -> location = SettingsLocation()
            else -> onDismiss()
        }
    }
    val searchScroll = remember(query) { ScrollState(0) }
    val resultScroll = remember(searchResult) { ScrollState(0) }
    val scroll = rememberScrollState()
    val shortcutsScroll = remember(page) { ScrollState(0) }
    val categoriesScroll = rememberScrollState()
    LaunchedEffect(mediaCategories) { if (mediaCategories) categoriesScroll.scrollTo(0) }
    val networkScroll = rememberScrollState()
    val networkMenuScroll = rememberScrollState()
    val credentialScroll = remember(page, location.networkCredentials) { ScrollState(0) }
    val vaultFormatScroll = rememberScrollState()
    LaunchedEffect(network, vaultKind) { if (network != null || vaultKind != null) networkScroll.scrollTo(0) }
    // This window covers the one the browser's own message bar is drawn in.
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        state.message?.let {
            messages.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.dismissMessage()
        }
    }
    val protectWindow = vaultKind != null || page == SettingsPage.CREDENTIALS
    ProtectDialogOverview(protectWindow)
    val properties = if (protectWindow) DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)
        else vaultDialogProperties(usePlatformDefaultWidth = false)
    Dialog(onDismissRequest = leave, properties = properties, content = vaultDialogContent(if (protectWindow) true else null) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon(Icons.AutoMirrored.Outlined.ArrowBack, "Back", onClick = leave)
                    if (searching) SettingsSearchField(query, Modifier.weight(1f)) { query = it }
                    else {
                        Text(if (location.networkCredentials) "Network credentials" else location.detail?.title ?: vaultKind?.displayName ?: location.vaultFormat?.title ?: network?.title ?: page?.title ?: "Settings",
                            Modifier.weight(1f).padding(start = 8.dp),
                            style = MaterialTheme.typography.titleLarge)
                        ToolIcon(Icons.Outlined.Search, "Search settings") {
                            if (searchOrigin == null) searchOrigin = location
                            showResults()
                        }
                    }
                }
                if (searching) {
                    Column(Modifier.weight(1f).fastVerticalScroll(searchScroll).padding(horizontal = 20.dp)) {
                        SettingsSearchResults(query) {
                            location = it.location
                            searchResult = it
                        }
                    }
                }
                // Keep an inline editor composed while the query is open so cancelling restores its draft.
                val pane = if (searching) Modifier.clearAndSetSemantics {}.layout { _, _ -> layout(0, 0) {} }
                    else Modifier.weight(1f)
                Column(pane.fastVerticalScroll(when {
                    searchResult?.location == location -> resultScroll
                    page == SettingsPage.HOME || page == SettingsPage.SIDEBAR -> shortcutsScroll
                    mediaCategories -> categoriesScroll
                    network != null || vaultKind != null -> networkScroll
                    location.vaultFormat != null -> vaultFormatScroll
                    page == SettingsPage.NETWORK -> networkMenuScroll
                    page == SettingsPage.CREDENTIALS -> credentialScroll
                    else -> scroll
                }).padding(horizontal = 20.dp)) {
                    val anchor = searchResult?.takeIf { it.location == location }?.anchor
                    CompositionLocalProvider(LocalSettingsSearchAnchor provides anchor) {
                        when (page) {
                            null -> {
                                Spacer(Modifier.height(6.dp))
                                SettingsPage.entries.forEach { entry ->
                                    SettingsLink(entry.title, summaryOf(entry, state, recordingLog)) { location = SettingsLocation(entry) }
                                }
                                Spacer(Modifier.height(32.dp))
                            }

                            SettingsPage.ACCESS -> StorageAccessSettings(state, viewModel, actions)
                            SettingsPage.START -> StartSettings(preferences, state.directoryPath, onChange)
                            SettingsPage.APPEARANCE -> AppearanceSettings(preferences, onChange)
                            SettingsPage.HOME -> HomeSettings(preferences, onChange)
                            SettingsPage.SIDEBAR -> SidebarSettings(preferences, onChange)
                            // A page of its own, not an AlertDialog: a text field in a dialog nested in this
                            // Dialog never goes idle.
                            SettingsPage.FILES -> if (mediaCategories) {
                                SwitchRow("Ignore dot files", preferences.ignoreDotFiles,
                                    "Leave names beginning with a dot out of the category views") {
                                    onChange(preferences.copy(ignoreDotFiles = it))
                                }
                                SwitchRow("Include .nomedia folders", preferences.includeNomedia) {
                                    onChange(preferences.copy(includeNomedia = it))
                                }
                                CategoryExtras(preferences, onChange)
                                Spacer(Modifier.height(32.dp))
                            } else FileSettings(
                                state, onChange,
                                onMediaCategories = { location = location.copy(detail = SettingsDetail.MEDIA) },
                                onOpenDefaults = { location = location.copy(detail = SettingsDetail.DEFAULTS) },
                                onFolderViews = { location = location.copy(detail = SettingsDetail.FOLDERS) },
                            )
                            SettingsPage.VAULTS -> if (vaultKind == null) {
                                VaultSettings(preferences, viewModel, onChange, location, ::navigate)
                            } else key(vaultKind) { RemoteVaultSettings(vaultKind, viewModel, onDismiss) }
                            SettingsPage.OPEN_WITH -> OpenWithLunaSettings(preferences, onChange)
                            SettingsPage.DOCUMENTS -> DocumentProviderSettings(preferences, viewModel, onChange)
                            SettingsPage.CREDENTIALS -> if (location.networkCredentials) {
                                NetworkCredentialEntries(state, viewModel, actions,
                                    editSmb = { editing = it to false }, editB2 = { editingB2 = it to false },
                                    editTransfer = { editingTransfer = it to false })
                            } else CredentialVaultSettings(state, viewModel, actions,
                                manageNetwork = { location = location.copy(networkCredentials = true) }, discard = { confirmDiscard = true })
                            SettingsPage.NETWORK -> when (network) {
                                null -> NetworkSettings(state) { location = location.copy(network = it) }
                                NetworkKind.SMB -> SmbSettings(state, onChange, onCredentials) { account, isNew -> editing = account to isNew }
                                NetworkKind.B2 -> B2Settings(state, viewModel, onCredentials) { account, isNew -> editingB2 = account to isNew }
                                NetworkKind.FTP, NetworkKind.SFTP, NetworkKind.SSH -> TransferSettings(requireNotNull(network), state, onChange, onCredentials) {
                                    account, isNew -> editingTransfer = account to isNew
                                }
                            }
                            SettingsPage.PLAYER -> PlayerSettings(preferences, onChange)
                            SettingsPage.AUDIO -> AudioPlayerSettings(preferences, onChange)
                            SettingsPage.PDF -> PdfSettings(preferences, onChange)
                            SettingsPage.TERMINAL -> TerminalSettings(preferences, onChange)
                            SettingsPage.DELETING -> DeletingSettings(state, viewModel, onRecycleBin)
                            SettingsPage.PROCEDURES -> ProcedureSettings(state, viewModel.procedures, viewModel.bookmarks, actions) {
                                procedureBack.action = it
                            }
                            SettingsPage.TRANSFER -> SettingsTransferPage(state, viewModel, actions, location.exportCategory)
                            SettingsPage.LOGS -> DebugLogSettings(recordingLog, viewModel) { viewingLog = true }
                            SettingsPage.ADVANCED -> AdvancedSettings(preferences, onChange)
                            SettingsPage.ABOUT -> AboutSettings { confirmReset = true }
                        }
                    }
                }
                BackHandler(enabled = searching, onBack = leave)
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))

                if (!searching && location.detail == SettingsDetail.FOLDERS) {
                    AlertDialog(
                        onDismissRequest = leave,
                        title = { Text("Per-folder display settings") },
                        text = {
                            Column(Modifier.fastVerticalScroll(rememberScrollState())) {
                                FolderViews(state, viewModel)
                            }
                        },
                        confirmButton = { TextButton(onClick = leave) { Text("Done") } },
                    )
                }
                if (!searching && location.detail == SettingsDetail.DEFAULTS) {
                    AlertDialog(
                        onDismissRequest = leave,
                        title = { Text("Default apps") },
                        text = {
                            Column(Modifier.fastVerticalScroll(rememberScrollState())) { OpenDefaultsSetting(viewModel) }
                        },
                        confirmButton = { TextButton(onClick = leave) { Text("Done") } },
                    )
                }
                editing?.let { (account, isNew) ->
                    SmbAccountEditor(account, isNew, viewModel, actions) { editing = null }
                }
                editingB2?.let { (account, isNew) ->
                    B2AccountEditor(account, isNew, viewModel, actions) { editingB2 = null }
                }
                editingTransfer?.let { (account, isNew) ->
                    TransferAccountEditor(account, isNew, viewModel, actions, terminal = network == NetworkKind.SSH) { editingTransfer = null }
                }
                if (viewingLog) DebugLogScreen(viewModel, state.directoryPath) { viewingLog = false }
                if (confirmDiscard) {
                    AlertDialog(
                        onDismissRequest = { confirmDiscard = false },
                        title = { Text("Discard the vault?") },
                        text = { Text("This removes saved network credentials, remembered vaults and their saved logins.") },
                        confirmButton = {
                            TextButton(onClick = { confirmDiscard = false; viewModel.runInBackground { viewModel.vault.discard() } }) { Text("Discard") }
                        },
                        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Cancel") } },
                    )
                }
                if (confirmReset) {
                    AlertDialog(
                        onDismissRequest = { confirmReset = false },
                        title = { Text("Reset all settings?") },
                        text = {
                            Text("Every setting here, every folder's own view and sort, and the bookmarks " +
                                "these switches own go back to how they arrive. Your files, your own " +
                                "bookmarks and the access you have granted are untouched.")
                        },
                        confirmButton = {
                            TextButton(onClick = { confirmReset = false; viewModel.resetSettings() }) { Text("Reset") }
                        },
                        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } },
                    )
                }
            }
            SnackbarHost(messages, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
            }
        }
    })
}

internal enum class SettingsPage(val title: String) {
    ACCESS("Storage access"),
    START("Where Luna opens"),
    APPEARANCE("Appearance"),
    HOME("Home screen"),
    SIDEBAR("Sidebar"),
    FILES("Files and folders"),
    VAULTS("Vaults"),
    CREDENTIALS("Credential vault"),
    OPEN_WITH("Open with Luna"),
    DOCUMENTS("Document provider"),
    NETWORK("Network"),
    PLAYER("Video player"),
    AUDIO("Audio player"),
    PDF("PDF viewer"),
    TERMINAL("Terminal"),
    DELETING("Deleting"),
    PROCEDURES("Stored procedures"),
    TRANSFER("Export and import"),
    LOGS("Debug log"),
    ADVANCED("Advanced"),
    ABOUT("Reset and about"),
}

private fun summaryOf(page: SettingsPage, state: BrowserState, recordingLog: Boolean): String = when (page) {
    SettingsPage.ACCESS -> if (state.fullAccess) "Luna can reach all shared storage"
    else "Locations you add one at a time"
    SettingsPage.START -> if (state.preferences.startPath.isNotBlank()) "A folder of your choosing"
    else startLabel(state.preferences.startScreen)
    SettingsPage.APPEARANCE -> "Theme, colour and how big everything is"
    SettingsPage.HOME, SettingsPage.SIDEBAR -> ""
    SettingsPage.FILES -> "Layout and sorting, what opens what, and folders that keep their own"
    SettingsPage.VAULTS -> "Remembered vaults, lock timeout and thumbnails"
    SettingsPage.CREDENTIALS -> "Network credentials and saved vault logins"
    SettingsPage.OPEN_WITH -> when (val kinds = state.preferences.openWithLuna.size) {
        0 -> if (state.preferences.offerSaveFiles || state.preferences.offerSoundPicker) "No viewers" else "Off"
        1 -> "1 kind"
        else -> "$kinds kinds"
    }
    SettingsPage.DOCUMENTS -> when {
        !state.preferences.documentsProvider -> "Off"
        state.preferences.servedFolders.size == 1 -> "One folder"
        else -> "${state.preferences.servedFolders.size} folders"
    }
    SettingsPage.NETWORK -> NetworkKind.entries.joinToString("  ·  ") { "${it.title}: ${it.summary(state).lowercase()}" }
    SettingsPage.PLAYER -> "Gestures and subtitle appearance"
    SettingsPage.AUDIO -> if (state.preferences.audioBackground) "Background play" else "Off"
    SettingsPage.PDF -> ""
    SettingsPage.TERMINAL -> ""
    SettingsPage.DELETING -> if (state.recycleBin) "Deleting moves to the recycle bin"
    else "Deleting removes for good"
    SettingsPage.PROCEDURES -> ""
    SettingsPage.TRANSFER -> "Settings to a file, and back"
    SettingsPage.LOGS -> if (recordingLog) "Recording" else "Off"
    SettingsPage.ADVANCED, SettingsPage.ABOUT -> ""
}

private class ProcedureSettingsBack { var action: (() -> Unit)? = null }
