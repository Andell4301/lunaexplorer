@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunaexplorer.app.ui

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lunaexplorer.app.storage.PreparedMetadataShare
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.PhotoMetadataChanges
import com.lunaexplorer.core.PhotoMetadataDocument
import com.lunaexplorer.core.PhotoMetadataField
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.IOException

private enum class MetadataErase(val label: String) {
    ALL("All personal metadata"), LOCATION("Location"), EXIF("EXIF"), XMP("XMP"),
    IPTC("IPTC"), COMMENTS("Comments"), PROFILE("Color profile")
}

private const val METADATA_FIELD_LENGTH = 8_192

private class PhotoMetadataSession(val document: PhotoMetadataDocument, val verify: suspend () -> Unit)

@Composable
internal fun MediaMetadataDialog(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val format = metadataFormat(entry) ?: return
    val vault = entry.ref.provider.takeIf { entry.ref.isVaultEntry }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = vault != null && vault !in unlocked
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return
    val settings by viewModel.state.collectAsState()
    if (format.photo == null) {
        SaveToFolderDialog(viewModel, metadataCopyName(entry, format.extension, clean = true),
            settings.preferences.showHidden, settings.session.skipVaultTransferWarning,
            onDismiss = onDismiss, failureMessage = "Video metadata could not be cleared", sourceVault = vault,
            originalName = "Removes container tags. Audio and video streams may contain embedded metadata.") { folder, name, confirmed ->
            try {
                viewModel.files.saveCleanMedia(entry, folder, name, confirmed)
            } catch (_: OutOfMemoryError) {
                coroutineContext.ensureActive()
                throw IOException("This video is too large to prepare")
            }
        }
        return
    }

    val screenshots = LocalVaultScreenshots.current
    ProtectDialogOverview(vault != null && screenshots.block)
    var loaded by remember(entry.ref) { mutableStateOf<PhotoMetadataSession?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }
    var clearTab by remember(entry.ref) { mutableStateOf(false) }
    var erase by remember(entry.ref) { mutableStateOf(emptySet<MetadataErase>()) }
    val fields = remember(entry.ref) { mutableStateMapOf<PhotoMetadataField, String>() }
    var saving by remember(entry.ref) { mutableStateOf<PhotoMetadataChanges?>(null) }
    LaunchedEffect(entry.ref) {
        try {
            viewModel.files.withPhotoMetadata(entry) { document, verify ->
                loaded = PhotoMetadataSession(document, verify)
                awaitCancellation()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Metadata could not be read"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "This file is too large to open"
        }
    }
    val session = loaded
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = screenshots.dialog(vault)), content = vaultDialogContent(vault != null) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                ViewerBar("Edit metadata", onDismiss, subtitle = entry.name) {
                    ToolIcon(Icons.Outlined.Save, "Save a copy", enabled = session != null && (fields.isNotEmpty() || erase.isNotEmpty())) {
                        saving = PhotoMetadataChanges(fields.toMap(), clearAll = MetadataErase.ALL in erase,
                            clearLocation = MetadataErase.LOCATION in erase, clearExif = MetadataErase.EXIF in erase,
                            clearXmp = MetadataErase.XMP in erase, clearIptc = MetadataErase.IPTC in erase,
                            clearComments = MetadataErase.COMMENTS in erase, clearColorProfile = MetadataErase.PROFILE in erase)
                    }
                }
                if (session == null) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (failure == null) CircularProgressIndicator() else Text(requireNotNull(failure), Modifier.padding(20.dp))
                    }
                } else {
                    PrimaryTabRow(if (clearTab) 1 else 0) {
                        Tab(!clearTab, onClick = { clearTab = false }, text = { Text("Fields") })
                        Tab(clearTab, onClick = { clearTab = true }, text = { Text("Clear") })
                    }
                    val original = session.document.values
                    if (clearTab) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                            items(MetadataErase.entries) { option ->
                                val covered = MetadataErase.ALL in erase && option != MetadataErase.ALL && option != MetadataErase.PROFILE
                                val checked = covered || option in erase
                                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                    .toggleable(checked, enabled = !covered, role = Role.Checkbox) {
                                        erase = if (it) erase + option else erase - option
                                    }, verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(option.label)
                                        if (option == MetadataErase.PROFILE) Text("May change colors",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                    Checkbox(checked, onCheckedChange = null, enabled = !covered)
                                }
                            }
                        }
                    } else {
                        val order = remember(session) { PhotoMetadataField.entries.sortedBy { original[it].isNullOrEmpty() } }
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(order, key = { it.name }) { field ->
                                val initial = original[field].orEmpty()
                                val oversized = initial.length > METADATA_FIELD_LENGTH
                                val untouched = oversized && field !in fields
                                Column {
                                    OutlinedTextField(fields[field] ?: initial.takeUnless { oversized }.orEmpty(), onValueChange = { value ->
                                        if (value.length <= METADATA_FIELD_LENGTH) {
                                            if (value == initial) fields.remove(field) else fields[field] = value
                                        }
                                    }, modifier = Modifier.fillMaxWidth(), label = { Text(field.label) }, maxLines = 3,
                                        supportingText = if (untouched) ({ Text("Large value") }) else null)
                                    if (untouched) TextButton(onClick = { fields[field] = "" }) { Text("Clear value") }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.union(WindowInsets.navigationBars)))
            }
        }
        val plan = saving
        if (plan != null && session != null) {
            SaveToFolderDialog(viewModel, metadataCopyName(entry, format.extension, plan.clearAll && plan.fields.isEmpty()),
                settings.preferences.showHidden, settings.session.skipVaultTransferWarning, onDismiss = { saving = null },
                failureMessage = "Metadata could not be saved", sourceVault = vault) { folder, name, confirmed ->
                try {
                    viewModel.files.saveEditedPhoto(entry, folder, name, format.mimeType, confirmed) { output, cancel ->
                        session.verify()
                        session.document.write(output, plan, cancel)
                        session.verify()
                    }
                } catch (_: OutOfMemoryError) {
                    coroutineContext.ensureActive()
                    throw IOException("This photo is too large to prepare")
                }
            }
        }
    })
}

