package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class JsonFormattingTest {
    @Test fun `minifying preserves the order spelling and content of tokens`() {
        val input = "\uFEFF { \"z\" : [ 1e+06, -0, \"a \\n b\", true ], \"z\": {}, \"日本語\": null } \r\n"
        assertEquals("{\"z\":[1e+06,-0,\"a \\n b\",true],\"z\":{},\"日本語\":null}", format(input, pretty = false))
    }

    @Test fun `pretty printing indents populated containers and keeps empty ones together`() {
        val input = "{\"x\":[{},[],{\"quotes\":\"}\\\"[\"}],\"y\":false}"
        val expected = """
            {
              "x": [
                {},
                [],
                {
                  "quotes": "}\"["
                }
              ],
              "y": false
            }
        """.trimIndent() + "\n"
        assertEquals(expected, format(input, pretty = true))
        assertEquals("\"root value\"\n", format("\"root value\"", pretty = true))
    }

    @Test fun `invalid JSON is rejected before formatting any output`() {
        val output = ByteArrayOutputStream()
        assertThrows(JsonTreeException::class.java) { format("[0,]", pretty = true, output) }
        assertEquals(0, output.size())
    }

    private fun format(input: String, pretty: Boolean, output: ByteArrayOutputStream = ByteArrayOutputStream()): String {
        val file = Files.createTempFile("luna-json-test-", ".json")
        try {
            Files.write(file, input.toByteArray())
            Files.newByteChannel(file).use { JsonFormatting.write(it, output, pretty) }
            return output.toString(Charsets.UTF_8.name())
        } finally {
            Files.delete(file)
        }
    }
}
