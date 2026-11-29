package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.DocumentResourceResult
import com.lunaexplorer.app.storage.ReadingDocument
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class DocumentExternalContent(
    private val book: ReadingDocument,
    private val fetch: suspend (String, Set<String>) -> DocumentResourceResult,
) {
    private val allowed = mutableSetOf<String>()
    private val skipped = mutableSetOf<String>()
    private val redirects = mutableMapOf<String, String>()
    private val failed = mutableMapOf<String, String>()
    private var outstanding = emptyList<String>()

    var choices by mutableStateOf(emptyList<String>())
        private set
    var canReview by mutableStateOf(false)
        private set
    var downloading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var request by mutableIntStateOf(0)
        private set
    var revision by mutableIntStateOf(0)
        private set

    private fun destination(url: String) = redirects[url] ?: url

    fun review() {
        if (outstanding.isEmpty()) request++ else choices = outstanding.map(::destination).distinct()
    }

    fun decide(selected: Set<String>) {
        val approved = selected.intersect(choices.toSet())
        val declined = choices - approved
        skipped.addAll(declined)
        skipped.removeAll(approved)
        allowed.removeAll(declined)
        allowed.addAll(approved)
        failed.keys.removeAll { destination(it) in approved }
        choices = emptyList()
        if (approved.isNotEmpty()) request++
    }

    suspend fun read(section: Int) {
        choices = emptyList()
        canReview = false
        error = null
        outstanding = emptyList()
        val attempted = mutableSetOf<String>()
        try {
            while (true) {
                val remaining = withContext(Dispatchers.IO) {
                    val context = currentCoroutineContext()
                    book.externalResources(section) { context.ensureActive() }.toList()
                }
                val approved = allowed.toSet()
                val ready = remaining.filter { destination(it) in approved && it !in failed && attempted.add(it) }
                if (ready.isEmpty()) {
                    outstanding = remaining
                    canReview = remaining.isNotEmpty()
                    choices = remaining.filter { it !in failed }.map(::destination).distinct()
                        .filter { it !in skipped && it !in approved }
                    val errors = remaining.mapNotNull(failed::get).distinct()
                    if (errors.isNotEmpty()) error = errors.singleOrNull() ?: "Some external content could not be loaded."
                    return
                }
                downloading = true
                var changed = false
                try {
                    for (url in ready) {
                        currentCoroutineContext().ensureActive()
                        try {
                            when (val response = fetch(url, approved)) {
                                is DocumentResourceResult.NeedsApproval -> {
                                    check(response.url !in approved)
                                    redirects[url] = response.url
                                }
                                is DocumentResourceResult.Downloaded -> {
                                    withContext(Dispatchers.IO) {
                                        val context = currentCoroutineContext()
                                        book.addExternalResource(url, response.bytes, response.finalUrl) { context.ensureActive() }
                                        changed = true
                                    }
                                }
                            }
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            currentCoroutineContext().ensureActive()
                            failed[url] = (failure as? IOException)?.message ?: "External content could not be loaded."
                        }
                    }
                } finally {
                    if (changed) revision++
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            currentCoroutineContext().ensureActive()
            error = "External content could not be read."
            canReview = true
        } finally {
            downloading = false
        }
    }
}

@Composable
internal fun DocumentResourcePrompt(content: DocumentExternalContent) {
    val choices = content.choices
    if (choices.isEmpty()) return
    var selected by remember(choices) { mutableStateOf(choices.toSet()) }
    AlertDialog(
        onDismissRequest = { content.decide(emptySet()) },
        title = { Text("Load external content?") },
        text = {
            FastLazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                items(choices, key = { it }) { url ->
                    val checked = url in selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                        selected = if (it) selected + url else selected - url
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, onCheckedChange = null)
                        Text(url, Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { content.decide(selected) }, enabled = selected.isNotEmpty()) { Text("Load selected") } },
        dismissButton = { TextButton(onClick = { content.decide(emptySet()) }) { Text("Keep offline") } },
    )
}
