package com.lunaexplorer.app.ui

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfDetailInstrumentedTest {
    @Test fun rendersTheRequestedPageRegionAtDetailResolution() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = File.createTempFile("pdf-detail", ".pdf", context.cacheDir)
        try {
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(120, 80, 1).create())
                val paint = Paint().apply { color = Color.RED }
                page.canvas.drawRect(0f, 0f, 60f, 80f, paint)
                paint.color = Color.BLUE
                page.canvas.drawRect(60f, 0f, 120f, 80f, paint)
                document.finishPage(page)
                path.outputStream().use(document::writeTo)
            } finally { document.close() }
            openWorkerPdfReader(context, ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                val grid = IntSize(1200, 800)
                val left = pdf.renderTile(0, grid, IntRect(100, 200, 500, 600), 2) {}.asAndroidBitmap()
                val right = pdf.renderTile(0, grid, IntRect(700, 200, 1100, 600), 2) {}.asAndroidBitmap()
                try {
                    assertEquals(200, left.width)
                    assertEquals(200, right.height)
                    assertEquals(Color.RED, left.getPixel(100, 100))
                    assertEquals(Color.BLUE, right.getPixel(100, 100))
                } finally {
                    left.recycle()
                    right.recycle()
                }
            }
        } finally {
            path.delete()
        }
        Unit
    }
}
