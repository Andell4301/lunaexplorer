package com.lunaexplorer.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ExplorerAction
import com.lunaexplorer.app.model.ExplorerSurface
import com.lunaexplorer.app.storage.MetadataMemoryChannel
import com.lunaexplorer.core.PhotoMetadataChanges
import com.lunaexplorer.core.PhotoMetadataDocument
import com.lunaexplorer.core.PhotoMetadataField
import com.lunaexplorer.core.PhotoMetadataFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaMetadataUiTest : RobolectricBrowserUiTest() {
    @Test fun moreSharesOnlyTheCleanPhoto() {
        val original = photoWithComment(title = "Landscape")
        compose.onNodeWithContentDescription("Select camera.jpg").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Share without metadata")
        compose.onNodeWithText("Share without metadata").performScrollTo().performClick()
        val choice = hasAnyAncestor(isDialog())
        val continueSharing = compose.onNode(hasText("Continue") and choice)
        continueSharing.assertIsNotEnabled()
        compose.onNode(hasText("Comments") and choice).performScrollTo().performClick()
        continueSharing.performClick()

        val activity = shadowOf(compose.activity)
        awaitCondition("Clean share chooser", 15_000) { activity.peekNextStartedActivity()?.action == Intent.ACTION_CHOOSER }
        val send = requireNotNull(IntentCompat.getParcelableExtra(activity.nextStartedActivity, Intent.EXTRA_INTENT, Intent::class.java))
        val uri = requireNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        val clean = compose.activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertEquals("image/jpeg", send.type)
        assertFalse(clean.toString(Charsets.ISO_8859_1).contains(PRIVATE_COMMENT))
        MetadataMemoryChannel(clean.copyOf()).use {
            assertEquals("Landscape", PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, it).values[PhotoMetadataField.TITLE])
        }
        assertEquals(decodePixel(original), decodePixel(clean))
        assertArrayEquals(original, fixture.directory.resolve("camera.jpg").readBytes())
    }

    @Test fun opensTheMetadataEditorFromACustomSelectionMenu() {
        photoWithComment()
        compose.runOnUiThread {
            val viewModel = ViewModelProvider(compose.activity)[BrowserViewModel::class.java]
            val preferences = viewModel.state.value.preferences
            viewModel.setPreferences(preferences.copy(explorerMenus = preferences.explorerMenus.withActions(
                ExplorerSurface.SELECTION_MENU, listOf(ExplorerAction.EDIT_METADATA))))
        }
        compose.onNodeWithContentDescription("Select camera.jpg").performClick()
        compose.onNodeWithContentDescription("Selection actions").performClick()
        compose.onNode(hasText("Edit metadata") and hasAnyAncestor(isPopup())).performClick()
        compose.onNode(hasText("Edit metadata") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        awaitText("Title")
    }

    @Test fun savesEditedAndClearedMetadataTogether() {
        val original = photoWithComment()
        val dialog = hasAnyAncestor(isDialog())
        openMetadata()
        awaitText("Title")
        compose.onNode(hasText("Title") and hasSetTextAction()).performTextReplacement("Landscape")
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Comments").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Save a copy").performClick()
        chooseAlphaFolder()
        val output = fixture.directory.resolve("alpha/camera-metadata.jpg")
        compose.onNode(hasText("Save") and dialog).performClick()
        awaitText("Saved")

        val bytes = output.readBytes()
        assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(PRIVATE_COMMENT))
        assertEquals(decodePixel(original), decodePixel(bytes))
        Files.newByteChannel(output.toPath()).use {
            assertEquals("Landscape", PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, it).values[PhotoMetadataField.TITLE])
        }
        assertArrayEquals(original, fixture.directory.resolve("camera.jpg").readBytes())
    }

    @Test fun savesTheSameMetadataChangesToCopiesOfEachSelectedPhoto() {
        val first = photoWithComment()
        val second = photoWithComment(name = "second.jpg")
        val dialog = hasAnyAncestor(isDialog())
        compose.onNodeWithContentDescription("Select camera.jpg").performClick()
        compose.onNodeWithContentDescription("Select second.jpg").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Edit metadata")
        compose.onNodeWithText("Edit metadata").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Save copies").assertIsNotEnabled()
        compose.onNode(hasText("Title") and hasSetTextAction() and dialog).performTextReplacement("Landscape")
        compose.onNode(hasText("Clear") and dialog).performClick()
        compose.onNode(hasText("Comments") and dialog).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Save copies").performClick()
        chooseAlphaFolder()
        compose.onNode(hasText("Save") and dialog).performClick()
        awaitText("Saved")

        for ((name, original) in listOf("camera" to first, "second" to second)) {
            val copy = fixture.directory.resolve("alpha/$name-metadata.jpg")
            val bytes = copy.readBytes()
            assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(PRIVATE_COMMENT))
            assertEquals(decodePixel(original), decodePixel(bytes))
            Files.newByteChannel(copy.toPath()).use {
                assertEquals("Landscape", PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, it).values[PhotoMetadataField.TITLE])
            }
            assertArrayEquals(original, fixture.directory.resolve("$name.jpg").readBytes())
        }
    }

    @Test fun overwritesMetadataOnlyAfterConfirmation() {
        val original = photoWithComment()
        val file = fixture.directory.resolve("camera.jpg")
        openMetadata()
        awaitText("Title")
        compose.onNodeWithText("Clear").performClick()
        compose.onNodeWithText("Comments").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Save a copy").performClick()
        awaitText("Overwrite original")
        compose.onNodeWithText("Overwrite original").performClick()
        awaitText("Overwrite original?")
        assertArrayEquals(original, file.readBytes())
        compose.onNodeWithText("Overwrite").performClick()
        awaitText("Saved")
        val updated = file.readBytes()
        assertFalse(updated.toString(Charsets.ISO_8859_1).contains(PRIVATE_COMMENT))
        assertEquals(decodePixel(original), decodePixel(updated))
        assertFalse(fixture.directory.resolve("camera-metadata.jpg").exists())
    }

    @Test fun clearsAnOversizedTagWithoutOpeningItInATextField() {
        photoWithComment("long comment ".repeat(1000))
        openMetadata()
        awaitText("Large value")
        compose.onNodeWithText("Clear value").performClick()
        compose.onNodeWithText("Large value").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save a copy").assertIsEnabled()
    }

    @Test fun aFailedCleanBatchLaunchesNoShare() {
        photoWithComment()
        fixture.directory.resolve("broken.jpg").writeText("invalid JPEG")
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText("broken.jpg")
        compose.onNodeWithContentDescription("Select camera.jpg").performClick()
        compose.onNodeWithContentDescription("Select broken.jpg").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Share without metadata")
        compose.onNodeWithText("Share without metadata").performScrollTo().performClick()
        val choice = hasAnyAncestor(isDialog())
        compose.onNode(hasText("All personal metadata") and choice).performScrollTo().performClick()
        compose.onNode(hasText("Continue") and choice).performClick()
        awaitText("Close")
        assertNull(shadowOf(compose.activity).peekNextStartedActivity())
    }

    private fun chooseAlphaFolder() {
        val dialog = hasAnyAncestor(isDialog())
        fun clickInPicker(label: String) {
            // The browser behind the picker already contains an "alpha" row.
            val target = hasText(label) and hasClickAction() and dialog and isEnabled()
            awaitCondition("Picker is ready for $label", 15_000) {
                compose.onAllNodes(target).fetchSemanticsNodes().size == 1
            }
            compose.onNode(target).performClick()
        }
        clickInPicker("Go to same folder")
        awaitText(fixture.directory.absolutePath)
        compose.onNode(hasText("Choose this folder") and dialog).assertExists()
        clickInPicker("alpha")
        awaitText(fixture.directory.resolve("alpha").absolutePath)
        clickInPicker("Choose this folder")
    }

    private fun openMetadata() {
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("camera.jpg") and hasClickAction()).performClick()
        awaitText("Image viewer")
        compose.onNode(hasText("Image viewer") and hasClickAction() and dialog).performScrollTo().performClick()
        compose.onNode(hasContentDescription("More") and dialog).performClick()
        compose.onNodeWithText("Edit metadata").performClick()
    }

    private fun photoWithComment(commentText: String = PRIVATE_COMMENT, name: String = "camera.jpg", title: String? = null): ByteArray {
        val jpeg = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, jpeg) } finally { bitmap.recycle() }
        val source = jpeg.toByteArray()
        val comment = commentText.encodeToByteArray()
        val file = File(fixture.directory, name)
        DataOutputStream(file.outputStream()).use { output ->
            output.write(source, 0, 2)
            output.writeShort(0xfffe)
            output.writeShort(comment.size + 2)
            output.write(comment)
            output.write(source, 2, source.size - 2)
        }
        if (title != null) {
            val titled = ByteArrayOutputStream()
            Files.newByteChannel(file.toPath()).use {
                PhotoMetadataDocument.read(PhotoMetadataFormat.JPEG, it).write(titled,
                    PhotoMetadataChanges(fields = mapOf(PhotoMetadataField.TITLE to title)))
            }
            file.writeBytes(titled.toByteArray())
        }
        awaitListing()
        compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java].refresh() }
        awaitText(file.name)
        return file.readBytes()
    }

    private fun decodePixel(bytes: ByteArray): Int = BitmapFactory.decodeByteArray(bytes, 0, bytes.size).let { bitmap ->
        try { bitmap.getPixel(0, 0) } finally { bitmap.recycle() }
    }

    private companion object { const val PRIVATE_COMMENT = "Private JPEG comment to erase" }
}
