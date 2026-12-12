@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunaexplorer.app.ui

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.lunaexplorer.app.storage.metadataFormat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.ExpectedReplacement
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PhotoMetadataChanges
import com.lunaexplorer.core.PhotoMetadataDocument
import com.lunaexplorer.core.PhotoMetadataField
import com.lunaexplorer.core.PhotoMetadataFormat
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import java.io.IOException

internal enum class MetadataErase(val label: String) {
    ALL("All personal metadata"), LOCATION("Location"), EXIF("EXIF"), XMP("XMP"),
    IPTC("IPTC"), COMMENTS("Comments"), PROFILE("Color profile")
}

internal fun Set<MetadataErase>.photoMetadataChanges(fields: Map<PhotoMetadataField, String> = emptyMap()) =
    PhotoMetadataChanges(fields, clearAll = MetadataErase.ALL in this, clearLocation = MetadataErase.LOCATION in this,
        clearExif = MetadataErase.EXIF in this, clearXmp = MetadataErase.XMP in this, clearIptc = MetadataErase.IPTC in this,
        clearComments = MetadataErase.COMMENTS in this, clearColorProfile = MetadataErase.PROFILE in this)

@Composable
internal fun MetadataEraseOptionRow(option: MetadataErase, erase: Set<MetadataErase>, onToggle: (Boolean) -> Unit) {
    val covered = MetadataErase.ALL in erase && option != MetadataErase.ALL && option != MetadataErase.PROFILE
    val checked = covered || option in erase
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .toggleable(checked, enabled = !covered, role = Role.Checkbox, onValueChange = onToggle),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(option.label)
            if (option == MetadataErase.PROFILE) Text("May change colors", style = MaterialTheme.typography.bodySmall)
        }
        Checkbox(checked, onCheckedChange = null, enabled = !covered)
    }
}

private const val METADATA_FIELD_LENGTH = 8_192

private class PhotoMetadataSession(
    val original: Entry,
    val document: PhotoMetadataDocument,
    val verify: suspend () -> Unit,
    val revision: suspend () -> ExpectedReplacement,
)

@Composable
internal fun MediaMetadataDialog(entry: Entry, viewModel: BrowserViewModel, onDismiss: () -> Unit) =
    MediaMetadataDialog(listOf(entry), viewModel, onDismiss)

