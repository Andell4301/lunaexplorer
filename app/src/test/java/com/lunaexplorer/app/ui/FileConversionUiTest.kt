package com.lunaexplorer.app.ui

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.core.AudioConversionFormat
import com.lunaexplorer.core.convertAudio
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class FileConversionUiTest : RobolectricBrowserUiTest() {
    @Test fun convertsCsvToTsvInTheOriginalFolder() {
        val original = "name,count\r\n\"green, tea\",001\r\n\"green, tea\",001\r\n"
        val source = fixture.directory.resolve("inventory.csv").apply { writeText(original) }
        openConverter(source)
        val dialog = hasAnyAncestor(isDialog())
        awaitText("TSV")
        compose.onNode(hasText("TSV") and dialog).performClick()
        compose.onNode(hasText("Save a copy") and dialog).performClick()
        awaitText("Choose a folder")
        compose.onNode(hasContentDescription("Back") and dialog).performClick()
        awaitText("TSV")
        saveInSourceFolder()

        val output = fixture.directory.resolve("inventory.tsv")
        assertEquals("name\tcount\r\ngreen, tea\t001\r\ngreen, tea\t001\r\n", output.readText())
        assertEquals(original, source.readText())
    }

    @Test fun convertsPcmWavToAiffWithoutChangingTheSamples() {
        val samples = byteArrayOf(0, -128, 0, 0, -1, 127)
        val wave = ByteBuffer.allocate(44 + samples.size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray()).putInt(36 + samples.size)
            .put("WAVEfmt ".encodeToByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".encodeToByteArray()).putInt(samples.size).put(samples).array()
        val source = fixture.directory.resolve("clip.wav").apply { writeBytes(wave) }
        openConverter(source)
        val dialog = hasAnyAncestor(isDialog())
        awaitText("AIFF")
        compose.onNode(hasText("AIFF") and dialog).performClick()
        saveInSourceFolder()

        val output = fixture.directory.resolve("clip.aiff")
        val roundTrip = ByteArrayOutputStream().use { bytes ->
            Files.newByteChannel(output.toPath()).use {
                convertAudio(it, AudioConversionFormat.AIFF, AudioConversionFormat.WAV, bytes)
            }
            bytes.toByteArray()
        }
        assertArrayEquals(samples, roundTrip.takeLast(samples.size).toByteArray())
        assertArrayEquals(wave, source.readBytes())
    }

    @Test fun offersAudioExtractionFromVideo() {
        val source = fixture.directory.resolve("clip.mp4").apply { writeBytes(byteArrayOf()) }
        openConverter(source)
        val dialog = hasAnyAncestor(isDialog())
        for (format in listOf("FLAC", "MP3", "WAV", "M4A")) {
            compose.onNode(hasText(format) and dialog).assertIsDisplayed()
        }
    }

    private fun openConverter(source: File) {
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(source.name)
        compose.onNodeWithContentDescription("Select ${source.name}").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Convert file")
        compose.onNodeWithText("Convert file").performScrollTo().performClick()
    }

    private fun saveInSourceFolder() {
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("Save a copy") and dialog).performClick()
        awaitText("Go to same folder")
        compose.onNodeWithText("Go to same folder").performClick()
        awaitText(fixture.directory.absolutePath)
        val choose = hasText("Choose this folder") and dialog and isEnabled()
        awaitCondition("Destination folder is writable", 15_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choose).performClick()
        compose.onNode(hasText("Save") and dialog).performClick()
        awaitText("Saved")
    }
}
