package com.lunaexplorer.app.ui

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.Overlay
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class)
class ChecksumManifestUiTest : RobolectricBrowserUiTest() {
    @Test fun exportAndVerifyFolderChecksums() {
        awaitListing()
        val folder = fixture.directory.resolve("checksum-sources").apply { mkdir() }
        val changed = folder.resolve("changed.txt").apply { writeText("first") }
        val deleted = folder.resolve("deleted.txt").apply { writeText("second") }
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.refresh() }
        awaitText(folder.name)
        val entry = model.state.value.entries.first { it.name == folder.name }
        compose.runOnUiThread { model.showOverlay(Overlay.Properties(listOf(entry))) }
        compose.onNodeWithText("Create checksum manifest…").performScrollTo().performClick()
        awaitText("Save as")
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        val manifest = folder.resolve("checksums.sha256")
        awaitCondition("Checksum manifest published", 30_000) {
            manifest.isFile && fixture.graph.database.queue.value.any { it.title == "Save checksums.sha256" && it.status == "SUCCEEDED" }
        }
        changed.writeText("updated")
        deleted.delete()
        awaitText("Saved")
        compose.onNode(hasText("Done") and hasAnyAncestor(isDialog())).performClick()

        compose.runOnUiThread {
            model.showOverlay(null)
            model.openFolder(entry)
        }
        awaitText(manifest.name)
        compose.onNode(hasText(manifest.name) and hasClickAction() and
            hasAnyDescendant(hasContentDescription("Select ${manifest.name}"))).performClick()
        awaitText("Verify checksums")
        compose.onNodeWithText("Verify checksums").performScrollTo().performClick()
        val verify = hasText("Verify") and isEnabled()
        awaitCondition("Verification folder loaded", 10_000) { compose.onAllNodes(verify).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(verify).performClick()
        awaitText("1 Changed · 1 Missing")
    }

    @Test fun regeneratingManifestAsksBeforeReplacingItsOldOutput() {
        awaitListing()
        val folder = fixture.directory.resolve("checksum-update").apply { mkdir() }
        folder.resolve("source.txt").writeText("contents")
        val manifest = folder.resolve("checksums.sha256").apply { writeText("old manifest") }
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.refresh() }
        awaitText(folder.name)
        val entry = model.state.value.entries.first { it.name == folder.name }
        compose.runOnUiThread { model.showOverlay(Overlay.Properties(listOf(entry))) }
        compose.onNodeWithText("Create checksum manifest…").performScrollTo().performClick()
        awaitText("Save as")
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        awaitText("Name conflict")
        assertTrue(manifest.readText() == "old manifest")
        compose.onNode(hasText("Operations") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("Overwrite").performClick()
        awaitCondition("Regenerated manifest published", 30_000) {
            fixture.graph.database.queue.value.any { it.title == "Resolve: Save checksums.sha256" && it.status == "SUCCEEDED" }
        }
        assertTrue(manifest.readLines().single().endsWith("  source.txt"))
    }

    @Test fun verifyARenamedFileAgainstAChosenManifestEntry() {
        awaitListing()
        fixture.directory.resolve("alpha/renamed.txt").writeText("abc")
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val manifest = fixture.directory.resolve("selected.sha256").apply {
            writeText("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855  other.txt\n" +
                "$digest  original.txt\n")
        }
        val model = compose.runOnUiThread { ViewModelProvider(compose.activity)[BrowserViewModel::class.java] }
        compose.runOnUiThread { model.refresh() }
        awaitText(manifest.name)
        compose.onNode(hasText(manifest.name) and hasClickAction() and
            hasAnyDescendant(hasContentDescription("Select ${manifest.name}"))).performClick()
        awaitText("Verify checksums")
        compose.onNodeWithText("Verify checksums").performScrollTo().performClick()
        compose.onNodeWithText("Choose file…").performClick()

        val picker = hasTestTag("readable-file-chooser")
        for (name in listOf("Test fixture", fixture.token, "alpha", "renamed.txt")) {
            val row = hasText(name) and hasAnyAncestor(picker)
            awaitCondition("File picker shows $name", 15_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(row).performClick()
        }
        compose.onNode(hasText("Verify") and isEnabled()).performClick()
        awaitText("original.txt")
        compose.onNodeWithText("original.txt").performClick()
        awaitText("1 Matched")

        manifest.writeText("$digest  only-entry.txt\n")
        compose.onNode(hasText("Verify") and isEnabled()).performClick()
        awaitText("only-entry.txt")
        awaitText("1 Matched")
    }
}
