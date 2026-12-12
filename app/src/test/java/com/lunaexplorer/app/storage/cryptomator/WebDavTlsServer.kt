package com.lunaexplorer.app.storage.cryptomator

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.zip.ZipInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Credentials
import okhttp3.OkHttpClient
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

internal class WebDavTlsIdentity(
    val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair(),
    name: GeneralName = GeneralName(GeneralName.iPAddress, "127.0.0.1"),
) {
    private val subject = X500Name("CN=WebDAV test server")
    private val now = Instant.now()
    val certificate = JcaX509CertificateConverter().getCertificate(
        JcaX509v3CertificateBuilder(subject, BigInteger(128, SecureRandom()), Date.from(now.minus(1, ChronoUnit.DAYS)),
            Date.from(now.plus(1, ChronoUnit.DAYS)), subject, keys.public)
            .addExtension(Extension.subjectAlternativeName, false, GeneralNames(name))
            .build(JcaContentSignerBuilder("SHA256withECDSA").build(keys.private)))

    fun trustedClient(): OkHttpClient {
        val trustStore = KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("server", certificate) }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }
        val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust).build()
    }
}

internal class WebDavTlsServer(identity: WebDavTlsIdentity = WebDavTlsIdentity(), port: Int = 0,
    handle: (HttpExchange) -> Unit = { it.sendResponseHeaders(404, -1) }) : AutoCloseable {
    private val server = HttpsServer.create(InetSocketAddress("127.0.0.1", port), 0)
    val requests = CopyOnWriteArrayList<Pair<String, String?>>()
    val handshakes = AtomicInteger()
    val port: Int get() = server.address.port
    val origin: String get() = "https://127.0.0.1:${server.address.port}"
    val url: String get() = "$origin/vault"

    init {
        val keys = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setKeyEntry("server", identity.keys.private, charArrayOf(), arrayOf(identity.certificate))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, charArrayOf()) }
        val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        server.httpsConfigurator = object : HttpsConfigurator(context) {
            override fun configure(params: HttpsParameters) {
                handshakes.incrementAndGet()
                super.configure(params)
            }
        }
        server.createContext("/") { exchange ->
            exchange.use {
                requests += it.requestMethod to it.requestHeaders.getFirst("Authorization")
                handle(it)
            }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}

internal fun serveWebDavVault(identity: WebDavTlsIdentity, port: Int = 0, password: String = "server-secret",
    directory: File? = null): WebDavTlsServer {
    val files = mutableMapOf<String, ByteArray>()
    if (directory != null) {
        for (file in directory.walkTopDown().filter { it.isFile }) {
            files["/vault/${file.relativeTo(directory).invariantSeparatorsPath}"] = file.readBytes()
        }
    } else ZipInputStream(requireNotNull(WebDavTlsServer::class.java.getResourceAsStream("/cryptomator/cryptofs-2.8.0.zip"))).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            files["/vault/${entry.name}"] = zip.readBytes()
        }
    }
    return WebDavTlsServer(identity, port) { exchange ->
        val path = exchange.requestURI.path.removeSuffix("/")
        val data = files[path]
        if (exchange.requestHeaders.getFirst("Authorization") != Credentials.basic("reader", password)) {
            exchange.sendResponseHeaders(401, -1)
        } else if (exchange.requestMethod == "GET" && data != null) {
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.write(data)
        } else if (exchange.requestMethod == "PROPFIND" && (data != null || files.keys.any { it.startsWith("$path/") })) {
            val children = if (exchange.requestHeaders.getFirst("Depth") == "1")
                files.keys.filter { it.startsWith("$path/") }.map { "$path/" + it.removePrefix("$path/").substringBefore('/') }.distinct()
                else emptyList()
            val entries = (listOf(path) + children).joinToString("") { href ->
                val size = files[href]?.size
                val type = if (size == null) "<collection/>" else ""
                """<response><href>$href</href><propstat><prop><resourcetype>$type</resourcetype>
                    <getcontentlength>${size ?: 0}</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat></response>"""
            }
            val xml = """<multistatus xmlns="DAV:">$entries</multistatus>""".encodeToByteArray()
            exchange.sendResponseHeaders(207, xml.size.toLong())
            exchange.responseBody.write(xml)
        } else exchange.sendResponseHeaders(404, -1)
    }
}
