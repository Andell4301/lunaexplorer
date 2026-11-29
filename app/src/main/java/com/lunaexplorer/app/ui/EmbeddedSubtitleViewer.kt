package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.playback.PlaybackSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

@Composable
internal fun EmbeddedSubtitleViewer(
    source: PlaybackSource,
    track: MediaTrack,
    onExport: ((text: String, metadata: Boolean) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var metadata by remember(source, track) { mutableStateOf(false) }
    val progress = remember(source, track) { MutableStateFlow<Float?>(null) }
    val fraction by progress.collectAsState()
    val transcript = remember(source, track) { mutableStateOf<EmbeddedSubtitleDocument?>(null) }
    val loaded = remember(source, track) {
        scope.async(start = CoroutineStart.LAZY) {
            try {
                val text = readEmbeddedSubtitleDocument(source, requireNotNull(track.readableSubtitle)) { progress.value = it }
                ensureActive()
                transcript.value = text
                Result.success(Unit)
            } catch (error: Exception) {
                ensureActive()
                Result.failure(error)
            }
        }
    }
    DisposableEffect(loaded) { onDispose { loaded.cancel(); transcript.value = null } }
    val session = remember(loaded, metadata) {
        val showMetadata = metadata
        TextEditorSession.forText(track to metadata, track.label, scope, "This subtitle track could not be read",
            language = CodeLanguage.PLAIN_TEXT) {
            loaded.await().getOrThrow()
            val document = checkNotNull(transcript.value)
            if (showMetadata) document.metadata else document.text
        }
    }
    DisposableEffect(session) { onDispose { session.close() } }
    val unlocked = LocalUnlockedVaults.current
    LaunchedEffect(source, unlocked, session) {
        if (source.vaultId != null && unlocked != null) {
            unlocked.first { source.vaultId !in it }
            loaded.cancel()
            transcript.value = null
            session.close()
        }
    }
    TextEditorScreen(session, code = false, onDismiss, onScheme = {}, copySubject = "subtitle text", vaultId = source.vaultId, controls = {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            FilterChip(selected = metadata, onClick = { metadata = !metadata }, label = { Text("Metadata") })
            val document = session.document
            if (onExport != null && document != null) {
                TextButton(onClick = { onExport(document.text, metadata) }) { Text("Save as…") }
            }
            if (session.document == null && session.failure == null) fraction?.let { Text("${(it * 100).roundToInt()}%") }
        }
        if (session.document == null && session.failure == null) fraction?.let {
            LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth())
        }
    })
}
