package com.lunaexplorer.app.ui

import android.graphics.pdf.PdfDocument
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lunaexplorer.app.model.Overlay
import com.lunaexplorer.app.model.ViewerKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfEditorNavigationInstrumentedTest : BrowserUiTest() {
    private fun openPdfEditor(withField: Boolean = false) {
        awaitListing()
        val file = File(fixture.directory, "workspace.pdf")
        if (withField) writeTextForm(file) else {
            val pdf = PdfDocument()
            try {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(300, 400, 1).create())
                pdf.finishPage(page)
                file.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
        }
        val entry = runBlocking { fixture.graph.local.stat(requireNotNull(fixture.graph.local.referenceTo(file.path))) }
        compose.runOnUiThread {
            ViewModelProvider(compose.activity)[BrowserViewModel::class.java].showOverlay(Overlay.Viewer(entry, ViewerKind.PDF))
        }
        awaitCondition("PDF viewer opened", 15_000) {
            compose.onAllNodesWithContentDescription("Edit PDF").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Edit PDF").performClick()
        awaitText("Annotate")
    }

    private fun pressBack() = InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun writeTextForm(file: File) {
        val output = ByteArrayOutputStream()
        fun put(text: String) { output.write(text.toByteArray(Charsets.US_ASCII)) }
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [4 0 R] /DA (/Helv 12 Tf 0 g) /DR << /Font << /Helv 5 0 R >> >> >> >>",
            "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Resources << >> /Annots [4 0 R] >>",
            "<< /Type /Annot /Subtype /Widget /FT /Tx /T (Name) /V (Original) /Rect [30 200 230 230] /P 3 0 R /F 4 >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        )
        put("%PDF-1.4\n")
        val offsets = objects.mapIndexed { index, value ->
            output.size().also { put("${index + 1} 0 obj\n$value\nendobj\n") }
        }
        val xref = output.size()
        put("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) put(String.format(Locale.ROOT, "%010d 00000 n \n", offset))
        put("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        file.writeBytes(output.toByteArray())
    }

    @Test fun tapsAFormFieldOnThePageAndUpdatesItsValue() {
        openPdfEditor(withField = true)
        compose.onNodeWithText("Forms").performClick()
        awaitCondition("PDF editor page rendered", 15_000) {
            compose.onAllNodesWithContentDescription("Page 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Page 1").performTouchInput { click(Offset(width * .35f, height * .46f)) }
        compose.onNodeWithText("Original").performTextReplacement("Casey")
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithText("Name").performClick()
        compose.onNodeWithText("Page 1 · Casey").assertIsDisplayed()
    }

    @Test fun opensCheckMarkAndSignatureColorsOnlyFromTheirColorButtons() {
        openPdfEditor()
        compose.onNodeWithText("Forms").performClick()
        compose.onNodeWithText("Check mark").performClick()
        compose.onNodeWithText("Check mark color").assertDoesNotExist()
        compose.onNodeWithContentDescription("Check mark color").performClick()
        compose.onNodeWithText("Check mark color").assertIsDisplayed()
        compose.onNodeWithText("Apply").performClick()

        compose.onNodeWithText("Signature").performClick()
        compose.onNodeWithContentDescription("Signature pad").assertIsDisplayed()
        compose.onNodeWithText("Signature color").assertDoesNotExist()
        compose.onNodeWithContentDescription("Signature color").performClick()
        compose.onNodeWithText("Signature color").assertIsDisplayed()
        compose.onNodeWithText("Apply").performClick()
        compose.onNodeWithContentDescription("Signature pad").assertIsDisplayed()
    }

    @Test fun textBoxColorIsAvailableInFormsAndWhileEnteringText() {
        openPdfEditor()
        compose.onNodeWithText("Forms").performClick()
        compose.onNodeWithText("Text box").performClick()
        compose.onNodeWithText("Text box color").assertDoesNotExist()
        compose.onNodeWithContentDescription("Text box color").performClick()
        compose.onNodeWithText("Text box color").assertIsDisplayed()
        compose.onNodeWithText("Apply").performClick()

        awaitCondition("PDF editor page rendered", 15_000) {
            compose.onAllNodesWithContentDescription("Page 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Page 1").performTouchInput { click(center) }
        compose.onNodeWithContentDescription("Text box color").performClick()
        compose.onNodeWithText("Text box color").assertIsDisplayed()
    }

    @Test fun backReturnsFromWorkspaceAndAsksBeforeDiscardingEdits() {
        openPdfEditor()
        compose.onNodeWithText("Pages").performClick()
        compose.onNodeWithContentDescription("Select page 1").performClick()
        compose.onNodeWithContentDescription("Rotate pages right").performClick()
        pressBack()
        compose.onNodeWithText("Annotate").assertIsDisplayed()
        compose.onNodeWithText("More").performClick()
        compose.onNodeWithText("Comments").performClick()
        pressBack()
        compose.onNodeWithText("Annotate").assertIsDisplayed()
        compose.onNodeWithText("Discard PDF edits?").assertDoesNotExist()

        pressBack()
        compose.onNodeWithText("Discard PDF edits?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Annotate").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithContentDescription("Edit PDF").assertIsDisplayed()
    }

    @Test fun fullScreenKeepsTheActiveToolAndRestoresEditorControls() {
        openPdfEditor()
        compose.onNode(hasText("Tools") or hasContentDescription("Tools")).performClick()
        compose.onNode(hasText("Ink") or hasContentDescription("Ink")).performClick()
        compose.onNodeWithContentDescription("Full screen").performClick()
        compose.onNodeWithText("Annotate").assertDoesNotExist()
        compose.onNodeWithContentDescription("Save PDF").assertDoesNotExist()
        awaitCondition("PDF editor page rendered", 15_000) {
            compose.onAllNodesWithContentDescription("Page 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Exit full screen").assertIsDisplayed()
        compose.onNodeWithContentDescription("Page 1").performTouchInput {
            swipe(Offset(width * .3f, height * .4f), Offset(width * .7f, height * .6f))
        }
        pressBack()
        compose.onNodeWithText("Annotate").assertIsDisplayed()
        compose.onNodeWithContentDescription("Save PDF").assertIsDisplayed()
        pressBack()
        compose.onNodeWithText("Discard PDF edits?").assertIsDisplayed()
    }
}
