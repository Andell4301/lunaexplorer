package com.lunaexplorer.app.ui

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 31)
class PdfFindInstrumentedTest {
    @Test fun findsSeparateMatchesWithPageCoordinatesInAMemoryFile() = runBlocking {
        withContext(Dispatchers.IO) {
            val fd = Os.memfd_create("pdf-find-test", OsConstants.MFD_CLOEXEC)
            val descriptor = try {
                val document = PdfDocument()
                try {
                    val paint = Paint().apply { textSize = 20f }
                    val first = document.startPage(PdfDocument.PageInfo.Builder(300, 400, 1).create())
                    first.canvas.drawText("other text", 40f, 80f, paint)
                    document.finishPage(first)
                    val second = document.startPage(PdfDocument.PageInfo.Builder(300, 400, 2).create())
                    second.canvas.drawText("needle", 40f, 80f, paint)
                    second.canvas.drawText("needle", 120f, 220f, paint)
                    document.finishPage(second)
                    ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd)).use(document::writeTo)
                } finally { document.close() }
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
                ParcelFileDescriptor.dup(fd)
            } finally { Os.close(fd) }

            PdfReadingFile(descriptor).use { reader ->
                assumeTrue(reader.canFindText)
                assertTrue(reader.findOnPage(0, "needle").isEmpty())
                val matches = reader.findOnPage(1, "needle")
                assertEquals(listOf(1, 1), matches.map { it.page })
                val first = matches[0].bounds.single()
                val second = matches[1].bounds.single()
                assertTrue(first.left in 39f..43f && first.center.y in 60f..80f)
                assertTrue(second.left in 119f..123f && second.center.y in 200f..220f)
                assertEquals(300, reader.render(1).width)
            }
        }
    }
}
