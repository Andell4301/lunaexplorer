package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.Rect
import com.lunaexplorer.app.storage.pdfworker.PDF_MERGER
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfEditReader
import com.lunaexplorer.app.storage.pdfworker.WorkerPdfMerger
import com.lunaexplorer.app.storage.pdfworker.openPdfWorker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfEditingInstrumentedTest {
    @Test fun keepsDirectAndIndirectValuesAfterTheirTemporaryWrappersClose() {
        val pdf = PDFDocument()
        try {
            pdf.newDictionary().usePdfObject(pdf::createIndirectPdfObject).usePdfObject { holder ->
                pdf.newArray().usePdfObject { array ->
                    pdf.newDictionary().usePdfObject { direct ->
                        direct.put("Value", "Direct")
                        array.appendPdfObject(direct)
                    }
                    pdf.newDictionary().usePdfObject { value ->
                        value.put("Value", "Indirect")
                        pdf.createIndirectPdfObject(value).usePdfObject(array::appendPdfObject)
                    }
                    holder.put("Values", array)
                }
                holder.get("Values").usePdfObject { array ->
                    array.get(0).usePdfObject { value -> assertEquals("Direct", value.get("Value").usePdfObject { it.asString() }) }
                    array.get(1).usePdfObject { value ->
                        assertTrue(value.isIndirect)
                        assertEquals("Indirect", value.get("Value").usePdfObject { it.asString() })
                    }
                }
            }
        } finally { pdf.destroy() }
    }

    @Test fun opensAnOrdinaryPdfForEditing() = withFiles { source, _ ->
        textPdf(source, listOf("Edit this page"))

        PdfEditFile(open(source)).use { document ->
            assertTrue(document.info.canAnnotate)
            assertTrue(document.info.canAssemble)
            assertEquals(1, document.info.pages.size)
            document.render(0, maxSide = 400).recycle()
        }
    }

    @Test fun editsNestedBookmarksAndInfoWithoutLosingExistingBookmarkActionsOrXmp() = withFiles { source, edited ->
        val xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"/>"
        writePdfObjects(source, listOf(
            "<< /Type /Catalog /Pages 2 0 R /Outlines 5 0 R /Metadata 10 0 R >>",
            "<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 400 300] >>",
            "<< /Type /Outlines /First 6 0 R /Last 8 0 R /Count 3 >>",
            "<< /Title (Chapter) /Parent 5 0 R /Next 8 0 R /First 7 0 R /Last 7 0 R /Count 1 /Dest [3 0 R /Fit] >>",
            "<< /Title (Section) /Parent 6 0 R /Dest [4 0 R /XYZ 0 100 2] >>",
            "<< /Title (External) /Parent 5 0 R /Prev 6 0 R /A << /S /URI /URI (https://example.invalid) >> /F 2 >>",
            "<< /Title (Old title) /Custom (Keep this) >>",
            "<< /Type /Metadata /Subtype /XML /Length ${xmp.length} >>\nstream\n$xmp\nendstream",
        ), info = 9)
        val original = PdfEditFile(open(source)).use { it.documentDetails() }
        assertEquals(listOf(0, 1, null), original.bookmarks.map(PdfDocumentBookmark::sourcePage))
        val chapter = original.bookmarks.first()
        val changed = original.bookmarks.map { if (it == chapter) it.copy(title = "Overview") else it } +
            PdfDocumentBookmark(-1, "New section", 0, parent = chapter.id)
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(1), PdfEditPage(0)), documentEdits = PdfDocumentEdits(
            info = mapOf(PdfInfoField.TITLE to "Updated title", PdfInfoField.AUTHOR to "Miyazaki 美咲"), bookmarks = changed)))

        PdfEditFile(open(edited)).use { document ->
            val data = document.documentDetails()
            assertEquals("Updated title", data.info[PdfInfoField.TITLE])
            assertEquals("Miyazaki 美咲", data.info[PdfInfoField.AUTHOR])
            assertTrue(data.hasXmp)
            assertEquals(listOf("Overview", "Section", "New section", "External"), data.bookmarks.map(PdfDocumentBookmark::title))
            assertEquals(listOf(1, 0, 1, null), data.bookmarks.map(PdfDocumentBookmark::sourcePage))
            assertEquals(listOf(0, 1, 1, 0), data.bookmarks.bookmarkRows().map(PdfBookmarkRow::depth))
        }
        val reopened = Document.openDocument(edited.absolutePath) as PDFDocument
        try {
            reopened.trailer.usePdfObject { trailer ->
                trailer.get("Info").usePdfObject { info -> info.get("Custom").usePdfObject { assertEquals("Keep this", it.asString()) } }
                trailer.get("Root").usePdfObject { root ->
                    root.get("Outlines").usePdfObject { tree -> tree.get("Last").usePdfObject { external ->
                        external.get("A").usePdfObject { action ->
                            action.get("URI").usePdfObject { assertEquals("https://example.invalid", it.asString()) }
                        }
                        external.get("F").usePdfObject { assertEquals(2, it.asInteger()) }
                    } }
                }
            }
        } finally { reopened.destroy() }

        rewrite(edited, source, PdfEditPlan(listOf(PdfEditPage(0), PdfEditPage(1)),
            documentEdits = PdfDocumentEdits(clearInfo = true, removeXmp = true)))
        PdfEditFile(open(source)).use { document ->
            val data = document.documentDetails()
            assertFalse(data.hasInfo)
            assertFalse(data.hasXmp)
            assertEquals(4, data.bookmarks.size)
        }
    }

    @Test fun reordersAndRotatesPagesAndKeepsStandardAnnotationsAndText() = withFiles { source, edited ->
        textPdf(source, listOf("First page"), listOf("Removed page"), listOf("Last page"))
        val area = PdfEditBounds(.1f, .25f, .4f, .4f)
        val points = listOf(PdfEditPoint(.12f, .29f), PdfEditPoint(.29f, .39f))
        val kinds = PdfEditKind.entries.filter { it != PdfEditKind.REDACTION && it != PdfEditKind.REPLACE_TEXT }
        val annotations = kinds.map { kind ->
            PdfEditAnnotation(0, kind, area, text = "Review text", points = points)
        }
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(2), PdfEditPage(0, 1)), annotations))

        PdfEditFile(open(edited)).use { document ->
            assertEquals(2, document.info.pages.size)
            val rotated = document.info.pages[1]
            assertEquals(90, rotated.rotation)
            assertEquals(400f, rotated.width, .01f)
            assertEquals(300f, rotated.height, .01f)
            assertEquals(kinds.toSet(), rotated.annotations.mapNotNull { it.kind }.toSet())
            assertTrue(rotated.annotations.any { it.kind == PdfEditKind.NOTE && it.text == "Review text" })
            val page = document.renderRegion(1, PdfEditBounds(0f, 0f, .25f, .5f), maxSide = 250)
            try {
                assertEquals(250, page.height)
                assertEquals(167, page.width)
            } finally { page.recycle() }
        }
        assertTrue(pageText(edited, 0).contains("Last page"))
        assertTrue(pageText(edited, 1).contains("First page"))
    }

    @Test fun markPropertiesAndMovementSurviveReopening() = withFiles { source, edited ->
        textPdf(source, listOf("Review this page"))
        val group = "review-group"
        val square = PdfEditAnnotation(0, PdfEditKind.RECTANGLE, PdfEditBounds(.1f, .3f, .25f, .4f),
            opacity = .4f, locked = true, groupId = group, comment = "Check this")
        val text = PdfEditAnnotation(0, PdfEditKind.FREE_TEXT, PdfEditBounds(.3f, .3f, .6f, .4f),
            width = 12f, text = "Review", groupId = group, opacity = .6f)
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(square, text)))

        val initial = PdfEditFile(open(edited)).use { it.info.pages.single().annotations.associateBy(PdfEditExistingAnnotation::kind) }
        val savedSquare = initial.getValue(PdfEditKind.RECTANGLE)
        val savedText = initial.getValue(PdfEditKind.FREE_TEXT)
        assertTrue(savedSquare.locked)
        assertFalse(savedSquare.readOnly)
        assertTrue(savedText.canMove)
        assertTrue(savedText.canRecolor)
        assertEquals(group, savedSquare.groupId)
        assertEquals(group, savedText.groupId)
        assertEquals(.4f, savedSquare.opacity, .001f)
        assertEquals("Check this", savedSquare.comment)
        assertEquals("Review", savedText.text)
        assertEquals(12f, requireNotNull(savedText.textSize), .001f)

        val move = PdfEditPoint(.05f, .15f)
        val textBounds = PdfEditBounds(savedText.bounds.left + move.x, savedText.bounds.top + move.y,
            savedText.bounds.right + move.x + .10f, savedText.bounds.bottom + move.y + .05f)
        val changes = mapOf(
            savedSquare.key to PdfEditMarkChanges(locked = false, group = PdfEditGroupChange(null),
                opacity = .8f, comment = "", move = move, color = Color.RED),
            savedText.key to PdfEditMarkChanges(group = PdfEditGroupChange(null), move = move, textBounds = textBounds,
                color = Color.BLUE),
        )
        rewrite(edited, source, PdfEditPlan(listOf(PdfEditPage(0)), annotationProperties = changes,
            annotationText = mapOf(savedText.key to "Extended review text")))
        PdfEditFile(open(source)).use { document ->
            val moved = document.info.pages.single().annotations.associateBy(PdfEditExistingAnnotation::kind)
            val movedSquare = moved.getValue(PdfEditKind.RECTANGLE)
            val movedText = moved.getValue(PdfEditKind.FREE_TEXT)
            assertFalse(movedSquare.locked)
            assertEquals(null, movedSquare.groupId)
            assertEquals(null, movedText.groupId)
            assertEquals(.8f, movedSquare.opacity, .001f)
            assertEquals(Color.RED, movedSquare.color)
            assertEquals("", movedSquare.comment)
            assertEquals("Extended review text", movedText.text)
            assertEquals(Color.BLUE, movedText.color)
            assertEquals(12f, requireNotNull(movedText.textSize), .001f)
            assertEquals(.6f, movedText.opacity, .001f)
            assertEquals(textBounds.right, movedText.bounds.right, .001f)
            assertEquals(textBounds.bottom, movedText.bounds.bottom, .001f)
            for ((before, after) in listOf(savedSquare to movedSquare, savedText to movedText)) {
                assertEquals(before.bounds.left + move.x, after.bounds.left, .001f)
                assertEquals(before.bounds.top + move.y, after.bounds.top, .001f)
            }
        }
    }

    @Test fun redactionRemovesSearchableContentAndKeepsOtherText() = withFiles { source, edited ->
        textPdf(source, listOf("Private detail", "Public detail"))
        val redaction = PdfEditAnnotation(0, PdfEditKind.REDACTION, PdfEditBounds(.12f, .1f, .8f, .23f))
        val plan = PdfEditPlan(listOf(PdfEditPage(0)), listOf(redaction))
        assertThrows(IllegalArgumentException::class.java) { rewrite(source, edited, plan) }
        rewrite(source, edited, plan.copy(applyRedactions = true))

        assertTrue(pageText(source, 0).contains("Private detail"))
        val editedText = pageText(edited, 0)
        assertFalse(editedText.contains("Private detail"))
        assertTrue(editedText.contains("Public detail"))
        PdfEditFile(open(edited)).use { document ->
            assertTrue(document.info.pages.single().annotations.none { it.kind == PdfEditKind.REDACTION })
            val image = document.render(0, maxSide = 400)
            try { assertEquals(Color.BLACK, image.getPixel(90, 70)) }
            finally { image.recycle() }
        }
    }

    @Test fun separatedTextRedactionRegionsKeepTextInTheGap() = withFiles { source, edited ->
        textPdf(source, listOf("Private first", "Keep this line", "Private last"))
        val first = PdfEditBounds(.12f, .12f, .75f, .22f)
        val last = PdfEditBounds(.12f, .88f, .75f, .99f)
        val mark = PdfEditAnnotation(0, PdfEditKind.REDACTION,
            PdfEditBounds(first.left, first.top, last.right, last.bottom), quads = listOf(first, last))
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(mark), applyRedactions = true))

        val text = pageText(edited, 0)
        assertFalse(text.contains("Private"))
        assertTrue(text.contains("Keep this line"))
    }

    @Test fun replacesPageTextAndKeepsItSearchable() = withFiles { source, edited ->
        textPdf(source, listOf("Old text", "Keep this text"))
        val line = PdfEditBounds(.12f, .12f, .6f, .22f)
        val change = PdfEditAnnotation(0, PdfEditKind.REPLACE_TEXT, line, width = 13f, text = "New text", quads = listOf(line))
        val plan = PdfEditPlan(listOf(PdfEditPage(0)), listOf(change))
        assertThrows(IllegalArgumentException::class.java) { rewrite(source, edited, plan) }
        rewrite(source, edited, plan.copy(applyRedactions = true))

        val readText = pageText(edited, 0)
        assertFalse(readText.contains("Old text"))
        assertTrue(readText.contains("New text"))
        assertTrue(readText.contains("Keep this text"))
        PdfEditFile(open(edited)).use { reopened ->
            assertTrue(reopened.info.pages.single().annotations.isEmpty())
        }
    }

    @Test fun rendersRepeatedTextReplacementPreviewsAndLeavesTheSourceUnchanged() = withFiles { source, _ ->
        textPdf(source, listOf("Old text", "Keep this text"))
        val bounds = PdfEditBounds(.12f, .12f, .6f, .22f)
        PdfEditFile(open(source)).use { reader ->
            for (text in listOf("New text", "Adjusted text")) {
                val mark = PdfEditAnnotation(0, PdfEditKind.REPLACE_TEXT, bounds, color = Color.RED,
                    width = 13f, text = text, quads = listOf(bounds))
                val preview = reader.renderPreview(0, maxSide = 420, replacedText = listOf(mark))
                try {
                    val pixels = IntArray(preview.width * preview.height)
                    preview.getPixels(pixels, 0, preview.width, 0, 0, preview.width, preview.height)
                    assertTrue(pixels.any { Color.red(it) > 180 && Color.green(it) < 80 && Color.blue(it) < 80 })
                    assertTrue(pixels.drop(preview.width * (preview.height / 3)).any {
                        Color.red(it) < 80 && Color.green(it) < 80 && Color.blue(it) < 80
                    })
                } finally { preview.recycle() }
            }
        }
        assertTrue(pageText(source, 0).contains("Old text"))
    }

    @Test fun reflowsReplacementWithinSelectedRowsAndKeepsNearbyText() = withFiles { source, edited ->
        textPdf(source, listOf("Alpha original", "Beta original", "Keep this text"))
        val first = PdfEditBounds(.12f, .12f, .7f, .22f)
        val second = PdfEditBounds(.12f, .49f, .68f, .60f)
        val change = PdfEditAnnotation(0, PdfEditKind.REPLACE_TEXT, PdfEditBounds(.12f, .12f, .7f, .60f),
            width = 13f, text = "Replacement one\nReplacement two", quads = listOf(first, second))
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(change), applyRedactions = true))

        val text = pageText(edited, 0)
        assertFalse(text.contains("original"))
        assertTrue(text.contains("Replacement one"))
        assertTrue(text.contains("Replacement two"))
        assertTrue(text.contains("Keep this text"))
    }

    @Test fun clearsPageTextWithoutAddingAnAnnotation() = withFiles { source, edited ->
        textPdf(source, listOf("Remove me", "Keep this text"))
        val line = PdfEditBounds(.12f, .12f, .7f, .22f)
        val change = PdfEditAnnotation(0, PdfEditKind.REPLACE_TEXT, line, quads = listOf(line))
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(change), applyRedactions = true))

        val text = pageText(edited, 0)
        assertFalse(text.contains("Remove me"))
        assertTrue(text.contains("Keep this text"))
        PdfEditFile(open(edited)).use { reopened -> assertTrue(reopened.info.pages.single().annotations.isEmpty()) }
    }

    @Test fun fillsAnAcroFormAndKeepsTheFieldEditable() = withFiles { source, edited ->
        writeForm(source)
        runBlocking(Dispatchers.IO) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            WorkerPdfEditReader.open(context, open(source), null).use { document ->
                val field = document.info.pages.single().fields.single()
                assertEquals(PdfEditFieldKind.TEXT, field.kind)
                assertEquals("Original", field.value)
                val plan = PdfEditPlan(listOf(PdfEditPage(0)), fields = mapOf(field.key to "Updated"))
                ParcelFileDescriptor.open(edited, ParcelFileDescriptor.MODE_READ_WRITE).use { output ->
                    document.writeTo(PdfEditOutput(output), plan) {}
                }
            }
        }

        PdfEditFile(open(edited)).use { document ->
            val filled = document.info.pages.single().fields.single()
            assertEquals("Updated", filled.value)
            assertFalse(filled.readOnly)
        }
    }

    @Test fun fillsDateCheckboxRadioAndChoiceFields() = withFiles { source, edited ->
        writeInteractiveForm(source)
        val info = PdfEditFile(open(source)).use { it.info }
        val fields = info.pages.single().fields
        val date = fields.single { it.name == "EventDate" }
        val checkbox = fields.single { it.kind == PdfEditFieldKind.CHECKBOX }
        val choice = fields.single { it.kind == PdfEditFieldKind.CHOICE }
        val second = fields.single { it.kind == PdfEditFieldKind.RADIO && it.value == "false" }
        val dateValue = formatPdfDate(java.time.LocalDate.of(2024, 2, 29), date.datePattern)
        assertEquals("29-02-2024", dateValue)
        assertEquals("false", checkbox.value)
        assertEquals(listOf("North", "South"), choice.options)

        val changes = info.updatePdfFormValue(mapOf(date.key to dateValue, checkbox.key to "true", choice.key to "South"),
            second.key, "true")
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), fields = changes))

        PdfEditFile(open(edited)).use { document ->
            val updated = document.info.pages.single().fields.associateBy(PdfEditField::key)
            assertEquals(dateValue, updated.getValue(date.key).value)
            assertEquals("true", updated.getValue(checkbox.key).value)
            assertEquals("South", updated.getValue(choice.key).value)
            assertEquals(second.key, updated.values.single { it.kind == PdfEditFieldKind.RADIO && it.value == "true" }.key)
        }
    }

    @Test fun currentXfaFormsCanBeOpenedButRejectWrites() = withFiles { source, edited ->
        writeForm(source, xfa = true)
        PdfEditFile(open(source)).use { document ->
            assertEquals(1, document.info.pages.size)
            assertFalse(document.info.canAnnotate)
            assertFalse(document.info.canAssemble)
            assertFalse(document.info.canFillForms)
        }

        val note = PdfEditAnnotation(0, PdfEditKind.NOTE, PdfEditBounds(.1f, .1f, .2f, .2f), text = "Comment")
        assertThrows(IllegalArgumentException::class.java) {
            rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(note)))
        }
        assertEquals(0L, edited.length())
    }

    @Test fun mergesPageContentAndFormAppearancesInTheChosenOrder() = withFiles { first, merged ->
        val second = File.createTempFile("luna-pdf-second-", ".pdf", first.parentFile)
        try {
            textPdf(first, listOf("First document"), listOf("Second page"))
            writeForm(second)
            val firstOriginal = first.readBytes()
            val secondOriginal = second.readBytes()

            runBlocking(Dispatchers.IO) {
                val context = ApplicationProvider.getApplicationContext<Context>()
                ParcelFileDescriptor.open(merged, ParcelFileDescriptor.MODE_READ_WRITE).use { target ->
                    WorkerPdfMerger(openPdfWorker(context, PDF_MERGER)).use { writer ->
                        writer.append(open(second)) {}
                        writer.append(open(first)) {}
                        writer.writeTo(PdfEditOutput(target)) {}
                    }
                }
            }

            assertTrue(pageText(merged, 0).contains("Original"))
            assertTrue(pageText(merged, 1).contains("First document"))
            assertTrue(pageText(merged, 2).contains("Second page"))
            PdfEditFile(open(merged)).use { document ->
                assertEquals(3, document.info.pages.size)
                assertTrue(document.info.pages.all { it.fields.isEmpty() })
            }
            assertArrayEquals(firstOriginal, first.readBytes())
            assertArrayEquals(secondOriginal, second.readBytes())
        } finally { second.delete() }
    }

    @Test fun mergingRefusesUnappliedRedactions() = withFiles { original, marked ->
        textPdf(original, listOf("Confidential text"))
        val native = Document.openDocument(original.absolutePath) as PDFDocument
        try {
            native.withPdfPage(0) { page ->
                val annotation = page.createAnnotation(PDFAnnotation.TYPE_REDACT)
                try {
                    annotation.rect = Rect(25f, 45f, 270f, 95f)
                    annotation.update()
                } finally { annotation.destroy() }
            }
            native.save(marked.absolutePath, "compress")
        } finally { native.destroy() }

        PdfMergeWriter {}.use { writer ->
            assertThrows(IllegalArgumentException::class.java) { writer.append(open(marked)) }
        }
        assertTrue(pageText(marked, 0).contains("Confidential text"))
    }

    @Test fun preservesPasswordProtectionWhenSavingAnEdit() = withFiles { source, edited ->
        val encrypted = File.createTempFile("luna-protected-", ".pdf", source.parentFile)
        try {
            textPdf(source, listOf("Protected text"))
            val document = Document.openDocument(source.absolutePath) as PDFDocument
            try { document.save(encrypted.absolutePath, "encrypt=aes-256,user-password=reader,owner-password=owner") }
            finally { document.destroy() }
            assertFalse(assertThrows(PdfEditPasswordRequired::class.java) { PdfEditFile(open(encrypted)) }.incorrect)
            assertTrue(assertThrows(PdfEditPasswordRequired::class.java) { PdfEditFile(open(encrypted), "wrong") }.incorrect)
            val note = PdfEditAnnotation(0, PdfEditKind.NOTE, PdfEditBounds(.1f, .3f, .2f, .4f), text = "Comment")
            rewrite(encrypted, edited, PdfEditPlan(listOf(PdfEditPage(0)), listOf(note)), "owner")
            assertThrows(PdfEditPasswordRequired::class.java) { PdfEditFile(open(edited)) }
            PdfEditFile(open(edited), "reader").use { reader ->
                assertEquals("Comment", reader.info.pages.single().annotations.single { it.kind == PdfEditKind.NOTE }.text)
            }
        } finally {
            encrypted.delete()
        }
    }

    @Test fun organizingAroundFormsPreservesTheSurvivingFields() = withFiles { source, edited ->
        writePdfObjects(source, listOf(
            "<< /Type /Catalog /Pages 2 0 R /Lang (en-US) /AcroForm << /Fields [5 0 R 7 0 R] /DR << /Font << /Helv 4 0 R >> >> /DA (/Helv 10 Tf 0 g) >> >>",
            "<< /Type /Pages /Count 2 /Kids [3 0 R 6 0 R] /MediaBox [0 0 300 400] >>",
            "<< /Type /Page /Parent 2 0 R /Annots [5 0 R] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Type /Annot /Subtype /Widget /FT /Tx /T (Removed) /V (First) /Rect [30 200 230 230] /P 3 0 R /F 4 >>",
            "<< /Type /Page /Parent 2 0 R /Annots [7 0 R] >>",
            "<< /Type /Annot /Subtype /Widget /FT /Tx /T (Remaining) /V (Second) /Rect [30 200 230 230] /P 6 0 R /F 4 >>",
        ))
        val blank = PdfEditPage(-1, blank = PdfBlankPageSize(420f, 510f))
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(1), blank, PdfEditPage(0))))
        PdfEditFile(open(edited)).use { document ->
            assertEquals(listOf(300f, 420f, 300f), document.info.pages.map { it.width })
            assertEquals(listOf("Remaining", "Removed"), document.info.pages.flatMap { it.fields }.map { it.name })
        }
        rewrite(source, edited, PdfEditPlan(listOf(PdfEditPage(1)), fields = mapOf(PdfEditItemKey(1, 0) to "Retained")))
        PdfEditFile(open(edited)).use { document ->
            assertEquals("Retained", document.info.pages.single().fields.single().value)
        }
        val native = Document.openDocument(edited.absolutePath) as PDFDocument
        try {
            native.trailer.usePdfObject { trailer -> trailer.get("Root").usePdfObject { catalog ->
                assertEquals("en-US", catalog.get("Lang").usePdfObject { it.asString() })
                val fields = catalog.get("AcroForm").usePdfObject { form -> form.get("Fields").usePdfObject { it.size() } }
                assertEquals(1, fields)
            } }
        } finally { native.destroy() }
    }

    private fun rewrite(input: File, output: File, plan: PdfEditPlan, password: String? = null) {
        ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_WRITE).use { target ->
            writeEditedPdf(open(input), PdfEditOutput(target), plan, password)
        }
    }

    private fun pageText(file: File, index: Int): String {
        val document = Document.openDocument(file.absolutePath) as PDFDocument
        try {
            return document.withPdfPage(index) { page ->
                val text = page.toStructuredText()
                try { text.asText() }
                finally { text.destroy() }
            }
        } finally {
            document.destroy()
        }
    }

    private fun textPdf(file: File, vararg pages: List<String>) {
        val document = PdfDocument()
        val paint = Paint().apply { textSize = 20f }
        try {
            pages.forEachIndexed { index, lines ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(300, 400, index + 1).create())
                lines.forEachIndexed { line, value -> page.canvas.drawText(value, 40f, 80f + line * 150f, paint) }
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
    }

    private fun writeForm(file: File, xfa: Boolean = false) {
        val xfaEntry = if (xfa) " /XFA 6 0 R" else ""
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [5 0 R] /DR << /Font << /Helv 4 0 R >> >> /DA (/Helv 10 Tf 0 g)$xfaEntry >> >>",
            "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Annots [5 0 R] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Type /Annot /Subtype /Widget /FT /Tx /T (Name) /V (Original) /Rect [30 200 230 230] /P 3 0 R /F 4 >>",
        ) + if (xfa) {
            val xml = "<xdp:xdp xmlns:xdp=\"http://ns.adobe.com/xdp/\"><template xmlns=\"http://www.xfa.org/schema/xfa-template/2.8/\"/></xdp:xdp>"
            listOf("<< /Length ${xml.length} >>\nstream\n$xml\nendstream")
        } else emptyList()
        writePdfObjects(file, objects)
    }

    private fun writeInteractiveForm(file: File) {
        val checked = "0 0 20 20 re f\n"
        val dateAction = "AFDate_FormatEx(\"dd-mm-yyyy\");"
        val date = "/AA << /F << /S /JavaScript /JS ($dateAction) >> >>"
        writePdfObjects(file, listOf(
            "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [5 0 R 6 0 R 7 0 R 10 0 R] /DR << /Font << /Helv 4 0 R >> >> /DA (/Helv 10 Tf 0 g) >> >>",
            "<< /Type /Pages /Count 1 /Kids [3 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Annots [5 0 R 6 0 R 8 0 R 9 0 R 10 0 R] >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Type /Annot /Subtype /Widget /FT /Tx /T (EventDate) /V () /Rect [30 200 230 230] /P 3 0 R /F 4 $date >>",
            "<< /Type /Annot /Subtype /Widget /FT /Btn /T (Agreed) /V /Off /AS /Off /Rect [30 150 50 170] /P 3 0 R /F 4 /AP << /N << /Off 11 0 R /Yes 12 0 R >> >> >>",
            "<< /FT /Btn /Ff 49152 /T (Options) /V /First /Kids [8 0 R 9 0 R] >>",
            "<< /Type /Annot /Subtype /Widget /Parent 7 0 R /AS /First /Rect [30 110 50 130] /P 3 0 R /F 4 /AP << /N << /Off 11 0 R /First 12 0 R >> >> >>",
            "<< /Type /Annot /Subtype /Widget /Parent 7 0 R /AS /Off /Rect [70 110 90 130] /P 3 0 R /F 4 /AP << /N << /Off 11 0 R /Second 12 0 R >> >> >>",
            "<< /Type /Annot /Subtype /Widget /FT /Ch /Ff 131072 /T (Region) /V (North) /Opt [(North) (South)] /Rect [30 60 230 90] /P 3 0 R /F 4 >>",
            "<< /Type /XObject /Subtype /Form /BBox [0 0 20 20] /Length 0 >>\nstream\nendstream",
            "<< /Type /XObject /Subtype /Form /BBox [0 0 20 20] /Length ${checked.length} >>\nstream\n${checked}endstream",
        ))
    }

    private fun writePdfObjects(file: File, objects: List<String>, info: Int? = null) {
        val pdf = StringBuilder("%PDF-1.7\n")
        val offsets = objects.mapIndexed { index, body ->
            pdf.length.also { pdf.append("${index + 1} 0 obj\n$body\nendobj\n") }
        }
        val xref = pdf.length
        pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
        for (offset in offsets) pdf.append(offset.toString().padStart(10, '0')).append(" 00000 n \n")
        val infoEntry = info?.let { " /Info $it 0 R" }.orEmpty()
        pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R$infoEntry >>\nstartxref\n$xref\n%%EOF\n")
        file.writeText(pdf.toString(), Charsets.US_ASCII)
    }

    private fun open(file: File) = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun withFiles(block: (File, File) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File.createTempFile("luna-pdf-source-", ".pdf", context.cacheDir)
        val output = File.createTempFile("luna-pdf-edited-", ".pdf", context.cacheDir)
        try { block(source, output) }
        finally {
            source.delete()
            output.delete()
        }
    }
}
