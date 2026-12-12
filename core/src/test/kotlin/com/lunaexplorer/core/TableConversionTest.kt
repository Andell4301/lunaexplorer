package com.lunaexplorer.core

import com.lunaexplorer.core.TableConversionFormat.CSV
import com.lunaexplorer.core.TableConversionFormat.JSON
import com.lunaexplorer.core.TableConversionFormat.TSV
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class TableConversionTest {
    @Test fun `delimited conversions preserve separators newlines quotes and ragged rows`() {
        val csv = "\uFEFFrow,\"left,right\",\"a\tb\",\"line\r\nbreak\",\"a\"\"b\"\r\n漢字,😀,\r\n\r\n"
        val tsv = "row\tleft,right\t\"a\tb\"\t\"line\r\nbreak\"\t\"a\"\"b\"\r\n漢字\t😀\t\"\"\r\n\"\"\r\n"

        assertEquals(tsv, convert(csv, CSV, TSV))
        assertEquals("row,\"left,right\",a\tb,\"line\r\nbreak\",\"a\"\"b\"\r\n漢字,😀,\"\"\r\n\"\"\r\n",
            convert(tsv, TSV, CSV))
    }

    @Test fun `JSON preserves leading zeros multiline values and empty cells as strings`() {
        val csv = "001,\"\uFEFFhello\",\"first\nsecond\",😀,\"\"\r\nfalse\r\n"
        val json = """[["001","\uFEFFhello","first\nsecond","\ud83d\ude00",""],["false"]]"""

        assertEquals(csv, convert(json, JSON, CSV))
        val canonical = convert(csv, CSV, JSON)
        assertEquals(csv, convert(canonical, JSON, CSV))
        assertEquals("[]\n", convert("", CSV, JSON))
        assertEquals("", convert("[]", JSON, TSV))
    }

    @Test fun `invalid input fails without inventing cells or replacing text`() {
        assertThrows(IOException::class.java) { convert("\"never ends", CSV, TSV) }
        assertThrows(IOException::class.java) { convert("one,\"two\"tail", CSV, TSV) }
        assertThrows(IOException::class.java) { convert("""[["cell",123]]""", JSON, CSV) }
        assertThrows(IOException::class.java) { convert("""[["cell"],[]]""", JSON, TSV) }
        assertThrows(IOException::class.java) { convert("""[["cell"]],[]""", JSON, TSV) }
        assertThrows(IOException::class.java) {
            convertTable(byteArrayOf(0xC3.toByte(), 0x20).inputStream(), CSV, TSV, ByteArrayOutputStream())
        }
    }

    private fun convert(text: String, from: TableConversionFormat, to: TableConversionFormat): String =
        ByteArrayOutputStream().use { output ->
            convertTable(text.byteInputStream(), from, to, output)
            output.toString(Charsets.UTF_8.name())
        }
}
