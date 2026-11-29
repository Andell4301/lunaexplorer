package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.app.model.Destination
import com.lunaexplorer.app.storage.VaultKind
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

internal sealed interface RemoteVaultConnection {
    val locationId: String
    val title: String get() = bookmark.defaultTitle
    val bookmark: Destination.RemoteVault
    fun openStore(stagingDirectory: File): CryptomatorStore

    class WebDav(folderUrl: String, private val username: String, private val password: String,
        private val approvedCertificate: WebDavCertificate? = null) : RemoteVaultConnection {
        internal val folder = endpointUrl(folderUrl)
        override val locationId = identity("webdav", folder.toString().removeSuffix("/"), username)
        override val bookmark = Destination.RemoteVault(locationId, VaultKind.WEBDAV, folder.toString())
        fun withRememberedApproval(approvals: Map<String, String>): WebDav {
            val origin = WebDavCertificate.originOf(folder)
            val saved = approvals[origin] ?: return this
            if (approvedCertificate != null) {
                check(approvedCertificate.origin == origin && approvedCertificate.base64Der == saved) {
                    "A different WebDAV certificate is remembered for this server"
                }
                return this
            }
            val certificate = checkNotNull(WebDavCertificate.fromSaved(origin, saved)) { "Invalid remembered WebDAV certificate" }
            return WebDav(folder.toString(), username, password, certificate)
        }
        override fun openStore(stagingDirectory: File) = WebDavVaultStore(folder, username, password, stagingDirectory,
            webDavHttpClient(folder, approvedCertificate))
        override fun toString() = "WebDAV"
    }

    class S3(endpoint: String, private val region: String, private val bucket: String, private val prefix: String,
        private val accessKey: String, private val secretKey: String, private val sessionToken: String = "") : RemoteVaultConnection {
        init {
            require(accessKey.isNotEmpty() && secretKey.isNotEmpty() && accessKey.all { it.code in 33..126 && it !in "/,=" } &&
                sessionToken.all { it.code in 33..126 }) { "Invalid S3 credentials" }
        }
        private val base = s3Endpoint(endpoint, region, bucket, prefix)
        override val locationId = s3Identity(base, region, bucket, prefix, accessKey)
        override val bookmark = Destination.RemoteVault(locationId, VaultKind.S3, endpoint, region, bucket, prefix)
        override fun openStore(stagingDirectory: File) =
            S3VaultStore(base, region, bucket, prefix, accessKey, secretKey, sessionToken, stagingDirectory)
        override fun toString() = "S3"

        companion object {
            fun locationId(endpoint: String, region: String, bucket: String, prefix: String, accessKey: String): String =
                s3Identity(s3Endpoint(endpoint, region, bucket, prefix), region, bucket, prefix, accessKey)

            private fun s3Endpoint(endpoint: String, region: String, bucket: String, prefix: String): HttpUrl {
                require(region.matches(Regex("[a-zA-Z0-9-]+")) && validSegment(bucket)) { "Invalid S3 location" }
                require(prefix.split('/').none { it == "." || it == ".." }) { "Invalid S3 prefix" }
                return endpointUrl(endpoint.ifEmpty { "https://s3.$region.amazonaws.com" })
            }

            private fun s3Identity(base: HttpUrl, region: String, bucket: String, prefix: String, accessKey: String) =
                identity("s3", base.toString().removeSuffix("/"), region, bucket,
                    if (prefix.isEmpty() || prefix.endsWith('/')) prefix else "$prefix/", accessKey)
        }
    }
}

private fun identity(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.toByteArray()
        digest.update(bytes.size.toString().toByteArray())
        digest.update(':'.code.toByte())
        digest.update(bytes)
    }
    return digest.digest().hex()
}

private fun endpointUrl(value: String): HttpUrl {
    val encoded = value.replace(" ", "%20")
    val uri = try { URI(encoded) } catch (_: URISyntaxException) { null }
    require(uri != null && uri.rawAuthority != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        uri.path.split('/').none { it == "." || it == ".." } && !AMBIGUOUS_ESCAPE.containsMatchIn(uri.rawPath)) { "Invalid vault URL" }
    val url = encoded.toHttpUrlOrNull()
    require(url != null && url.isHttps && url.encodedUsername.isEmpty() && url.encodedPassword.isEmpty() &&
        url.encodedQuery == null && url.fragment == null) { "Enter an HTTPS URL without credentials, query or fragment" }
    return url
}

private val AMBIGUOUS_ESCAPE = Regex("%2f|%5c", RegexOption.IGNORE_CASE)

internal fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun validSegment(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." && '/' !in name
internal fun pathParts(path: String): List<String> = if (path.isEmpty()) emptyList()
    else path.split('/').also { require(it.all(::validSegment)) { "Invalid vault path" } }

internal fun vaultHttpClient(): OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .retryOnConnectionFailure(false).build()
