package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFDocument
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfEditReader
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfOcrTarget
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfOcrInstrumentedTest {
    @Test fun recognizesAndAddsSearchableTextToAnImageOnlyPdf() = runBlocking {
        withContext(Dispatchers.IO) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val input = File.createTempFile("luna-ocr-in-", ".pdf", context.cacheDir)
            val output = File.createTempFile("luna-ocr-out-", ".pdf", context.cacheDir)
            try {
                writeScan(input)
                val provider = LocalStorageProvider(listOf(LocalRoot("ocr", "OCR fixture", context.cacheDir)))
                val ref = requireNotNull(provider.refFor(input.absolutePath))
                PdfEditSource.stage(context.cacheDir, provider, ref, null).use { source ->
                    WorkerPdfEditReader.open(context, source.openDescriptor(), null).use { reader ->
                        PdfOcr(context).use { ocr ->
                            val result = ocr.recognize(reader, 0)
                            assertTrue(result.text.contains("LUNA", ignoreCase = true))
                            assertTrue(result.words.any { it.text.equals("EXPLORER", ignoreCase = true) })
                            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                                WorkerPdfOcrTarget.open(context, source.openDescriptor(), null).use { target ->
                                    ocr.writeSearchablePdf(target, reader, PdfEditOutput(descriptor), {}, { _, _ -> })
                                }
                            }
                        }
                    }
                }
                val verified = Document.openDocument(output.absolutePath) as PDFDocument
                try {
                    val text = verified.withPdfPage(0) { page ->
                        val structured = page.toStructuredText()
                        try { structured.asText() } finally { structured.destroy() }
                    }
                    assertTrue(text.contains("LUNA", ignoreCase = true))
                    assertTrue(text.contains("EXPLORER", ignoreCase = true))
                } finally { verified.destroy() }
            } finally {
                input.delete()
                output.delete()
            }
        }
    }

    private fun writeScan(path: File) {
        val image = Bitmap.createBitmap(1100, 540, Bitmap.Config.ARGB_8888)
        val document = PdfDocument()
        try {
            image.eraseColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 78f
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
            }
            val canvas = Canvas(image)
            canvas.drawText("LUNA EXPLORER", 80f, 195f, paint)
            canvas.drawText("SEARCHABLE TEXT", 80f, 325f, paint)
            val page = document.startPage(PdfDocument.PageInfo.Builder(1100, 540, 1).create())
            page.canvas.drawBitmap(image, 0f, 0f, null)
            document.finishPage(page)
            path.outputStream().use(document::writeTo)
        } finally {
            document.close()
            image.recycle()
        }
    }
}
