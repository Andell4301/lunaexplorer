package com.lunaexplorer.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfReplacementLayoutTest {
    private val first = PdfEditBounds(.12f, .1f, .63f, .26f)
    private val second = PdfEditBounds(.05f, .28f, .93f, .46f)

    @Test fun `reflow keeps each fragment within the corresponding selected line`() {
        val layout = fitPdfReplacement("alpha beta gamma", listOf(first, second), 100f, 100f, 10f, advance = { .5f })

        assertEquals(10f, layout.fontSize, .01f)
        assertEquals(listOf(PdfReplacementLine(first, "alpha"), PdfReplacementLine(second, "beta gamma")), layout.lines)
    }

    @Test fun `explicit line breaks preserve the selected row positions`() {
        val third = second.copy(top = .5f, bottom = .66f)
        val layout = fitPdfReplacement("one\r\n\r\nthree", listOf(first, second, third), 100f, 100f, 10f, advance = { .5f })

        assertEquals(listOf(PdfReplacementLine(first, "one"), PdfReplacementLine(third, "three")), layout.lines)
    }

    @Test fun `long replacement shrinks within a row and rejects text that cannot fit`() {
        val layout = fitPdfReplacement("abcdefghijklmn", listOf(first), 100f, 100f, 10f, advance = { .5f })
        assertTrue(layout.fontSize in 6.9f..7.0f)
        assertThrows(IllegalArgumentException::class.java) {
            fitPdfReplacement("unbreakable".repeat(12), listOf(first), 100f, 100f, 10f, advance = { .5f })
        }
    }

    @Test fun `clearing selected text generates no replacement fragments`() {
        val layout = fitPdfReplacement("", listOf(first, second), 100f, 100f, 10f, advance = { 0f })
        assertTrue(layout.lines.isEmpty())
    }
}