@Composable
internal fun MediaMetadataDialog(entries: List<Entry>, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    if (entries.isEmpty()) return
    val entry = entries.singleOrNull()
    val format = entry?.let { metadataFormat(it) ?: return }
    val batchFormats = if (entry == null) entries.map { PhotoMetadataFormat.forEntry(it) ?: return } else emptyList()
    val refs = entries.map { it.ref }
    val vaultIds = remember(refs) { refs.filter { it.isVaultEntry }.mapTo(mutableSetOf()) { it.provider } }
    val vault = vaultIds.singleOrNull()
    val unlocked by viewModel.unlockedFileVaults.collectAsState()
    val locked = !unlocked.containsAll(vaultIds)
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(locked) { if (locked) dismiss() }
    if (locked) return
    val settings by viewModel.state.collectAsState()
    if (entry != null && format != null && format.photo == null) {
        suspend fun save(folder: NodeRef, name: String, confirmed: Boolean, expected: ExpectedReplacement? = null): String =
            try {
                viewModel.files.saveCleanMedia(entry, folder, name, confirmed, expected)
            } catch (_: OutOfMemoryError) {
                coroutineContext.ensureActive()
                throw IOException("This video is too large to prepare")
            }
        SaveToFolderDialog(viewModel, metadataCopyName(entry, format.extension, clean = true),
            settings.preferences.showHidden, settings.session.skipVaultTransferWarning,
            onDismiss = onDismiss, failureMessage = "Video metadata could not be cleared", sourceVault = vault,
            originalName = "Removes container tags. Audio and video streams may contain embedded metadata.",
            sourceRefs = refs, overwrite = DestinationOverwrite(entry) { folder, expected ->
                save(folder, entry.name, confirmed = false, expected = expected)
            }) { folder, name, confirmed ->
            save(folder, name, confirmed)
        }
        return
    }

    val screenshots = LocalVaultScreenshots.current
    val privateContent = vaultIds.isNotEmpty()
    val secure = if (vaultIds.any { screenshots.dialog(it) == SecureFlagPolicy.SecureOn }) {
        SecureFlagPolicy.SecureOn
    } else SecureFlagPolicy.Inherit
    ProtectDialogOverview(privateContent && screenshots.block)
    var loaded by remember(refs) { mutableStateOf<PhotoMetadataSession?>(null) }
    var failure by remember(refs) { mutableStateOf<String?>(null) }
    var clearTab by remember(refs) { mutableStateOf(false) }
    var erase by remember(refs) { mutableStateOf(emptySet<MetadataErase>()) }
    val fields = remember(refs) { mutableStateMapOf<PhotoMetadataField, String>() }
    var saving by remember(refs) { mutableStateOf<PhotoMetadataChanges?>(null) }
    LaunchedEffect(entry?.ref) {
        if (entry == null) return@LaunchedEffect
        try {
            viewModel.files.withPhotoMetadata(entry) { original, document, verify, revision ->
                loaded = PhotoMetadataSession(original, document, verify, revision)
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
    val batch = entry == null
    val ready = batch || session != null
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = secure), content = vaultDialogContent(privateContent) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                ViewerBar("Edit metadata", onDismiss, subtitle = entry?.name ?: "${entries.size} photos") {
                    ToolIcon(Icons.Outlined.Save, if (batch) "Save copies" else "Save a copy",
                        enabled = ready && (fields.isNotEmpty() || erase.isNotEmpty())) {
                        saving = erase.photoMetadataChanges(fields.toMap())
                    }
                }
                if (!ready) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (failure == null) CircularProgressIndicator() else Text(requireNotNull(failure), Modifier.padding(20.dp))
                    }
                } else {
                    PrimaryTabRow(if (clearTab) 1 else 0) {
                        Tab(!clearTab, onClick = { clearTab = false }, text = { Text("Fields") })
                        Tab(clearTab, onClick = { clearTab = true }, text = { Text("Clear") })
                    }
                    val original = session?.document?.values.orEmpty()
                    if (clearTab) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                            items(MetadataErase.entries) { option ->
                                MetadataEraseOptionRow(option, erase) { checked ->
                                    erase = if (checked) erase + option else erase - option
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
                                val clearing = batch && fields[field] == ""
                                Column {
                                    OutlinedTextField(fields[field] ?: initial.takeUnless { oversized }.orEmpty(), onValueChange = { value ->
                                        if (value.length <= METADATA_FIELD_LENGTH) {
                                            if (value == initial) fields.remove(field) else fields[field] = value
                                        }
                                    }, modifier = Modifier.fillMaxWidth(), label = { Text(field.label) }, maxLines = 3,
                                        placeholder = if (batch && !clearing) ({ Text("Unchanged") }) else null,
                                        supportingText = when {
                                            untouched -> ({ Text("Large value") })
                                            clearing -> ({ Text("Clear on save") })
                                            else -> null
                                        })
                                    if (clearing) {
                                        TextButton(onClick = { fields.remove(field) }) { Text("Undo clear") }
                                    } else if (batch || untouched) {
                                        TextButton(onClick = { fields[field] = "" }) { Text("Clear value") }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.union(WindowInsets.navigationBars)))
            }
        }
        val plan = saving
        val clean = plan != null && plan.clearAll && plan.fields.isEmpty()
        if (plan != null && batch) {
            val names = entries.zip(batchFormats) { photo, photoFormat -> metadataCopyName(photo, photoFormat.extension, clean) }
            SaveFilesToFolderDialog(viewModel, names, settings.preferences.showHidden, settings.session.skipVaultTransferWarning,
                onDismiss = { saving = null }, failureMessage = "Metadata could not be saved",
                sourceVaults = vaultIds, sourceRefs = refs) { folder, chosenNames, confirmed ->
                try {
                    viewModel.files.saveEditedPhotos(entries, folder, chosenNames, plan, confirmed)
                } catch (_: OutOfMemoryError) {
                    coroutineContext.ensureActive()
                    throw IOException("The selected photos are too large to prepare")
                }
            }
        } else if (plan != null && entry != null && format != null && session != null) {
            suspend fun save(folder: NodeRef, name: String, confirmed: Boolean, expected: ExpectedReplacement? = null): String =
                try {
                    viewModel.files.saveEditedPhoto(entry, folder, name, format.mimeType, confirmed, expected) { output, cancel ->
                        session.verify()
                        session.document.write(output, plan, cancel)
                        session.verify()
                    }
                } catch (_: OutOfMemoryError) {
                    coroutineContext.ensureActive()
                    throw IOException("This photo is too large to prepare")
                }
            SaveToFolderDialog(viewModel, metadataCopyName(entry, format.extension, clean),
                settings.preferences.showHidden, settings.session.skipVaultTransferWarning, onDismiss = { saving = null },
                failureMessage = "Metadata could not be saved", sourceVault = vault, sourceRefs = refs,
                overwrite = DestinationOverwrite(session.original, session.revision) { folder, expected ->
                    save(folder, session.original.name, confirmed = false, expected = expected)
                }) { folder, name, confirmed ->
                save(folder, name, confirmed)
            }
        }
    })
}

private fun metadataCopyName(entry: Entry, extension: String, clean: Boolean): String {
    val suffix = if (clean) "clean" else "metadata"
    return "${entry.name.substringBeforeLast('.', entry.name)}-$suffix.$extension"
}
