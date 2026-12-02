package com.lunaexplorer.app.ui

import android.os.ParcelFileDescriptor
import com.lunaexplorer.app.LunaApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = LunaApplication::class)
class BrowserFilesPdfSourceTest {
    @get:Rule val harness = BrowserViewModelHarness()

    @Test fun `the PDF editor owns an immutable snapshot that is cleaned up on close`() = runBlocking {
        val graph = harness.graph
        val parent = graph.local.root("harness")
        val file = harness.directory.resolve("source.pdf").apply { writeText("%PDF-1.7\noriginal") }
        val entry = requireNotNull(graph.local.child(parent, file.name))
        val staged = File(harness.application.cacheDir, "pdf-editor")
        val before = staged.listFiles().orEmpty().toSet()
        harness.viewModel.files.withPdfEditingSource(entry) { snapshot ->
            assertEquals(parent, snapshot.replacementFolder)
            file.writeText("%PDF-1.7\nanother revision")
            assertFalse(snapshot.revision.matches(graph.local.stat(entry.ref)))
            assertEquals("%PDF-1.7\noriginal", ParcelFileDescriptor.AutoCloseInputStream(snapshot.openDescriptor())
                .bufferedReader().use { it.readText() })
            assertTrue((staged.listFiles().orEmpty().toSet() - before).isNotEmpty())
        }
        assertEquals(before, staged.listFiles().orEmpty().toSet())
    }
}
