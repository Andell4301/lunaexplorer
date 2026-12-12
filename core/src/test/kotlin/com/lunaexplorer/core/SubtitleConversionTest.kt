package com.lunaexplorer.core

import com.lunaexplorer.core.SubtitleConversionFormat.SRT
import com.lunaexplorer.core.SubtitleConversionFormat.VTT
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SubtitleConversionTest {
    @Test fun `SRT to WebVTT preserves timing text whitespace and shared formatting`() {
        val srt = "\uFEFF007\r\n01:02:03,004 --> 01:02:05,601\r\n<b> café & tea <3 -->  \r\n" +
            " 😀 <i>文字</i></b>\r\n"
        val vtt = "WEBVTT\n\n007\n01:02:03.004 --> 01:02:05.601\n<b> café &amp; tea &lt;3 --&gt;  \n" +
            " 😀 <i>文字</i></b>\n\n"
        assertEquals(vtt, convert(srt, SRT, VTT))
        assertEquals("007\n01:02:03,004 --> 01:02:05,601\n<b> café &amp; tea &lt;3 --&gt;  \n" +
            " 😀 <i>文字</i></b>\n\n", convert(vtt, VTT, SRT))
    }

    @Test fun `WebVTT can omit hours and use nonnumeric identifiers`() {
        val vtt = "WEBVTT\n\nNOTE This is not displayed\n\n4\n00:01.005 --> 00:03.000\nFirst\n\n" +
            "speaker-two\n00:02.005 --> 00:03.250\n<u>Second</u>\n\n00:03.251 --> 00:04.000\nThird"
        assertEquals("4\n00:00:01,005 --> 00:00:03,000\nFirst\n\n2\n00:00:02,005 --> 00:00:03,250\n" +
            "<u>Second</u>\n\n3\n00:00:03,251 --> 00:00:04,000\nThird\n\n", convert(vtt, VTT, SRT))
    }

    @Test fun `SRT with an explicit UTF-16 BOM is converted to UTF-8`() {
        val source = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "1\r00:00:02,001 --> 00:00:03,999\rשלום 😀".toByteArray(Charsets.UTF_16LE)
        val output = ByteArrayOutputStream()
        convertSubtitle(source.inputStream(), SRT, VTT, output)
        assertEquals("WEBVTT\n\n1\n00:00:02.001 --> 00:00:03.999\nשלום 😀\n\n", output.toString(Charsets.UTF_8.name()))
    }

    @Test fun `unrepresentable styling positioning and timing are rejected`() {
        assertThrows(IOException::class.java) { convert("WEBVTT\n\nSTYLE\n::cue { color: lime; }\n", VTT, SRT) }
        for (text in listOf("line:4\nHello", "\n<v Ada>Hello</v>", "\n<00:01.100>hello", "\n<b>unclosed")) {
            assertThrows(IOException::class.java) { convert("WEBVTT\n\n00:01.000 --> 00:03.000 $text", VTT, SRT) }
        }
        assertThrows(IOException::class.java) { convert("WEBVTT\n\n00:03.000 --> 00:03.000\nHello", VTT, SRT) }
        assertThrows(IOException::class.java) {
            convert("1\n00:00:01,000 --> 00:00:03,000\n<font color=\"green\">Hello</font>", SRT, VTT)
        }
    }

    @Test fun `subtitle conversion checks for cancellation while reading`() {
        val source = "1\n00:00:01,000 --> 00:00:03,000\n" + "caption ".repeat(1000)
        var checks = 0
        assertThrows(CancellationException::class.java) {
            convertSubtitle(source.byteInputStream(), SRT, VTT, ByteArrayOutputStream()) {
                if (++checks == 4) throw CancellationException()
            }
        }
    }

    private fun convert(text: String, from: SubtitleConversionFormat, to: SubtitleConversionFormat): String =
        ByteArrayOutputStream().use {
            convertSubtitle(text.byteInputStream(), from, to, it)
            it.toString(Charsets.UTF_8.name())
        }
}
