package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.content.PdfPageTextContent
import android.graphics.pdf.models.PageMatchBounds
import android.os.ParcelFileDescriptor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.lunaexplorer.app.LunaApplication
import com.lunaexplorer.app.model.ViewerKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = LunaApplication::class,
    shadows = [PdfFindUiTest.Renderer::class, PdfFindUiTest.Page::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PdfFindUiTest {
    private val harness = BrowserViewModelHarness().startingWith { File(it, "manual.pdf").writeText("PDF fixture") }
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(harness).around(compose)

    @Test fun `find navigates between matching pages and clears results when the query changes`() {
        assertTrue(harness.awaitUntil(rounds = 2_000) { harness.state.ready })
        val entry = runBlocking {
            harness.graph.local.stat(requireNotNull(harness.graph.local.referenceTo(File(harness.directory, "manual.pdf").path)))
        }
        compose.setContent {
            CompositionLocalProvider(LocalOpenPdf provides { _, descriptor -> PdfReadingFile(descriptor) }) {
                MaterialTheme { ViewerScreen(entry, ViewerKind.PDF, harness.viewModel) {} }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("Page 1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Find").performClick()
        compose.onNodeWithTag("pdfFindField").performTextInput("needle")
        awaitText("1 of 2")
        awaitText("Page 2 of 3")

        compose.onNodeWithContentDescription("Next match").performClick()
        awaitText("2 of 2")
        awaitText("Page 3 of 3")
        compose.onNodeWithContentDescription("Next match").performClick()
        awaitText("1 of 2")
        awaitText("Page 2 of 3")
        compose.onNodeWithContentDescription("Previous match").performClick()
        awaitText("2 of 2")
        awaitText("Page 3 of 3")

        compose.onNodeWithTag("pdfFindField").performTextReplacement("missing")
        awaitText("No matches")
        compose.onNodeWithContentDescription("Next match").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous match").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Close find").performClick()
        compose.onNodeWithTag("pdfFindField").assertDoesNotExist()
        compose.onNodeWithText("Page 3 of 3").assertIsDisplayed()
    }

    private fun awaitText(text: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Implements(PdfRenderer::class)
    class Renderer {
        private var descriptor: ParcelFileDescriptor? = null
        @Implementation fun __constructor__(descriptor: ParcelFileDescriptor) { this.descriptor = descriptor }
        @Implementation fun getPageCount(): Int = 3
        @Implementation fun openPage(index: Int): PdfRenderer.Page = Shadow.newInstanceOf(PdfRenderer.Page::class.java)
            .also { Shadow.extract<Page>(it).index = index }
        @Implementation fun close() { descriptor?.close(); descriptor = null }
    }

    @Implements(PdfRenderer.Page::class)
    class Page {
        var index = 0
        @Implementation fun getWidth(): Int = 300
        @Implementation fun getHeight(): Int = 400
        @Implementation fun render(bitmap: Bitmap, clip: Rect?, matrix: Matrix?, mode: Int) = Unit
        @Implementation fun getTextContents(): List<PdfPageTextContent> = emptyList()
        @Implementation fun searchText(query: String): List<PageMatchBounds> =
            if (index > 0 && query == "needle") listOf(PageMatchBounds(listOf(RectF(70f, 80f, 110f, 100f)), 0))
            else emptyList()
        @Implementation fun close() = Unit
    }
}
