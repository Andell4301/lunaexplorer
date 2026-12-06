package com.lunaexplorer.app.storage

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.IntentCompat

object ViewerAdvertising {
    /** [key] is what `Preferences.openWithLuna` stores; [alias] is the manifest alias name. */
    class Kind(val key: String, val label: String, internal val alias: String)

    val kinds: List<Kind> = listOf(
        Kind("images", "Images", "ImagesAlias"),
        Kind("media", "Audio and video", "MediaAlias"),
        Kind("text", "Text and code", "TextAlias"),
        Kind("documents", "Documents", "DocumentsAlias"),
        Kind("archives", "Archives", "ArchivesAlias"),
        Kind("databases", "Databases", "DatabasesAlias"),
    )

    val allKeys: Set<String> = kinds.mapTo(LinkedHashSet()) { it.key }
    private const val SAVE_ALIAS = "com.lunaexplorer.app.open.SaveAlias"
    private const val SOUNDS_ALIAS = "com.lunaexplorer.app.open.SoundsAlias"

    // Alias class names use the manifest namespace, not the applicationId.
    fun componentFor(context: Context, kind: Kind): ComponentName =
        ComponentName(context.packageName, "com.lunaexplorer.app.open.${kind.alias}")

    fun apply(context: Context, enabled: Set<String>, saveFiles: Boolean, pickSounds: Boolean) {
        val packageManager = context.packageManager
        fun advertise(component: ComponentName, show: Boolean) {
            val wanted = if (show) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            // setComponentEnabledSetting broadcasts a package change, so skip no-op calls.
            if (packageManager.getComponentEnabledSetting(component) == wanted) return
            packageManager.setComponentEnabledSetting(component, wanted, PackageManager.DONT_KILL_APP)
        }
        for (kind in kinds) advertise(componentFor(context, kind), kind.key in enabled)
        advertise(ComponentName(context.packageName, SAVE_ALIAS), saveFiles)
        advertise(ComponentName(context.packageName, SOUNDS_ALIAS), pickSounds)
    }

    internal sealed interface FileRequest
    internal data class ViewRequest(val uri: Uri, val type: String?, val save: Boolean = false) : FileRequest
    internal data class ShareRequest(val uris: List<Uri>, val type: String?) : FileRequest

    internal fun fileRequestFrom(intent: Intent): FileRequest? = when (intent.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> shareRequestFrom(intent)
        else -> viewRequestFrom(intent)
    }

    internal fun viewRequestFrom(intent: Intent?): ViewRequest? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return null
        if (uri.scheme != "content" && uri.scheme != "file") return null
        return ViewRequest(uri, intent.type, save = intent.component?.className == SAVE_ALIAS)
    }

    private fun shareRequestFrom(intent: Intent): ShareRequest {
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
        val extras = try {
            if (multiple) IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                .orEmpty().filterIsInstance<Uri>()
            else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        } catch (_: RuntimeException) {
            emptyList()
        }
        val uris = extras.ifEmpty {
            intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()
        }
        return ShareRequest(if (multiple) uris.distinct() else uris.take(1), intent.type)
    }
}
