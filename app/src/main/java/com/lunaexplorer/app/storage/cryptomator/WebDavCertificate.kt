package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertPathValidatorException
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509TrustManager
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal class WebDavCertificate(val origin: String, val leaf: X509Certificate, val reason: String) {
    private val encoded = leaf.encoded
    val base64Der: String get() = Base64.getEncoder().encodeToString(encoded)
    val sha256 = MessageDigest.getInstance("SHA-256").digest(encoded).hex().uppercase(Locale.ROOT).chunked(2).joinToString(":")

    fun matches(certificate: Certificate?) = certificate != null && encoded.contentEquals(certificate.encoded)

    companion object {
        fun originOf(url: HttpUrl): String = url.newBuilder().username("").password("").encodedPath("/")
            .query(null).fragment(null).build().toString().removeSuffix("/")

        fun fromSaved(origin: String, base64Der: String): WebDavCertificate? {
            val url = origin.toHttpUrlOrNull() ?: return null
            if (!url.isHttps || originOf(url) != origin) return null
            val der = try { Base64.getDecoder().decode(base64Der) } catch (_: IllegalArgumentException) { return null }
            return try {
                val leaf = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
                val saved = WebDavCertificate(origin, leaf, "")
                saved.takeIf { it.base64Der == base64Der }
            } catch (_: CertificateException) { null }
        }
    }
}

internal class WebDavCertificateException(val certificate: WebDavCertificate) : IOException("Invalid WebDAV server certificate")

internal fun webDavHttpClient(folder: HttpUrl, approvedCertificate: WebDavCertificate? = null,
    transport: OkHttpClient = vaultHttpClient()): OkHttpClient {
    val origin = folder.newBuilder().encodedPath("/").build()
    val address = WebDavCertificate.originOf(folder)
    require(folder.isHttps && (approvedCertificate == null || approvedCertificate.origin == address)) { "Invalid WebDAV certificate approval" }
    val firstRequest = AtomicBoolean(true)
    val sent = AtomicBoolean(false)
    val builder = transport.newBuilder().connectionPool(ConnectionPool()).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addNetworkInterceptor { chain ->
            sent.set(true)
            chain.proceed(chain.request())
        }
        .addInterceptor { chain ->
            val request = chain.request()
            if (request.url.scheme != origin.scheme || request.url.host != origin.host || request.url.port != origin.port)
                throw IOException("WebDAV server changed")
            val canReview = firstRequest.getAndSet(false) && request.method in setOf("GET", "HEAD", "PROPFIND")
            try {
                chain.proceed(request)
            } catch (error: SSLException) {
                val hostnameFailure = error is SSLPeerUnverifiedException
                val causes = generateSequence<Throwable>(error) { it.cause }
                if (causes.any { it is ChangedLeafException })
                    throw StorageException(StorageError.IO, "WebDAV server certificate changed")
                if (!hostnameFailure && causes.none { it is CertificateException || it is CertPathValidatorException }) throw error
                if (approvedCertificate == null && canReview && !sent.get() && !chain.call().isCanceled()) {
                    val reason = if (hostnameFailure) "Server name could not be verified" else "Certificate is not trusted"
                    inspectWebDavCertificate(transport, origin, address, reason)?.let { throw WebDavCertificateException(it) }
                }
                throw StorageException(StorageError.IO, "WebDAV server certificate could not be verified")
            }
        }
    if (approvedCertificate != null) {
        builder.withLeafCheck { leaf ->
            if (!approvedCertificate.matches(leaf)) throw ChangedLeafException()
        }.hostnameVerifier { host, session ->
            host == origin.host && approvedCertificate.matches(session.peerCertificates.firstOrNull())
        }
    }
    return builder.build()
}

private class ChangedLeafException : CertificateException("WebDAV server certificate changed")

private fun inspectWebDavCertificate(transport: OkHttpClient, origin: HttpUrl, address: String, reason: String): WebDavCertificate? {
    var observed: WebDavCertificate? = null
    // Abort this separate handshake inside the trust check, before any HTTP request is sent.
    val probe = transport.newBuilder().connectionPool(ConnectionPool()).withLeafCheck { leaf ->
        observed = WebDavCertificate(address, leaf, reason)
        throw CertificateException("WebDAV certificate inspected")
    }.build()
    val request = Request.Builder().url(origin).head().build()
    try { probe.newCall(request).execute().close() }
    catch (_: IOException) { }
    finally { probe.connectionPool.evictAll() }
    return observed
}

private fun OkHttpClient.Builder.withLeafCheck(check: (X509Certificate) -> Unit): OkHttpClient.Builder {
    val manager = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            throw CertificateException("Unexpected client certificate")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            check(chain.firstOrNull() ?: throw CertificateException("Missing server certificate"))
        }
    }
    val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    return sslSocketFactory(context.socketFactory, manager)
}
