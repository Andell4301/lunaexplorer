package com.lunaexplorer.app.ui

import com.lunaexplorer.app.storage.DocumentResourceTransport
import com.lunaexplorer.app.storage.ReadingDocument
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class DocumentExternalContentTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `a chapter only contacts selected addresses and asks again for redirect and stylesheet dependencies`() = runBlocking {
        val hits = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"
        val sheet = "$origin/style.css"
        val redirected = "$origin/assets/style.css"
        val nested = "$origin/assets/extra.css"
        val image = "$origin/picture.png"
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            hits += path
            try {
                if (path == "/style.css") {
                    exchange.responseHeaders.add("Location", redirected)
                    exchange.sendResponseHeaders(302, -1)
                } else {
                    val css = if (path == "/assets/style.css") """@import "extra.css";""" else "p{color:#338833}"
                    val bytes = css.toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.write(bytes)
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            val file = temp.newFile("book.epub")
            ZipOutputStream(file.outputStream()).use { archive ->
                for ((path, text) in mapOf(
                    "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""",
                    "book.opf" to """<package><manifest><item id="ch" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest>
                        <spine><itemref idref="ch"/></spine></package>""",
                    "chapter.xhtml" to """<html><head><link rel="stylesheet" href="$sheet"/></head><body><p>Sample</p><img src="$image"/></body></html>""",
                )) {
                    archive.putNextEntry(ZipEntry(path))
                    archive.write(text.toByteArray())
                    archive.closeEntry()
                }
            }
            ReadingDocument.open(file, "epub").use { book ->
                val reader = DocumentExternalContent(book, DocumentResourceTransport()::fetch)
                reader.read(0)
                assertEquals(setOf(sheet, image), reader.choices.toSet())
                assertTrue(hits.isEmpty())
                reader.decide(setOf(sheet))
                reader.read(0)
                assertEquals(listOf(redirected), reader.choices)
                assertEquals(listOf("/style.css"), hits.toList())
                reader.decide(setOf(redirected))
                reader.read(0)
                assertEquals(listOf(nested), reader.choices)
                assertEquals(listOf("/style.css", "/assets/style.css"), hits.toList())
                reader.decide(emptySet())
                reader.read(0)
                assertTrue(reader.choices.isEmpty())
                reader.review()
                reader.decide(setOf(nested))
                reader.read(0)
                assertTrue(reader.choices.isEmpty())
                assertEquals(listOf("/style.css", "/assets/style.css", "/assets/extra.css"), hits.toList())
            }
        } finally { server.stop(0) }
    }
}
