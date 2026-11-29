package com.lunaexplorer.app.ui

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.lunaexplorer.app.playback.PlaybackSource
import com.lunaexplorer.core.MemoryStorageProvider
import com.lunaexplorer.core.ProviderRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EmbeddedSubtitleViewerTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `failed extraction stays in the viewer and can be closed`() {
        val source = PlaybackSource(Uri.parse("luna-media://playback/invalid.mkv"),
            DataSource.Factory { ByteArrayDataSource(byteArrayOf(1, 2, 3)) })
        val identity = mediaTrackIdentity(Format.Builder().setId("2")
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        var closed = false
        compose.setContent {
            MaterialTheme {
                EmbeddedSubtitleViewer(source, MediaTrack(2, "English", readableSubtitle = identity)) { closed = true }
            }
        }
        compose.waitUntil(10_000L) {
            compose.waitForIdle()
            compose.onAllNodesWithText("This video's subtitles could not be read").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    @Test fun `exports the selected view without rereading the video and reopens with metadata off`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/subtitles/embedded.mkv")).use { it.readBytes() }
        var opens = 0
        val source = PlaybackSource(Uri.parse("luna-media://playback/embedded.mkv"), DataSource.Factory {
            val delegate = ByteArrayDataSource(bytes)
            object : DataSource by delegate {
                override fun open(dataSpec: DataSpec): Long { opens++; return delegate.open(dataSpec) }
            }
        })
        val identity = mediaTrackIdentity(Format.Builder().setId("2").setLabel("English").setLanguage("eng")
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        val expected = runBlocking { readEmbeddedSubtitleDocument(source, identity) }
        val exports = mutableListOf<Pair<String, Boolean>>()
        var shown by mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                if (shown) EmbeddedSubtitleViewer(source, MediaTrack(2, "English", readableSubtitle = identity),
                    onExport = { text, metadata -> exports += text to metadata }) { shown = false }
            }
        }
        awaitRows()
        val loaded = opens
        compose.onNodeWithText("Save as…").performClick()
        compose.onNodeWithText("Metadata").assertIsNotSelected().performClick()
        awaitRows()
        compose.onNodeWithText("Metadata").assertIsSelected()
        compose.onNodeWithText("Save as…").performClick()
        compose.runOnIdle { assertEquals(listOf(expected.text to false, expected.metadata to true), exports) }
        assertEquals(loaded, opens)
        compose.onNodeWithText("Metadata").performClick()
        awaitRows()
        compose.onNodeWithText("First caption").assertIsDisplayed()
        assertEquals(loaded, opens)
        compose.onNodeWithText("Metadata").performClick()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { shown = true }
        awaitRows()
        compose.onNodeWithText("Metadata").assertIsNotSelected()
    }

    @Test fun `embedded subtitles open as read only rows and close independently of the video`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/subtitles/embedded.mkv")).use { it.readBytes() }
        val source = PlaybackSource(Uri.parse("luna-media://playback/embedded.mkv"),
            DataSource.Factory { ByteArrayDataSource(bytes) })
        val identity = mediaTrackIdentity(Format.Builder().setId("2").setLabel("English").setLanguage("eng")
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        var closed = false
        compose.setContent {
            MaterialTheme {
                EmbeddedSubtitleViewer(source, MediaTrack(2, "English", readableSubtitle = identity)) { closed = true }
            }
        }
        compose.waitUntil(10_000L) {
            compose.waitForIdle()
            compose.onAllNodesWithTag("editorRows").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("First caption").assertIsDisplayed()
        compose.onNodeWithTag("editorText").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save").assertDoesNotExist()
        compose.onNodeWithContentDescription("Find").assertIsDisplayed()
        compose.onNodeWithText("Copy").performClick()
        compose.onNodeWithText("Subtitle text copied").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performClick()
        compose.runOnIdle { assertTrue(closed) }
    }

    private fun awaitRows() {
        compose.waitUntil(10_000L) {
            compose.waitForIdle()
            compose.onAllNodesWithTag("editorRows").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun `vault subtitle text has a vault indicator and no Android clipboard export`() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/subtitles/embedded.mkv")).use { it.readBytes() }
        val vault = MemoryStorageProvider("vault-test")
        val unlocked = MutableStateFlow(setOf(vault.id))
        val source = runBlocking {
            val movie = vault.file(vault.root, "private.mkv", "")
            vault.openWrite(movie).use { it.write(bytes) }
            PlaybackSource.create(RuntimeEnvironment.getApplication(), ProviderRegistry(listOf(vault)), vault.stat(movie))
        }
        val identity = mediaTrackIdentity(Format.Builder().setId("2").setLabel("English").setLanguage("eng")
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).build())
        var screenshots by mutableStateOf(VaultScreenshots())
        compose.setContent {
            CompositionLocalProvider(LocalUnlockedVaults provides unlocked, LocalVaultScreenshots provides screenshots) {
                MaterialTheme { EmbeddedSubtitleViewer(source, MediaTrack(2, "English", readableSubtitle = identity)) {} }
            }
        }
        awaitRows()
        compose.onNodeWithText("First caption").assertIsDisplayed()
        compose.onNodeWithText("Vault").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertDoesNotExist()
        val indicator = compose.onNodeWithText("Screenshots allowed", substring = true)
        indicator.assertDoesNotExist()
        compose.runOnIdle { screenshots = VaultScreenshots(allowed = vault.id) }
        indicator.assertIsDisplayed()
        compose.runOnIdle { screenshots = VaultScreenshots(allowed = "vault-other") }
        indicator.assertDoesNotExist()
        compose.runOnIdle { screenshots = VaultScreenshots(block = false) }
        indicator.assertIsDisplayed()
        compose.runOnIdle { unlocked.value = emptySet() }
        compose.onNodeWithText("First caption").assertDoesNotExist()
    }
}
