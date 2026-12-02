package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfPageInsertionInstrumentedTest {
    @Test fun insertsRotatesAndAnnotatesBlankPageInChosenOrder() {
        val directory = ApplicationProvider.getApplicationContext<Context>().cacheDir
        val source = File.createTempFile("luna-page-original-", ".pdf", directory)
        val output = File.createTempFile("luna-page-inserted-", ".pdf", directory)
        try {
            val pdf = PdfDocument()
            try {
                pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(300, 500, 0).create()))
                pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(400, 500, 1).create()))
                source.outputStream().use(pdf::writeTo)
            } finally { pdf.close() }
            val inserted = PdfEditPage(-2, quarterTurns = 1, blank = PdfBlankPageSize(510f, 710f))
            val note = PdfEditAnnotation(-2, PdfEditKind.NOTE, PdfEditBounds(.2f, .2f, .27f, .27f), text = "Inserted page")
            val removed = note.copy(page = -1, text = "Removed page")
            val plan = PdfEditPlan(listOf(PdfEditPage(1), inserted, PdfEditPage(0)), annotations = listOf(note, removed))
            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE).use { target ->
                writeEditedPdf(ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY), PdfEditOutput(target), plan)
            }
            PdfEditFile(ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY)).use { saved ->
                assertEquals(listOf(400f, 710f, 300f), saved.info.pages.map { it.width })
                assertEquals(510f, saved.info.pages[1].height, .01f)
                assertEquals("Inserted page", saved.info.pages[1].annotations.single().comment)
            }
        } finally {
            source.delete()
            output.delete()
        }
    }
}
