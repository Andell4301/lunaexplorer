package com.lunaexplorer.app.storage

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.PathAddressable
import com.lunaexplorer.core.ProviderRegistry
import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.isVaultEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

interface ContentAddressable {
    fun contentUri(ref: NodeRef): Uri?
}

internal data class ShareStream(val entry: Entry, val uri: Uri)

internal fun fileShareChooser(files: List<ShareStream>): Intent {
    val first = files.first()
    val single = files.size == 1
    val types = files.map { it.entry.mimeType }.distinct()
    val family = types.first().substringBefore('/')
    val mime = when {
        types.size == 1 -> types.first()
        types.all { it.startsWith("$family/") } -> "$family/*"
        else -> "*/*"
    }
    val label = when {
        !single -> "${files.size} files"
        first.entry.ref.isVaultEntry -> "Vault file"
        else -> first.entry.name
    }
    val intent = Intent(if (single) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
        type = mime
        if (single) putExtra(Intent.EXTRA_STREAM, first.uri)
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, files.mapTo(ArrayList(files.size)) { it.uri })
        clipData = ClipData(label, types.toTypedArray(), ClipData.Item(first.uri)).apply {
            for (i in 1 until files.size) addItem(ClipData.Item(files[i].uri))
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val title = if (single && first.entry.ref.isVaultEntry) "Share vault file" else "Share $label"
    return Intent.createChooser(intent, title)
}

fun storageUriOrNull(context: Context, registry: ProviderRegistry, ref: NodeRef): Uri? {
    if (ref.isVaultEntry) return null
    val provider = registry.provider(ref)
    (provider as? PathAddressable)?.pathOf(ref)?.let { path ->
        return FileProvider.getUriForFile(context, "${context.packageName}.files", File(path))
    }
    return (provider as? ContentAddressable)?.contentUri(ref) ?: StreamProvider.uriFor(context, ref)
}

/** The caller must add FLAG_GRANT_READ_URI_PERMISSION and ClipData to its send/view intent. */
suspend fun storageUri(context: Context, registry: ProviderRegistry, ref: NodeRef): Uri = withContext(Dispatchers.IO) {
    if (ref.isVaultEntry) throw StorageException(StorageError.UNSUPPORTED, "Use Share inside the vault")
    storageUriOrNull(context, registry, ref)
        ?: throw StorageException(StorageError.UNSUPPORTED, "This provider does not yet support Android sharing")
}
