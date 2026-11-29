package com.lunaexplorer.app.storage.cryptomator

import java.io.IOException
import java.security.MessageDigest
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.bouncycastle.asn1.x509.GeneralName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebDavCertificateTest {
    @get:Rule val temporary = TemporaryFolder()
    private val auth = Credentials.basic("test-user", "test-password")

    private fun connect(server: WebDavTlsServer, approved: WebDavCertificate? = null) =
        RemoteVaultConnection.WebDav(server.url, "test-user", "test-password", approved)
            .openStore(temporary.root).use { it.stat("vault.cryptomator") }

    private fun connect(server: WebDavTlsServer, trusted: OkHttpClient, approved: WebDavCertificate? = null): CipherEntry? {
        val folder = server.url.toHttpUrl()
        return WebDavVaultStore(folder, "test-user", "test-password", temporary.root, webDavHttpClient(folder, approved, trusted))
            .use { it.stat("vault.cryptomator") }
    }

    @Test fun `WebDAV sends credentials to a self-signed server only after approval and asks again on the next unlock`() {
        val identity = WebDavTlsIdentity()
        WebDavTlsServer(identity).use { server ->
            val challenge = assertThrows(WebDavCertificateException::class.java) { connect(server) }.certificate
            assertTrue(server.requests.isEmpty())
            assertEquals(server.origin, challenge.origin)
            val digest = MessageDigest.getInstance("SHA-256").digest(identity.certificate.encoded)
            assertEquals(digest.joinToString(":") { "%02X".format(it) }, challenge.sha256)
            assertNull(connect(server, challenge))
            assertEquals(listOf("PROPFIND" to auth), server.requests)
            assertThrows(WebDavCertificateException::class.java) { connect(server) }
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun `a normally trusted WebDAV server opens without approval`() {
        val identity = WebDavTlsIdentity()
        WebDavTlsServer(identity).use { server ->
            assertNull(connect(server, identity.trustedClient()))
            assertEquals(listOf("PROPFIND" to auth), server.requests)
        }
    }

    @Test fun `a trusted certificate for the wrong name still requires approval`() {
        val identity = WebDavTlsIdentity(name = GeneralName(GeneralName.dNSName, "different.example"))
        val trusted = identity.trustedClient()
        WebDavTlsServer(identity).use { server ->
            val challenge = assertThrows(WebDavCertificateException::class.java) { connect(server, trusted) }.certificate
            assertTrue(server.requests.isEmpty())
            assertNull(connect(server, trusted, challenge))
            assertEquals(listOf("PROPFIND" to auth), server.requests)
        }
    }

    @Test fun `a certificate approved on one port cannot authorize the same server certificate on another port`() {
        val identity = WebDavTlsIdentity()
        WebDavTlsServer(identity).use { first ->
            val approved = assertThrows(WebDavCertificateException::class.java) { connect(first) }.certificate
            WebDavTlsServer(identity).use { second ->
                assertThrows(IllegalArgumentException::class.java) { connect(second, approved) }
                assertTrue(second.requests.isEmpty())
            }
        }
    }

    @Test fun `renewing a certificate with the same key cannot reuse its remembered approval`() {
        val original = WebDavTlsIdentity()
        val (port, approved) = WebDavTlsServer(original).use { server ->
            server.port to assertThrows(WebDavCertificateException::class.java) { connect(server) }.certificate
        }
        WebDavTlsServer(WebDavTlsIdentity(original.keys), port).use { replacement ->
            val saved = mapOf(approved.origin to approved.base64Der)
            val connection = RemoteVaultConnection.WebDav(replacement.url, "test-user", "test-password")
            val failure = assertThrows(IOException::class.java) {
                connection.withRememberedApproval(saved).openStore(temporary.root).use { it.stat("vault.cryptomator") }
            }
            assertFalse(failure is WebDavCertificateException)
            assertTrue(replacement.handshakes.get() > 0)
            assertTrue(replacement.requests.isEmpty())
        }
    }

    @Test fun `a certificate failure on an active connection cannot restart the unlock`() {
        val identity = WebDavTlsIdentity()
        WebDavTlsServer(identity) { exchange ->
            exchange.responseHeaders.set("Connection", "close")
            exchange.sendResponseHeaders(404, -1)
        }.use { server ->
            val folder = server.url.toHttpUrl()
            val port = server.port
            val transport = webDavHttpClient(folder, transport = identity.trustedClient())
            WebDavVaultStore(folder, "test-user", "test-password", temporary.root, transport).use { store ->
                assertNull(store.stat("vault.cryptomator"))
                assertEquals(listOf("PROPFIND" to auth), server.requests)
                server.close()
                WebDavTlsServer(port = port).use { replacement ->
                    val failure = assertThrows(IOException::class.java) { store.stat("masterkey.cryptomator") }
                    assertFalse(failure is WebDavCertificateException)
                    assertTrue(replacement.handshakes.get() > 0)
                    assertTrue(replacement.requests.isEmpty())
                }
            }
        }
    }

    @Test fun `a first request that mutates WebDAV storage cannot prompt for a retry`() {
        WebDavTlsServer().use { server ->
            RemoteVaultConnection.WebDav(server.url, "test-user", "test-password").openStore(temporary.root).use { store ->
                val failure = assertThrows(IOException::class.java) { store.mkdir("d") }
                assertFalse(failure is WebDavCertificateException)
                assertTrue(server.handshakes.get() > 0)
                assertTrue(server.requests.isEmpty())
            }
        }
    }
}
