package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lunaexplorer.app.storage.pdfworker.withPdfIndex
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfIndexInstrumentedTest {
    @Test fun extractsTextAndRendersTextlessPagesForOcr() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = samplePdf()
        val active = currentCoroutineContext().job::ensureActive
        withPdfIndex(context, false, active, load = { source.copyOf() }) { index ->
            assertEquals(2, index.pages)
            assertTrue(index.page(0, 100, active) { error("Unexpected OCR") }.contains("Indexed words"))
            assertTrue(index.page(1, 100, active) { error("Unexpected OCR") }.isBlank())
            assertThrows(VirtualIndexContentFailure::class.java) {
                index.page(0, 1, active) { error("Unexpected OCR") }
            }
        }
        withPdfIndex(context, true, active, load = { source.copyOf() }) { index ->
            assertTrue(index.page(0, 100, active) { error("Unexpected OCR") }.isBlank())
            val text = index.page(1, 100, active) { image ->
                assertEquals(Color.BLACK, image.getPixel(image.width / 2, image.height / 2))
                "Recognized words"
            }
            assertEquals("Recognized words", text)
        }
    }

    private fun samplePdf(): ByteArray {
        val pdf = PdfDocument()
        try {
            val paint = Paint().apply { color = Color.BLACK; textSize = 20f }
            val text = pdf.startPage(PdfDocument.PageInfo.Builder(300, 100, 1).create())
            text.canvas.drawText("Indexed words", 30f, 50f, paint)
            pdf.finishPage(text)
            val drawing = pdf.startPage(PdfDocument.PageInfo.Builder(300, 100, 2).create())
            drawing.canvas.drawRect(100f, 25f, 200f, 75f, paint)
            pdf.finishPage(drawing)
            return ByteArrayOutputStream().apply { pdf.writeTo(this) }.toByteArray()
        } finally { pdf.close() }
    }
}
