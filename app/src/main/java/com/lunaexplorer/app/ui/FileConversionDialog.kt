package com.lunaexplorer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.lunaexplorer.app.storage.EncodedAudioFormat
import com.lunaexplorer.app.storage.encodedAudioChoices
import com.lunaexplorer.core.AudioConversionFormat
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.SubtitleConversionFormat
import com.lunaexplorer.core.TableConversionFormat

internal fun canConvertFile(entry: Entry): Boolean =
    canConvertImage(entry) || TableConversionFormat.forEntry(entry) != null ||
        AudioConversionFormat.forEntry(entry) != null || encodedAudioChoices(entry).isNotEmpty() ||
        SubtitleConversionFormat.forEntry(entry) != null

@Composable
internal fun FileConversionDialog(entry: Entry, reduce: Boolean, viewModel: BrowserViewModel, onDismiss: () -> Unit) {
    if (canConvertImage(entry)) {
        ImageConversionDialog(entry, reduce, viewModel, onDismiss)
        return
    }
    if (reduce) return
    val table = TableConversionFormat.forEntry(entry)
    val audio = AudioConversionFormat.forEntry(entry)
    val subtitle = SubtitleConversionFormat.forEntry(entry)
    val options = remember(entry, viewModel) {
        val encoded = encodedAudioChoices(entry).filterNot { audio != null && it == EncodedAudioFormat.WAV }.map { output ->
            FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                viewModel.files.saveEncodedAudio(entry, output, folder, name, confirmed)
            }
        }
        when {
            table != null -> (TableConversionFormat.entries - table).map { output ->
                FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                    viewModel.files.saveTableConversion(entry, table, output, folder, name, confirmed)
                }
            }
            audio != null -> (AudioConversionFormat.entries - audio).map { output ->
                FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                    viewModel.files.saveAudioConversion(entry, audio, output, folder, name, confirmed)
                }
            } + encoded
            subtitle != null -> (SubtitleConversionFormat.entries - subtitle).map { output ->
                FileConversionChoice(output.label, output.extension) { folder, name, confirmed ->
                    viewModel.files.saveSubtitleConversion(entry, subtitle, output, folder, name, confirmed)
                }
            }
            else -> encoded
        }
    }
    if (options.isNotEmpty()) {
        val note = when {
            table == TableConversionFormat.JSON -> "JSON must be an array of string arrays."
            else -> null
        }
        FileConversionChoices(entry, options, note, viewModel, onDismiss)
    }
}
