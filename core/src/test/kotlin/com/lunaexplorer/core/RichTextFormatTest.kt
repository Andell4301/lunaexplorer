package com.lunaexplorer.core

import java.util.concurrent.CancellationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RichTextFormatTest {
    @Test fun `paragraphs and inline formatting retain their scope`() {
        val html = convert("""
            {\rtf1\ansi{\colortbl;\red17\green85\blue221;}
            \qc Centered\par\pard {\b Bold {\i both}} plain.
            \line\ul Underlined\ulnone\par\cf1\fs32 Colored <tag> & text.}
        """.trimIndent())

        assertTrue(html.contains("""<p style="text-align:center">Centered</p>"""))
        assertTrue(html.contains("<b>Bold </b><b><i>both</i></b> plain."))
        assertTrue(html.contains("<br><u>Underlined</u>"))
        assertTrue(html.contains("""<span style="font-size:16.0pt;color:#1155dd;">Colored &lt;tag&gt; &amp; text.</span>"""))
    }

    @Test fun `encoded Japanese and Unicode escapes survive without fallback copies`() {
        val html = convert("""{\rtf1\ansi\ansicpg932\uc2 \'93\'fa\'96\'7b \u-10179??\u-8704??.}""")

        assertTrue(html.contains("日本 😀."))
        assertFalse(html.contains("??"))
    }

    @Test fun `field instructions and embedded binary data stay out of the document`() {
        val html = convert("""{\rtf1{\field{\*\fldinst HYPERLINK "https://example.org"}{\fldrslt Example}}{\pict\bin4 {\}x} end.}""")

        assertTrue(html.contains("Example end."))
        assertFalse(html.contains("example.org"))
        assertFalse(html.contains("pict"))
    }

    @Test fun `truncated groups and invalid binary lengths fail`() {
        assertThrows(IllegalArgumentException::class.java) { convert("""{\rtf1{\b Unclosed}""") }
        assertThrows(IllegalArgumentException::class.java) { convert("""{\rtf1\bin10 xyz}""") }
    }

    @Test fun `conversion can be cancelled mid-document`() {
        var checks = 0
        val bytes = ("{\\rtf1 " + "word ".repeat(1000) + "}").toByteArray()
        assertThrows(CancellationException::class.java) {
            RichTextFormat.toHtml(bytes) {
                if (++checks == 2) throw CancellationException()
            }
        }
    }

    private fun convert(rtf: String): String = RichTextFormat.toHtml(rtf.toByteArray()).decodeToString()
}
