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
        val original = photoWithComment()
        compose.onNodeWithContentDescription("Select camera.jpg").performClick()
        compose.onNodeWithText("More").performClick()
        awaitText("Share without metadata")
        compose.onNodeWithText("Share without metadata").performScrollTo().performClick()

        val activity = shadowOf(compose.activity)
        awaitCondition("Clean share chooser", 15_000) { activity.peekNextStartedActivity()?.action == Intent.ACTION_CHOOSER }
        val send = requireNotNull(IntentCompat.getParcelableExtra(activity.nextStartedActivity, Intent.EXTRA_INTENT, Intent::class.java))
        val uri = requireNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
        val clean = compose.activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertEquals("image/jpeg", send.type)
        assertFalse(clean.toString(Charsets.ISO_8859_1).contains(PRIVATE_COMMENT))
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
        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val row = hasText(name) and hasClickAction() and dialog
            awaitCondition("Folder picker shows $name", 15_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasScrollToIndexAction() and dialog and hasAnyDescendant(hasText(name))).performScrollToNode(hasText(name))
            compose.onNode(row).performClick()
        }
        val output = fixture.directory.resolve("alpha/camera-metadata.jpg")
        awaitText(output.parentFile!!.absolutePath)
        compose.onNode(hasText("Choose this folder") and dialog and isEnabled()).performClick()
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
        awaitText("Close")
        assertNull(shadowOf(compose.activity).peekNextStartedActivity())
    }

    private fun openMetadata() {
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText("camera.jpg") and hasClickAction()).performClick()
        awaitText("Image viewer")
        compose.onNode(hasText("Image viewer") and hasClickAction() and dialog).performScrollTo().performClick()
        compose.onNode(hasContentDescription("More") and dialog).performClick()
        compose.onNodeWithText("Edit metadata").performClick()
    }

    private fun photoWithComment(commentText: String = PRIVATE_COMMENT): ByteArray {
        val jpeg = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        try { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, jpeg) } finally { bitmap.recycle() }
        val source = jpeg.toByteArray()
        val comment = commentText.encodeToByteArray()
        val file = File(fixture.directory, "camera.jpg")
        DataOutputStream(file.outputStream()).use { output ->
            output.write(source, 0, 2)
            output.writeShort(0xfffe)
            output.writeShort(comment.size + 2)
            output.write(comment)
            output.write(source, 2, source.size - 2)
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
