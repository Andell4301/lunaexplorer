package com.lunaexplorer.app.storage.webdav

import com.lunaexplorer.app.storage.cryptomator.httpTime
import com.lunaexplorer.app.storage.cryptomator.listingXml
import com.lunaexplorer.app.storage.cryptomator.validSegment
import java.io.IOException
import java.io.InputStream
import okhttp3.HttpUrl

internal data class WebDavProperties(
    val name: String,
    val directory: Boolean,
    val size: Long?,
    val modified: Long?,
    val etag: String?,
    val mimeType: String?,
)

internal fun parseWebDavProperties(input: InputStream, target: HttpUrl, children: Boolean): List<WebDavProperties> {
    val base = target.pathSegments.dropLastWhile(String::isEmpty)
    val container = target.asFolder()
    val result = mutableListOf<WebDavProperties>()
    var sawTarget = false
    listingXml(input, "multistatus", "DAV:") { response ->
        if (response.name != "response") return@listingXml
        val href = response.child("href")?.text ?: throw IOException("Missing WebDAV resource")
        val resolved = container.resolve(href) ?: throw IOException("Invalid WebDAV resource")
        if (resolved.scheme != target.scheme || resolved.host != target.host || resolved.port != target.port) return@listingXml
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
        result += WebDavProperties(parts.lastOrNull().orEmpty(), directory, size, modified, prop("getetag")?.text,
            prop("getcontenttype")?.text)
    }
    if (!sawTarget || !children && result.size != 1) throw IOException("Incomplete WebDAV listing")
    return result
}