@Composable
internal fun ShareWithoutMetadataDialog(entries: List<Entry>, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val browser by viewModel.state.collectAsState()
    val vaultIds = remember(entries) { entries.filter { it.ref.isVaultEntry }.map { it.ref.provider }.toSet() }
    val hasVideo = remember(entries) { entries.any { metadataFormat(it)?.let { format -> format.photo == null } == true } }
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = !unlocked.containsAll(vaultIds)
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return
    val askVault = vaultIds.isNotEmpty() && !browser.session.skipVaultShareWarning
    var preparing by remember(entries) { mutableStateOf(!hasVideo && !askVault) }
    var failure by remember(entries) { mutableStateOf<String?>(null) }
    LaunchedEffect(preparing) {
        if (!preparing) return@LaunchedEffect
        var prepared: PreparedMetadataShare? = null
        try {
            val next = viewModel.files.prepareMetadataShare(entries)
            prepared = next
            ensureActive()
            check(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) { "Return to Luna to share" }
            check(viewModel.unlockedFileVaults.value.containsAll(vaultIds)) { "Vault locked" }
            context.startActivity(next.intent)
            prepared = null
            dismiss()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ActivityNotFoundException) {
            ensureActive()
            failure = "No installed app can share this file type"
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "Could not prepare a clean share"
        } catch (_: OutOfMemoryError) {
            ensureActive()
            failure = "The selected files are too large to clean"
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { prepared?.discard?.invoke() }
        }
    }
    val screenshots = LocalVaultScreenshots.current
    val privateContent = vaultIds.isNotEmpty()
    ProtectDialogOverview(privateContent && screenshots.block)
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Share without metadata") },
        properties = DialogProperties(securePolicy = screenshots.dialog(vaultIds.firstOrNull())),
        text = vaultDialogContent(privateContent) {
            when {
                failure != null -> Text(requireNotNull(failure), color = MaterialTheme.colorScheme.error)
                preparing -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasVideo) Text("Removes container tags. Audio and video streams may contain embedded metadata.")
                    if (askVault) Text("Selected apps will receive decrypted copies.")
                }
            }
        }, confirmButton = {
            if (failure != null) TextButton(onClick = onDismiss) { Text("Close") }
            else if (!preparing) TextButton(onClick = { preparing = true }) { Text("Continue") }
        }, dismissButton = {
            if (failure == null) TextButton(onClick = onDismiss) { Text("Cancel") }
        })
}

private fun metadataCopyName(entry: Entry, extension: String, clean: Boolean): String {
    val suffix = if (clean) "clean" else "metadata"
    return "${entry.name.substringBeforeLast('.', entry.name)}-$suffix.$extension"
}
