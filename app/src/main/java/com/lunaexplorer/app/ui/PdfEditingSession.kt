package com.lunaexplorer.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lunaexplorer.app.storage.PdfEditPasswordRequired
import com.lunaexplorer.app.storage.PdfEditSource
import com.lunaexplorer.app.storage.PdfOcr
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfEditReader
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfOcrTarget
import com.lunaexplorer.core.Entry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private data class OpenPdfEditor(val file: WorkerPdfEditReader, val source: PdfEditSource, val password: String?)

@Composable
internal fun PdfEditingSession(entry: Entry, initialPage: Int, viewModel: BrowserViewModel, onClose: (reload: Boolean) -> Unit) {
    val close by rememberUpdatedState(onClose)
    val context = LocalContext.current.applicationContext
    val passwords = remember(entry.ref) { Channel<String>(Channel.CONFLATED) }
    var opened by remember(entry.ref) { mutableStateOf<OpenPdfEditor?>(null) }
    var passwordPrompt by remember(entry.ref) { mutableStateOf<PdfEditPasswordRequired?>(null) }
    var failure by remember(entry.ref) { mutableStateOf<String?>(null) }

    LaunchedEffect(entry.ref) {
        try {
            viewModel.files.withPdfEditingSource(entry) { source ->
                var password: String? = null
                var owned: WorkerPdfEditReader? = null
                try {
                    while (owned == null) {
                        try {
                            withContext(Dispatchers.IO) {
                                owned = WorkerPdfEditReader.open(context, source.openDescriptor(), password)
                            }
                        } catch (needed: PdfEditPasswordRequired) {
                            ensureActive()
                            passwordPrompt = needed
                            password = passwords.receive()
                            passwordPrompt = null
                        }
                    }
                    opened = OpenPdfEditor(requireNotNull(owned), source, password)
                    viewModel.awaitViewerClose(entry.ref)
                    close(false)
                } finally {
                    opened = null
                    withContext(NonCancellable + Dispatchers.IO) { owned?.close() }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ensureActive()
            failure = error.message ?: "This PDF could not be opened for editing."
        } catch (_: LinkageError) {
            failure = "The PDF editing engine could not start."
        } catch (_: OutOfMemoryError) {
            failure = "This PDF is too large to edit."
        }
    }

    val editor = opened
    if (editor != null) {
        PdfEditor(editor.source.entry, editor.file, initialPage, viewModel,
            editor.source.revision.takeIf { editor.source.replacementFolder != null },
            onSaveCopy = { plan, destination, name, confirmed ->
                viewModel.files.saveEditedPdf(editor.source, editor.file, destination, name, plan, confirmed)
            }, onReplace = { plan ->
                val folder = requireNotNull(editor.source.replacementFolder)
                viewModel.files.saveEditedPdf(editor.source, editor.file, folder, editor.source.entry.name, plan,
                    replaceOriginal = true)
            }, onMakeSearchable = { destination, name, confirmed, expected, progress ->
                viewModel.files.queueGeneratedPdf(editor.source.entry, destination, name, confirmed, expected) { output, cancel ->
                    WorkerPdfOcrTarget.open(context, editor.source.openDescriptor(), editor.password).use { target ->
                        PdfOcr(context).use { ocr ->
                            ocr.writeSearchablePdf(target, editor.file, output, cancel, progress)
                        }
                    }
                }
            }, onClose = onClose)
        return
    }

    BackHandler { close(false) }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        ViewerBar("Edit PDF", { close(false) }, subtitle = entry.name)
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
            val prompt = passwordPrompt
            when {
                failure != null -> Text(failure.orEmpty(), color = MaterialTheme.colorScheme.error)
                prompt != null -> PdfPasswordField(prompt.incorrect) { passwords.trySend(it) }
                else -> CircularProgressIndicator()
            }
        }
    }
}

@Composable
private fun PdfPasswordField(incorrect: Boolean, onOpen: (String) -> Unit) {
    var value by remember { mutableStateOf("") }
    Column(Modifier.widthIn(max = 400.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(value, { value = it }, Modifier.fillMaxWidth(), label = { Text("PDF password") },
            isError = incorrect, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            supportingText = if (incorrect) ({ Text("Incorrect password") }) else null)
        Button(onClick = { onOpen(value); value = "" }, enabled = value.isNotEmpty(), modifier = Modifier.align(Alignment.End)) {
            Text("Open")
        }
    }
}
