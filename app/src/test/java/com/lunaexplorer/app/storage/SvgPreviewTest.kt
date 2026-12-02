package com.lunaexplorer.app.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SvgPreviewTest {
    @Test fun `standalone SVG retains local references and drops external resources`() {
        val source = """<?xml version="1.0"?>
            <!DOCTYPE svg SYSTEM "https://example.invalid/svg.dtd">
            <?xml-stylesheet type="text/css" href="https://example.invalid/theme.css"?>
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 16 16">
                <defs><rect id="swatch" width="16" height="16" fill="#e32424"/></defs>
                <use xlink:href="#swatch"/>
                <image href="https://example.invalid/marker.png" width="4" height="4"/>
                <image xlink:href="file:///tmp/marker.png" width="4" height="4"/>
            </svg>
        """.trimIndent().encodeToByteArray()

        val prepared = SvgPreview.prepare(source).decodeToString()
        assertTrue(prepared.contains("#swatch"))
        assertTrue(prepared.contains("#e32424"))
        assertFalse(prepared.contains("example.invalid"))
        assertFalse(prepared.contains("file:///"))
        assertFalse(prepared.contains("DOCTYPE"))
    }

    @Test fun `a local reference cycle fails before rendering`() {
        val source = """<svg xmlns="http://www.w3.org/2000/svg">
            <defs><g id="self"><use href="#self"/></g></defs><use href="#self"/>
            </svg>""".encodeToByteArray()

        assertThrows(IllegalArgumentException::class.java) { SvgPreview.prepare(source) }
    }
}
