package com.lunaexplorer.app.ui

import android.annotation.SuppressLint
import android.os.Build
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextClassifier
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.nativeClipboardManager
import kotlinx.coroutines.flow.StateFlow

private val LocalPrivateSelection = staticCompositionLocalOf { false }
private val classifiers = mutableMapOf<TextClassificationManager, Int>()

// Compose checks AndroidClipboard for menu availability even when the clip itself belongs to the app.
@SuppressLint("VisibleForTests")
internal class VaultTextClipboard(
    val system: Clipboard,
    private val unlocked: StateFlow<Set<String>>?,
    private val sessions: Set<String>?,
) : AndroidClipboard {
    override val clipboardManager get() = system.nativeClipboardManager
    private var entry: ClipEntry? = null
    private var closed = false

    private fun usable() = !closed && sessions == unlocked?.value

    override suspend fun getClipEntry(): ClipEntry? = if (usable()) entry ?: system.getClipEntry() else null
    override suspend fun setClipEntry(clipEntry: ClipEntry?) { if (usable()) entry = clipEntry }

    fun close() {
        closed = true
        entry = null
    }
}

@Composable
internal fun VaultTextSelection(content: @Composable () -> Unit) {
    val current = LocalClipboard.current
    val system = (current as? VaultTextClipboard)?.system ?: current
    val unlocked = LocalUnlockedVaults.current
    val sessions = unlocked?.collectAsState()?.value
    val clipboard = remember(system, unlocked, sessions) { VaultTextClipboard(system, unlocked, sessions) }
    DisposableEffect(clipboard) { onDispose(clipboard::close) }
    if (Build.VERSION.SDK_INT >= 28) {
        val manager = LocalContext.current.getSystemService(TextClassificationManager::class.java)
        DisposableEffect(manager) {
            val users = classifiers[manager] ?: 0
            if (users == 0) manager.setTextClassifier(TextClassifier.NO_OP)
            classifiers[manager] = users + 1
            onDispose {
                val remaining = classifiers.getValue(manager) - 1
                if (remaining == 0) {
                    classifiers.remove(manager)
                    manager.setTextClassifier(null)
                } else classifiers[manager] = remaining
            }
        }
    }
    CompositionLocalProvider(LocalClipboard provides clipboard, LocalPrivateSelection provides true) {
        Box(Modifier.filterTextContextMenuComponents {
            it.key == TextContextMenuKeys.CopyKey || it.key == TextContextMenuKeys.CutKey ||
                it.key == TextContextMenuKeys.PasteKey || it.key == TextContextMenuKeys.SelectAllKey
        }, propagateMinConstraints = true) { content() }
    }
}

internal fun vaultDialogContent(privateContent: Boolean? = null, content: @Composable () -> Unit): @Composable () -> Unit = {
    PrivateVaultContent(privateContent ?: LocalPrivateSelection.current, content)
}
