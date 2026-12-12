package com.lunaexplorer.core

import java.io.ByteArrayOutputStream
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.io.path.deleteExisting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonValueEditTest {
    @Test fun `replaces the selected duplicate value without rewriting neighboring bytes`() {
        val before = "\uFEFF{\r\n  \"duplicate\":1e01, \"duplicate\" : \"雪\",\r\n \"escaped\":\"\\u0061\"\r\n}\r\n"
        val replacement = "[null, 9007199254740993, \"😀\"]"
        withJson(before) { channel ->
            val document = JsonTreeDocument.open(channel)
            val duplicate = document.children(document.root, 1, 1).single()
            val output = ByteArrayOutputStream()
            val copiedSource = JsonValueEdit.write(channel, output, duplicate, document.value(duplicate)!!, replacement)
            assertEquals(before.replace("\"雪\"", replacement), output.utf8())
            assertEquals(before.toByteArray().size.toLong(), document.byteCount)
            assertEquals(before.sha256(), document.sha256)
            assertEquals(document.sha256, copiedSource)
        }
    }

    @Test fun `replacing the root retains the byte order mark and surrounding whitespace`() {
        withJson("\uFEFF \ttrue\r\n") { channel ->
            val root = JsonTreeDocument.open(channel).root
            val output = ByteArrayOutputStream()
            JsonValueEdit.write(channel, output, root, "true", "null")
            assertEquals("\uFEFF \tnull\r\n", output.utf8())
        }
    }

    @Test fun `a stale value is rejected before writing any output`() {
        withJson("[true, \"before\"]") { channel ->
            val document = JsonTreeDocument.open(channel)
            val output = ByteArrayOutputStream()
            val error = assertThrows(StorageException::class.java) {
                JsonValueEdit.write(channel, output, document.resolve("/1")!!.node, "\"differ\"", "false")
            }
            assertEquals(StorageError.CONFLICT, error.reason)
            assertEquals(0, output.size())
        }
    }

    @Test fun `digest includes unchanged spans even beyond the selected value and read buffer`() {
        val before = "[0,\"${"a".repeat(100_000)}old\"]\r\n"
        val changed = before.replace("old", "new")
        withJson(before) { original ->
            val document = JsonTreeDocument.open(original)
            val node = document.resolve("/0")!!.node
            assertEquals(before.sha256(), document.sha256)
            withJson(changed) { current ->
                val output = ByteArrayOutputStream()
                val copiedSource = JsonValueEdit.write(current, output, node, "0", "1")
                assertEquals(changed.sha256(), copiedSource)
                assertTrue(document.sha256 != copiedSource)
            }
        }
    }

    @Test fun `requires one bounded JSON fragment and rejects a byte order mark or unpaired surrogate`() {
        for (bad in listOf("", "1 2", "\uFEFFnull", "[0,]", "{\"x\":01}", "\"${0xd800.toChar()}\"",
            "\"${"é".repeat(JsonValueEdit.MAX_VALUE_BYTES / 2)}\"")) {
            assertThrows(IllegalArgumentException::class.java) { JsonValueEdit.validate(bad) }
        }
        JsonValueEdit.validate(" {\"x\":null} \n")
        JsonValueEdit.validate("\"\\uD800\"")
    }

    @Test fun `stream copy cooperates with cancellation on a large unchanged prefix`() {
        val source = "[\"${"a".repeat(512 * 1024)}\",0]"
        withJson(source) { channel ->
            val document = JsonTreeDocument.open(channel)
            val output = ByteArrayOutputStream()
            val node = document.resolve("/1")!!.node
            val cancelled = IllegalStateException("Stop")
            val error = assertThrows(IllegalStateException::class.java) {
                JsonValueEdit.write(channel, output, node, "0", "1234") {
                    if (output.size() >= 64 * 1024) throw cancelled
                }
            }
            assertTrue(error === cancelled)
            assertEquals(source.take(output.size()), output.utf8())
        }
    }

    private fun ByteArrayOutputStream.utf8(): String = toByteArray().toString(Charsets.UTF_8)

    private fun String.sha256(): String = MessageDigest.getInstance("SHA-256").digest(toByteArray()).toHexString()

    private fun withJson(source: String, use: (SeekableByteChannel) -> Unit) {
        val file = Files.createTempFile("luna-json-edit", ".json")
        try {
            Files.write(file, source.toByteArray())
            Files.newByteChannel(file).use(use)
            assertEquals(source, Files.readString(file))
        } finally {
            file.deleteExisting()
        }
    }
}
