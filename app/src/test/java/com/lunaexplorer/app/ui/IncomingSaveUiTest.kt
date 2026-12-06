package com.lunaexplorer.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.storage.FakeShareProvider
import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class IncomingSaveUiTest : RobolectricBrowserUiTest() {
    @Test fun saveAliasCopiesASendersTemporaryPdfIntoTheChosenFolderUnderTheEditedName() {
        awaitListing()
        val uri = Uri.parse("content://${FakeShareProvider.AUTHORITY}/attachments/7")
        val bytes = "%PDF-1.4\nExample attachment\n%%EOF\n".toByteArray()
        FakeShareProvider.reset()
        FakeShareProvider.name = "attachment.tmp"
        FakeShareProvider.type = "application/pdf"
        FakeShareProvider.size = bytes.size.toLong()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        compose.runOnUiThread {
            val activity = compose.activity
            shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        }
        deliver(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf"))
        val destination = chooseDestination()
        val inDialog = hasAnyAncestor(isDialog())
        awaitText("Save as")
        val name = "${fixture.token} saved.pdf"
        compose.onNode(hasSetTextAction() and inDialog).assertTextContains("attachment.pdf").performTextReplacement(name)
        compose.onNode(hasText("Save") and inDialog).performClick()

        val file = File(destination, name)
        awaitCondition("Published and verified the renamed attachment", 30_000) {
            file.exists() && fixture.graph.database.queue.value.any { it.title == "Save $name" && it.status == "SUCCEEDED" }
        }
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun shareSheetCopiesSeveralFilesIntoTheSameFolder() {
        awaitListing()
        FakeShareProvider.reset()
        Robolectric.buildContentProvider(FakeShareProvider::class.java).create(FakeShareProvider.AUTHORITY)
        val files = linkedMapOf("first # report.txt" to "first attachment", " second.txt " to "second attachment")
        val uris = files.keys.map { name -> Uri.parse("content://${FakeShareProvider.AUTHORITY}/attachments").buildUpon()
            .appendPath(name).build() }
        compose.runOnUiThread {
            for ((uri, bytes) in uris.zip(files.values)) {
                shadowOf(compose.activity.contentResolver).registerInputStreamSupplier(uri) {
                    ByteArrayInputStream(bytes.toByteArray())
                }
            }
        }
        deliver(Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)))
        val destination = chooseDestination()
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        awaitCondition("Published both shared files in one operation", 30_000) {
            files.keys.all { File(destination, it).isFile } &&
                fixture.graph.database.queue.value.count { it.status == "SUCCEEDED" } == 1
        }
        for ((name, contents) in files) assertArrayEquals(contents.toByteArray(), File(destination, name).readBytes())
    }

    private fun deliver(intent: Intent) = compose.runOnUiThread {
        val activity = compose.activity
        intent.setClassName(activity.packageName, "com.lunaexplorer.app.open.SaveAlias")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // ActivityScenario matches teardown lifecycle events against the original launch intent.
        val original = activity.intent
        try { InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent) }
        finally { activity.intent = original }
    }

    private fun chooseDestination(): File {
        val inDialog = hasAnyAncestor(isDialog())
        for (name in listOf("Test fixture", fixture.token, "alpha")) {
            val row = hasText(name) and inDialog
            awaitCondition("Folder picker shows $name", 15_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasScrollAction() and inDialog).performScrollToNode(hasText(name))
            compose.onNode(row).performClick()
        }
        val destination = File(fixture.directory, "alpha")
        awaitText(destination.absolutePath)
        val choose = hasText("Choose this folder") and inDialog and isEnabled()
        awaitCondition("Destination folder is writable", 15_000) { compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(choose).performClick()
        return destination
    }
}
