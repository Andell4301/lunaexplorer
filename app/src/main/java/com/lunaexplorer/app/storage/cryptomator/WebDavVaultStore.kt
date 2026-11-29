package com.lunaexplorer.app.storage.cryptomator

import com.lunaexplorer.core.StorageError
import com.lunaexplorer.core.StorageException
import com.lunaexplorer.core.StorageFailureDetail
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

private class WebDavAuthorization(username: String, password: String) : VaultRequestAuthorization {
    init { require(':' !in username) { "Invalid WebDAV username" } }
    private val authorization = if (username.isEmpty() && password.isEmpty()) null else {
        val credentials = "$username:$password".toByteArray()
        try { Base64.getEncoder().encode(credentials) } finally { credentials.fill(0) }
    }
    override fun clear() { authorization?.fill(0) }
    override fun authorize(builder: Request.Builder) { authorization?.let { builder.header("Authorization", "Basic ${it.toString(Charsets.US_ASCII)}") } }
}

internal class WebDavVaultStore(private val folder: HttpUrl, username: String, password: String, stagingDirectory: File,
    transport: OkHttpClient = vaultHttpClient()) : RemoteVaultStore(stagingDirectory, transport, WebDavAuthorization(username, password)) {
    override val movable = true
    override val atomicReplace = false
    override fun url(path: String): HttpUrl = folder.newBuilder().apply { pathParts(path).forEach(::addPathSegment) }.build()

    override fun stat(path: String): CipherEntry? = properties(path, children = false)?.singleOrNull()
    override fun list(path: String): List<CipherEntry> = properties(path, children = true) ?: throw StorageException(StorageError.NOT_FOUND, "Vault folder not found")
    // The self entry in a depth-one PROPFIND already verifies the collection.
    override fun listFolder(path: String) = list(path)

    private fun properties(path: String, children: Boolean): List<CipherEntry>? {
        val target = url(path)
        val base = target.pathSegments.dropLastWhile(String::isEmpty)
        val container = if (target.encodedPath.endsWith('/')) target else target.newBuilder().addPathSegment("").build()
        val original = if (children) container else target
        fun get(targetUrl: HttpUrl) = request("PROPFIND", targetUrl, mapOf("Depth" to if (children) "1" else "0"),
            PROPERTIES, missing = true, accepted = setOf(207, 301, 308))
        var lease = get(original)
        if (lease.response.code in setOf(301, 308)) {
            val redirect = lease.use { original.resolve(it.response.header("Location").orEmpty()) }
            if (redirect != container || original == container) throw IOException("WebDAV folder redirected")
            lease = get(container)
        }
        return lease.use {
            if (it.response.code == 404) return null
            if (it.response.code != 207) throw IOException("Invalid WebDAV listing")
            val result = mutableListOf<CipherEntry>()
            var sawTarget = false
            listingXml(it.response.body!!.byteStream(), "multistatus", "DAV:") { response ->
                if (response.name != "response") return@listingXml
                val href = response.child("href")?.text ?: throw IOException("Missing WebDAV resource")
                val resolved = container.resolve(href) ?: throw IOException("Invalid WebDAV resource")
                if (resolved.scheme != folder.scheme || resolved.host != folder.host || resolved.port != folder.port) return@listingXml
                val parts = resolved.pathSegments.dropLastWhile(String::isEmpty)
                val self = parts == base
                if (!self && (parts.size != base.size + 1 || parts.dropLast(1) != base || !validSegment(parts.last()))) return@listingXml
                if (self) sawTarget = true
                val properties = response.children("propstat").filter {
                    it.child("status")?.text?.split(' ')?.getOrNull(1) == "200"
                }.mapNotNull { it.child("prop") }
                fun prop(key: String) = properties.firstNotNullOfOrNull { p -> p.child(key) }
                val type = prop("resourcetype") ?: throw IOException("WebDAV resource type unavailable")
                val directory = type.child("collection") != null
                if (self && children && !directory) throw IOException("Expected a WebDAV folder")
                if (children == self) return@listingXml
                val size = if (directory) null else prop("getcontentlength")?.text?.toLongOrNull()
                val modified = prop("getlastmodified")?.text?.let(::httpTime)
                result += CipherEntry(parts.lastOrNull().orEmpty(), directory, size, modified, prop("getetag")?.text?.takeIf(::strongETag))
            }
            if (!sawTarget || !children && result.size != 1) throw IOException("Incomplete WebDAV listing")
            result
        }
    }

    override fun mkdir(path: String) {
        require(path.isNotEmpty())
        request("MKCOL", url(path), accepted = setOf(201)).close()
    }
    private fun parent(path: String): HttpUrl {
        val parent = url(path.substringBeforeLast('/', ""))
        return if (parent.encodedPath.endsWith('/')) parent else parent.newBuilder().addPathSegment("").build()
    }

    private fun withParentLock(path: String, action: (String) -> Unit) {
        val target = parent(path)
        val headers = mapOf("Depth" to "infinity", "If-Match" to "*", "Timeout" to "Second-120")
        val (status, token) = request("LOCK", target, headers, LOCK, accepted = setOf(200, 201)).use {
            it.response.code to it.response.header("Lock-Token")
        }
        if (token == null || !LOCK_TOKEN.matches(token)) throw IOException("WebDAV lock unavailable")
        try {
            if (status != 200) throw StorageException(StorageError.CONFLICT, "Vault folder changed")
            action("<$target> ($token)")
        } finally {
            try { request("UNLOCK", target, mapOf("Lock-Token" to token), accepted = setOf(204)).close() }
            catch (_: IOException) { /* The server expires the lock. */ }
        }
    }

    override fun publish(path: String, replace: Boolean, expectedVersion: String?, body: RequestBody) {
        if (replace && expectedVersion == null) throw StorageException(StorageError.CONFLICT, "Vault file version unavailable",
            detail = StorageFailureDetail.MissingStrongETag)
        publish(path, replace, expectedVersion, body, null)
    }

    override fun writeCreated(path: String, expectedVersion: String?, initialCiphertext: ByteArray): VaultOutputStream {
        require(initialCiphertext.isNotEmpty())
        require(expectedVersion == null || strongETag(expectedVersion)) { "Invalid vault version" }
        val header = initialCiphertext.copyOf()
        return stageUpload(path) { body -> publish(path, true, expectedVersion, body, header) }
    }

    private fun publish(path: String, replace: Boolean, expectedVersion: String?, body: RequestBody, header: ByteArray?) {
        withParentLock(path) { condition ->
            val file = stat(path)
            if (replace && (file == null || file.directory || expectedVersion != null && file.version != expectedVersion))
                throw StorageException(StorageError.CONFLICT, "Vault file changed")
            if (!replace && file != null) throw StorageException(StorageError.CONFLICT, "Vault entry already exists")
            if (header != null) {
                // A new empty file consists entirely of its randomly generated encrypted header.
                if (file?.size != null && file.size != header.size.toLong() || !matchesHeader(path, header))
                    throw StorageException(StorageError.CONFLICT, "Vault file changed")
            }
            val guards = buildMap {
                put("If", condition)
                if (!replace) put("If-None-Match", "*")
                else file?.version?.let { put("If-Match", it) }
            }
            request("PUT", url(path), guards, body, accepted = setOf(200, 201, 204)).close()
        }
    }

    private fun matchesHeader(path: String, header: ByteArray): Boolean = read(path).use { input ->
        header.all { input.read() == it.toUByte().toInt() } && input.read() == -1
    }

    override fun delete(path: String, directory: Boolean, expectedVersion: String?) {
        require(path.isNotEmpty())
        val version = if (expectedVersion != null) expectedVersion else {
            val entry = stat(path) ?: throw StorageException(StorageError.NOT_FOUND, "Vault entry not found")
            if (entry.directory != directory) throw StorageException(StorageError.CONFLICT, "Vault entry changed")
            entry.version
        }
        val target = url(path).let { if (directory) it.newBuilder().addPathSegment("").build() else it }
        // DAV DELETE recurses. Hold the subtree against other writers while checking it is empty.
        withParentLock(path) { condition ->
            val current = stat(path)
            if (current == null || current.directory != directory || current.version != version)
                throw StorageException(StorageError.CONFLICT, "Vault entry changed")
            if (directory && list(path).isNotEmpty()) throw StorageException(StorageError.CONFLICT, "Vault folder is not empty")
            request("DELETE", target, mapOf("If" to condition), accepted = setOf(200, 204)).close()
        }
    }
    override fun move(from: String, to: String, directory: Boolean) {
        require(from.isNotEmpty() && to.isNotEmpty())
        fun resource(path: String) = if (directory) url(path).newBuilder().addPathSegment("").build() else url(path)
        request("MOVE", resource(from), mapOf("Destination" to resource(to).toString(), "Overwrite" to "F"), accepted = setOf(201)).close()
    }
    private companion object {
        val LOCK_TOKEN = Regex("<[^<>\\s()]+>")
        val LOCK = """<D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockinfo>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
        val PROPERTIES = """<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getlastmodified/><D:getetag/></D:prop></D:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
    }
}

internal fun httpTime(value: String): Long? = try { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
    catch (_: DateTimeParseException) { null }
