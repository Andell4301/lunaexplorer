package com.lunaexplorer.app.storage

import android.app.Application
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificate
import com.lunaexplorer.app.storage.cryptomator.WebDavCertificateException
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsIdentity
import com.lunaexplorer.app.storage.cryptomator.WebDavTlsServer
import com.lunaexplorer.app.storage.webdav.WebDavAccount
import com.lunaexplorer.app.storage.webdav.WebDavLogin
import com.lunaexplorer.app.storage.webdav.WebDavStorageProvider
import com.lunaexplorer.app.storage.webdav.WebDavTlsFailure
import com.lunaexplorer.app.storage.webdav.scope
import com.lunaexplorer.core.StorageException
import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDavStorageTlsTest {
    private val authorization = Credentials.basic("reader", "app-password")

    @Test fun `a WebDAV review authorizes browsing and downloads only until approval is forgotten`() {
        val identity = WebDavTlsIdentity()
        WebDavTlsServer(identity, handle = ::respond).use { server ->
            val account = WebDavAccount(url = server.url, username = "reader")
            val login = WebDavLogin(account.scope(), "app-password")
            var approval: WebDavCertificate? = null
            val provider = WebDavStorageProvider({ listOf(account) }, { login }, certificateFor = { origin ->
                approval?.takeIf { it.origin == origin }
            })
            val root = runBlocking { provider.roots().single().ref }
            val failed = assertThrows(StorageException::class.java) { runBlocking { provider.stat(root) } }
            assertTrue(failed.cause is WebDavTlsFailure)
            assertTrue(server.requests.isEmpty())

            val presented = assertThrows(WebDavCertificateException::class.java) {
                runBlocking { provider.probe(root) }
            }.certificate
            assertEquals(server.origin, presented.origin)
            assertTrue(presented.matches(identity.certificate))
            assertTrue(server.requests.isEmpty())

            runBlocking { provider.probe(account, login, approval = presented) }
            approval = presented
            runBlocking {
                assertTrue(provider.stat(root).directory)
                val file = provider.list(root).toList().flatten().single()
                assertEquals("notes.txt", file.name)
                assertEquals("notes", provider.openRead(file.ref).use { it.readBytes().decodeToString() })
            }
            assertEquals(listOf("PROPFIND", "PROPFIND", "PROPFIND", "GET").map { it to authorization }, server.requests)

            approval = null
            provider.invalidateApprovals()
            val afterForget = assertThrows(StorageException::class.java) { runBlocking { provider.stat(root) } }
            assertTrue(afterForget.cause is WebDavTlsFailure)
            assertEquals(4, server.requests.size)
        }
    }

    @Test fun `ordinary WebDAV rejects approvals for another port and certificates renewed with the same key`() {
        val identity = WebDavTlsIdentity()
        val (port, approval) = WebDavTlsServer(identity, handle = ::respond).use { server ->
            val account = WebDavAccount(url = server.url, username = "reader")
            val login = WebDavLogin(account.scope(), "app-password")
            val provider = WebDavStorageProvider({ listOf(account) }, { login })
            val presented = assertThrows(WebDavCertificateException::class.java) {
                runBlocking { provider.probe(account, login) }
            }.certificate
            WebDavTlsServer(identity, handle = ::respond).use { otherPort ->
                val other = account.copy(url = otherPort.url)
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { provider.probe(other, WebDavLogin(other.scope(), "app-password"), presented) }
                }
                assertTrue(otherPort.requests.isEmpty())
                assertEquals(0, otherPort.handshakes.get())
            }
            server.port to presented
        }
        WebDavTlsServer(WebDavTlsIdentity(identity.keys), port, handle = ::respond).use { replacement ->
            val account = WebDavAccount(url = replacement.url, username = "reader")
            val login = WebDavLogin(account.scope(), "app-password")
            val provider = WebDavStorageProvider({ listOf(account) }, { login }, certificateFor = { origin ->
                approval.takeIf { it.origin == origin }
            })
            val root = runBlocking { provider.roots().single().ref }
            val failure = assertThrows(StorageException::class.java) { runBlocking { provider.stat(root) } }
            assertEquals("WebDAV server certificate changed", failure.message)
            assertTrue(replacement.handshakes.get() > 0)
            assertTrue(replacement.requests.isEmpty())
        }
    }

    private fun respond(exchange: HttpExchange) {
        if (exchange.requestMethod == "GET") {
            val payload = "notes".encodeToByteArray()
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.write(payload)
            return
        }
        fun entry(path: String, type: String) = """<response><href>$path</href><propstat>
            <prop><resourcetype>$type</resourcetype></prop><status>HTTP/1.1 200 OK</status>
            </propstat></response>"""
        val folder = entry("/vault/", "<collection/>")
        val file = entry("/vault/notes.txt", "")
        val children = if (exchange.requestHeaders.getFirst("Depth") == "1") file else ""
        val payload = """<multistatus xmlns="DAV:">$folder$children</multistatus>""".encodeToByteArray()
        exchange.sendResponseHeaders(207, payload.size.toLong())
        exchange.responseBody.write(payload)
    }
}
