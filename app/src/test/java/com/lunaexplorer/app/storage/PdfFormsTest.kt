package com.lunaexplorer.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class PdfFormsTest {
    @Test fun `declared date formats preserve field order and separators`() {
        val selected = LocalDate.of(2024, 2, 29)
        val pattern = declaredPdfDatePattern("AFDate_FormatEx('dd-mmm-yyyy');")
        assertEquals("29-Feb-2024", formatPdfDate(selected, pattern))
        assertEquals(selected, parsePdfDate("29-Feb-2024", pattern))
        assertEquals("02.29.24", formatPdfDate(selected, declaredPdfDatePattern("AFDate_KeystrokeEx(\"mm.dd.yy\");")))
        assertEquals(LocalDate.of(1998, 2, 28), parsePdfDate("02/28/98", "mm/dd/yy"))
    }

    @Test fun `date shortcuts keep existing date formats and reject invalid dates`() {
        assertEquals("2024-02-29", formatPdfDate(LocalDate.of(2024, 2, 29), null))
        assertEquals("d/m/yyyy", existingPdfDatePattern("29/2/2024"))
        assertNull(parsePdfDate("02/29/2025", "mm/dd/yyyy"))
        assertNull(declaredPdfDatePattern("AFDate_FormatEx('invalid');"))
        assertTrue(pdfDateFieldName("EventDate"))
        assertTrue(pdfDateFieldName("DOB"))
        assertFalse(pdfDateFieldName("Update name"))
    }

    @Test fun `a radio group saves only the last selected option across pages`() {
        val first = button(0, "First", true, PdfEditFieldKind.RADIO)
        val second = button(1, "Second", false, PdfEditFieldKind.RADIO)
        val third = button(2, "Third", false, PdfEditFieldKind.RADIO)
        val doc = form(first, second, third)

        val secondOn = doc.updatePdfFormValue(emptyMap(), second.key, "true")
        val thirdOn = doc.updatePdfFormValue(secondOn, third.key, "true")
        assertEquals(mapOf(third.key to "true"), thirdOn)
        assertEquals(mapOf(first.key to "false", second.key to "false", third.key to "true"), doc.pdfFormFieldValues(thirdOn))
        assertEquals(thirdOn, doc.pdfFormChangesForPage(first.key.page, thirdOn))
        assertTrue(doc.updatePdfFormValue(thirdOn, first.key, "true").isEmpty())
    }

    @Test fun `checkbox widgets sharing a field display the same selection`() {
        val first = button(0, "Yes", false, PdfEditFieldKind.CHECKBOX)
        val second = button(1, "Yes", false, PdfEditFieldKind.CHECKBOX)
        val doc = form(first, second)
        val checked = doc.updatePdfFormValue(emptyMap(), second.key, "true")

        assertEquals(mapOf(second.key to "true"), checked)
        assertEquals(mapOf(first.key to "true", second.key to "true"), doc.pdfFormFieldValues(checked))
        assertTrue(doc.updatePdfFormValue(checked, first.key, "false").isEmpty())
    }

    private fun button(page: Int, option: String, checked: Boolean, kind: PdfEditFieldKind) = PdfEditField(
        PdfEditItemKey(page, 0), kind, PdfEditBounds(.2f, .2f, .3f, .3f), "Options", checked.toString(),
        emptyList(), readOnly = false, button = PdfEditButton(1, option),
    )

    private fun form(vararg fields: PdfEditField) = PdfEditDocument(fields.map {
        PdfEditPageInfo(400f, 600f, 0, emptyList(), listOf(it))
    }, canAnnotate = true, canAssemble = true, canFillForms = true, blockedReason = null)
}
