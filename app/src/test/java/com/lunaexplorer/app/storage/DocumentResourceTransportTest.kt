package com.lunaexplorer.app.storage

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class DocumentResourceTransportTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val origin = "http://127.0.0.1:${server.address.port}"
    private val paths = CopyOnWriteArrayList<String>()

    @After fun stop() = server.stop(0)

    @Test fun `an approved redirect requires a separate decision for its target and sends no credentials`() = runBlocking {
        val initial = "$origin/style"
        val target = "$origin/final?token=opaque"
        val receivedHeaders = CopyOnWriteArrayList<String>()
        server.createContext("/") { request ->
            request.use {
                paths += it.requestURI.toString()
                receivedHeaders += it.requestHeaders.keys.map(String::lowercase)
                if (it.requestURI.path == "/style") {
                    it.responseHeaders.add("Location", "/final?token=opaque#anchor")
                    it.responseHeaders.add("Set-Cookie", "identifier=123")
                    it.sendResponseHeaders(302, -1)
                } else {
                    val body = "body { color: blue }".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                }
            }
        }
        server.start()
        val transport = DocumentResourceTransport()
        assertEquals(DocumentResourceResult.NeedsApproval(initial), transport.fetch(initial, emptySet()))
        assertEquals(emptyList<String>(), paths)
        assertEquals(DocumentResourceResult.NeedsApproval(target), transport.fetch(initial, setOf(initial)))
        assertEquals(listOf("/style"), paths)
        val result = transport.fetch(initial, setOf(initial, target)) as DocumentResourceResult.Downloaded
        assertEquals(target, result.finalUrl)
        assertEquals("body { color: blue }", result.bytes.decodeToString())
        assertEquals(listOf("/style", "/final?token=opaque"), paths)
        assertFalse(receivedHeaders.any { it in setOf("authorization", "cookie", "proxy-authorization", "referer", "origin") })
    }

    @Test fun `bad redirect destinations and credentials fail without another request`() {
        server.createContext("/") { request ->
            request.use {
                paths += it.requestURI.path
                it.responseHeaders.add("Location", if (it.requestURI.path == "/unsafe") "file:///private/name" else "/cycle")
                it.sendResponseHeaders(302, -1)
            }
        }
        server.start()
        val transport = DocumentResourceTransport()
        val credentials = origin.replace("://", "://secret:password@")
        for (url in listOf("$origin/unsafe", "$origin/cycle", "$credentials/never")) {
            val failure = assertThrows(IOException::class.java) { runBlocking { transport.fetch(url, setOf(url)) } }
            assertFalse(failure.message.orEmpty().contains("password"))
        }
        assertEquals(listOf("/unsafe", "/cycle"), paths)
    }

    @Test fun `chunked bodies cannot exhaust the opening's shared preview budget`() {
        server.createContext("/") { request ->
            request.use {
                paths += it.requestURI.path
                val body = byteArrayOf(1, 2, 3, 4)
                it.sendResponseHeaders(200, if (it.requestURI.path == "/chunked") 0 else body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.start()
        val transport = DocumentResourceTransport(totalBytes = 7, resourceBytes = 4)
        val approved = setOf("$origin/first", "$origin/chunked", "$origin/third")
        val result = runBlocking { transport.fetch("$origin/first", approved) } as DocumentResourceResult.Downloaded
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), result.bytes)
        assertThrows(IOException::class.java) { runBlocking { transport.fetch("$origin/chunked", approved) } }
        assertThrows(IOException::class.java) { runBlocking { transport.fetch("$origin/third", approved) } }
        assertEquals(listOf("/first", "/chunked"), paths)
    }
}
