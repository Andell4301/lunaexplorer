package com.lunaexplorer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

internal class PdfFindResults(hasQuery: Boolean) {
    private val matches = mutableStateListOf<PdfFindMatch>()
    private val byPage = mutableStateMapOf<Int, List<PdfFindMatch>>()
    private var index by mutableIntStateOf(0)
    private var capped by mutableStateOf(false)
    var searching by mutableStateOf(hasQuery)
    var failed by mutableStateOf(false)
    val current: PdfFindMatch? get() = matches.getOrNull(index)

    fun page(index: Int): List<PdfFindMatch> = byPage[index].orEmpty()

    fun addPage(index: Int, found: List<PdfFindMatch>): Boolean {
        if (found.isEmpty()) return true
        val kept = found.take(MAX_FIND_MATCHES - matches.size)
        byPage[index] = kept
        matches.addAll(kept)
        capped = matches.size == MAX_FIND_MATCHES
        return !capped
    }

    fun canStep(delta: Int): Boolean = matches.isNotEmpty() && (!searching || index + delta in matches.indices)

    fun step(delta: Int): PdfFindMatch? {
        if (!canStep(delta)) return null
        index = (index + delta).mod(matches.size)
        return current
    }

    fun status(hasQuery: Boolean): String = when {
        matches.isNotEmpty() -> "${index + 1} of ${matches.size}${if (searching || capped) "+" else ""}"
        searching -> "Searching…"
        hasQuery && !failed -> "No matches"
        else -> ""
    }
}

@Composable
internal fun PdfFindBar(
    query: String,
    onQuery: (String) -> Unit,
    results: PdfFindResults,
    onReveal: (PdfFindMatch) -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun reveal(match: PdfFindMatch?) {
        keyboard?.hide()
        match?.let(onReveal)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(query, onQuery, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { reveal(results.current) }),
                    modifier = Modifier.weight(1f).padding(vertical = 12.dp).focusRequester(focus)
                        .semantics { contentDescription = "Find in PDF" }.testTag("pdfFindField"),
                    decorationBox = { inner ->
                        if (query.isEmpty()) Text("Find in PDF", style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        inner()
                    })
                ToolIcon(Icons.Outlined.KeyboardArrowUp, "Previous match", enabled = results.canStep(-1)) {
                    reveal(results.step(-1))
                }
                ToolIcon(Icons.Outlined.KeyboardArrowDown, "Next match", enabled = results.canStep(1)) {
                    reveal(results.step(1))
                }
                ToolIcon(Icons.Outlined.Close, "Close find", onClick = onClose)
            }
            val status = results.status(query.isNotBlank())
            if (status.isNotEmpty() || results.failed) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("pdfFindStatus"))
                    if (results.failed) Text("Could not search the PDF", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
