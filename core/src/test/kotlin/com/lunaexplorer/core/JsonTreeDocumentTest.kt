package com.lunaexplorer.core

import java.nio.file.Files
import kotlin.io.path.deleteExisting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonTreeDocumentTest {
    @Test fun `browses immediate children without losing duplicate keys or numeric precision`() = withJson(
        """{"a":[{"nested":[1,2,3]},9007199254740993.01,true,null,"雪"],"b":{},"b":[]}""",
    ) { document ->
        val root = document.root
        assertEquals(JsonTreeKind.OBJECT, root.kind)
        assertEquals(3, root.childCount)
        val nodes = document.children(root, 0, 3)
        assertEquals(listOf("a", "b", "b"), nodes.map { it.key })
        assertEquals(listOf(5, 0, 0), nodes.map { it.childCount })
        assertEquals(listOf("9007199254740993.01", "true", "null", "\"雪\""),
            document.children(nodes.first(), 1, 8).map { it.preview })
        assertEquals("{\"nested\":[1,2,3]}", document.value(document.children(nodes.first(), 0, 1).single()))
        assertNull(document.value(root, limit = 4))
        assertNull(document.resolve("/b"))
    }

    @Test fun `walks to a distant window in a broad array and bounds returned text`() = withJson(
        (0 until 5000).joinToString(separator = ",", prefix = "[", postfix = "]") { "[$it]" },
    ) { document ->
        assertEquals(5000, document.root.childCount)
        val last = document.children(document.root, 4998, 20)
        assertEquals(listOf(4998, 4999), last.map { it.index })
        assertEquals("4999", document.children(last.last(), 0, 10).single().preview)
        assertTrue(document.children(document.root, 5000, 20).isEmpty())
    }

    @Test fun `preorder pages carry paths and subtree sizes across branching nodes`() = withJson(
        """[{"a":[1,2],"b":{}},[],3]""",
    ) { document ->
        assertEquals(8, document.root.subtreeCount)
        val first = document.preorder(0, 3)
        val rest = document.preorder(3, 9)
        val rows = first + rest
        assertEquals(listOf("", "/0", "/0/a", "/0/a/0", "/0/a/1", "/0/b", "/1", "/2"),
            rows.map { document.pointer(it.ancestors + it.node) })
        assertEquals((0..7).toList(), rows.map { it.node.preorderIndex })
        assertEquals(listOf(8, 5, 3, 1, 1, 1, 1, 1), rows.map { it.node.subtreeCount })
        assertEquals(4, document.resolve("/0/a/1")?.node?.preorderIndex)
        assertEquals(7, document.find("3").matches.single().node.preorderIndex)
        assertTrue(document.preorder(8, 5).isEmpty())
    }

    @Test fun `preorder seeks into wide and nested branches with consistent lookup ordinals`() = withJson(
        (0 until 5000).joinToString(separator = ",", prefix = "[", postfix = "]") { """{"cells":[$it,${-it}]}""" },
    ) { document ->
        val last = document.children(document.root, 4999, 1).single()
        assertEquals(19_997, last.preorderIndex)
        assertEquals(4, last.subtreeCount)
        val lastValue = document.resolve("/4999/cells/1")!!
        val page = document.preorder(19_999, 10)
        assertEquals(listOf(19_999, 20_000), page.map { it.node.preorderIndex })
        assertEquals(listOf("4999", "-4999"), page.map { it.node.preview })
        assertEquals(lastValue.node.offset, page.last().node.offset)
        val nextSearch = document.find("4999", afterOffset = document.resolve("/4998")!!.node.offset)
        assertEquals(page.map { it.node.preorderIndex }, nextSearch.matches.map { it.node.preorderIndex })
    }

    @Test fun `searches decoded keys and long values and returns paths that can be reopened`() = withJson(
        """{"~a/b":[{"\u96ea":"${"界".repeat(50_000)}\uD83D\uDE00nEeDlE"},{"needle":false}],"":1}""",
    ) { document ->
        val match = document.find("😀needle").matches.single()
        assertEquals("雪", match.node.key)
        assertTrue(match.node.preview.length < 1000)
        assertEquals("/~0a~1b/0/雪", document.pointer(match.ancestors + match.node))
        assertEquals(match.node.offset, document.resolve("/~0a~1b/0/雪")?.node?.offset)
        assertEquals("1", document.resolve("/")?.node?.preview)
        assertNull(document.resolve("/~2a/00"))
        val limited = document.find("needle", limit = 1)
        assertTrue(limited.hasMore)
        assertEquals(1, limited.matches.size)
        assertFalse(document.find("not present").hasMore)
    }

    @Test fun `reports malformed input with its error byte`() {
        for (source in listOf("", "[0,]", "{\"a\":01}", "\"\\q\"", "true false", "[1e+]", "\"a\nb\"")) {
            val error = assertThrows(JsonTreeException::class.java) { withJson(source) {} }
            assertTrue(error.offset in 0..source.toByteArray().size.toLong())
        }
    }

    @Test fun `find continues past previous hits across distant nested and flat values`() = withJson(
        (0 until 5000).joinToString(separator = ",", prefix = "[", postfix = "]") {
            when (it) {
                123 -> "\"needle\""
                456 -> """{"needle":"needle"}"""
                4890 -> """{"a":["needle","needle"]}"""
                else -> """{"other":0}"""
            }
        },
    ) { document ->
        val first = document.find("needle", limit = 2)
        assertTrue(first.hasMore)
        assertEquals(listOf("/123", "/456/needle"), first.matches.map { document.pointer(it.ancestors + it.node) })
        val second = document.find("needle", limit = 2, afterOffset = first.matches.last().node.offset)
        assertEquals(listOf("/4890/a/0", "/4890/a/1"), second.matches.map { document.pointer(it.ancestors + it.node) })
        assertFalse(second.hasMore)
        assertTrue(document.find("needle", afterOffset = second.matches.last().node.offset).matches.isEmpty())
    }

    @Test fun `long keys resolve without producing an unbounded copy path`() {
        val key = "/".repeat(4000)
        withJson("{\"$key\":".repeat(9) + "0" + "}".repeat(9)) { document ->
            val match = document.resolve(("/" + "~1".repeat(4000)).repeat(9))!!
            assertTrue(match.node.keyTruncated)
            assertEquals("0", match.node.preview)
            assertNull(document.pointer(match.ancestors + match.node))
        }
    }

    @Test fun `accepts BOM and handles deep documents without recursive parsing`() = withJson(
        "\uFEFF" + "[".repeat(1000) + "0" + "]".repeat(1000),
    ) { document ->
        val match = document.find("0").matches.single()
        assertEquals(1000, match.ancestors.size)
        assertEquals("/0".repeat(1000), document.pointer(match.ancestors + match.node))
    }

    private fun withJson(source: String, use: (JsonTreeDocument) -> Unit) {
        val file = Files.createTempFile("luna-json", ".json")
        try {
            Files.write(file, source.toByteArray())
            Files.newByteChannel(file).use { use(JsonTreeDocument.open(it)) }
        } finally {
            file.deleteExisting()
        }
    }
}
