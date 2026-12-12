package com.lunaexplorer.app

import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import com.lunaexplorer.app.storage.SafStorageProvider
import com.lunaexplorer.app.storage.ShareStream
import com.lunaexplorer.core.ArchiveProvider
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.NodeRef
import com.lunaexplorer.core.ProviderRegistry

class FilePickerActivity : MainActivity()

internal class FilePickerRequest private constructor(
    private val types: List<String>,
    val allowMultiple: Boolean,
    private val localOnly: Boolean,
) {
    fun accepts(entry: Entry, providers: ProviderRegistry): Boolean {
        if (entry.directory || Capability.READ !in entry.capabilities || !allowsLocation(entry.ref, providers)) return false
        val mime = entry.mimeType.substringBefore(';').trim().lowercase()
        return types.any { it == "*/*" || it == mime || it == "${mime.substringBefore('/')}/*" }
    }

    fun allowsLocation(ref: NodeRef, providers: ProviderRegistry): Boolean {
        if (!localOnly) return true
        val provider = providers.all.firstOrNull { it.id == ref.provider } ?: return false
        if (Feature.NETWORK in provider.features) return false
        return when (provider) {
            is ArchiveProvider -> provider.sourceOf(ref)?.let { allowsLocation(it, providers) } == true
            // An arbitrary document provider can fetch its content when the caller opens it.
            is SafStorageProvider -> provider.contentUri(ref).authority in localDocumentAuthorities
            else -> true
        }
    }

    companion object {
        private val localDocumentAuthorities = setOf("com.android.externalstorage.documents", "com.android.providers.media.documents")

        fun from(intent: Intent): FilePickerRequest? {
            if (intent.action != Intent.ACTION_GET_CONTENT) return null
            val requested = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty().filterNotNull()
                .ifEmpty { listOf(intent.type ?: "*/*") }
            val types = requested.map { it.substringBefore(';').trim().lowercase() }
            return FilePickerRequest(types, intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false),
                intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        }
    }
}

internal fun filePickerResult(files: List<ShareStream>): Intent {
    val first = files.first()
    require(files.all { it.uri.scheme == ContentResolver.SCHEME_CONTENT }) { "A selected file cannot be opened by other apps" }
    return Intent().apply {
        if (files.size == 1) setDataAndType(first.uri, first.entry.mimeType)
        clipData = ClipData("Selected files", files.map { it.entry.mimeType }.distinct().toTypedArray(), ClipData.Item(first.uri)).apply {
            for (file in files.drop(1)) addItem(ClipData.Item(file.uri))
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
