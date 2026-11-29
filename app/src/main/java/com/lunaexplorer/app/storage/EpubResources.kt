package com.lunaexplorer.app.storage

import android.net.Uri
import java.net.URI
import java.net.URISyntaxException
import java.util.zip.ZipFile
import org.w3c.dom.DOMException
import org.w3c.dom.Element
import org.xmlpull.v1.XmlPullParserException

internal class EpubResources(private val zip: ZipFile, private val mediaTypes: Map<String, String>) {
    private enum class Kind { MARKUP, CSS, ASSET }
    private data class Part(val name: String, val kind: Kind, val remote: Boolean)
    private data class Dependencies(val parts: Set<Part>, val importsLocalCss: Boolean)
    private class DiscoveryLimit(message: String) : IllegalArgumentException(message)
    private data class Download(val path: String, val finalUrl: String, val bytes: ByteArray)

    private val downloads = linkedMapOf<String, Download>()
    private val requested = mutableMapOf<String, Kind>()
    private val localKinds = mutableMapOf<String, Kind>()
    private val edges = mutableMapOf<Part, Dependencies>()
    private var referenceChars = 0
    private val directory: String by lazy {
        val roots = zip.entries().asSequence().map { it.name.substringBefore('/') }.toHashSet()
        generateSequence(0) { it + 1 }.map { "__luna_external_$it" }.first { it !in roots }
    }
    var revision = 0
        private set

    fun pending(sectionPath: String, checkActive: () -> Unit): Set<String> {
        val missing = linkedSetOf<String>()
        val visited = hashSetOf<Part>()
        val queue = ArrayDeque<Part>()
        queue += Part(sectionPath, Kind.MARKUP, false)
        val newKinds = mutableMapOf<String, Kind>()
        var scannedBytes = 0L
        var needsRewrite = false
        var newLocalImport = false
        var usesDownloaded = false
        while (queue.isNotEmpty()) {
            checkActive()
            val part = queue.removeFirst()
            if (!visited.add(part)) continue
            if (part.remote) {
                if (part.name !in requested && requested.size >= MAX_REFERENCES) {
                    throw DiscoveryLimit("This document has too many external resources.")
                }
                if (part.name !in requested || part.kind == Kind.CSS) requested[part.name] = part.kind
                if (part.name !in downloads) {
                    missing += part.name
                    continue
                }
                usesDownloaded = true
            }
            val kind = contentKind(part)
            if (kind == Kind.ASSET) continue
            val newLocal = !part.remote && part.name !in localKinds
            val linked = edges.getOrPut(part) {
                if (edges.size >= MAX_REFERENCES) throw DiscoveryLimit("This document has too many resource references.")
                val refs = linkedSetOf<Part>()
                var importsLocalCss = false
                val bytes = sourceBytes(part) ?: return@getOrPut Dependencies(emptySet(), false)
                scannedBytes += bytes.size
                if (scannedBytes > 64 * 1024 * 1024) throw DiscoveryLimit("This chapter has too much linked content to preview.")
                var chars = 0
                process(kind, bytes, checkActive, reference = { raw, type ->
                    resolve(part, raw, type)?.let { target ->
                        if ((target.remote || contentKind(target) != Kind.ASSET) && refs.add(target)) {
                            chars += target.name.length + 32
                            if (refs.size > MAX_REFERENCES || chars + referenceChars > 2 * 1024 * 1024) {
                                throw DiscoveryLimit("This document has too many resource references.")
                            }
                        }
                    }
                    null
                }, importSheet = { raw ->
                    if (resolve(part, raw, Kind.CSS)?.remote == false) importsLocalCss = true
                    null
                })
                referenceChars += chars
                Dependencies(refs, importsLocalCss)
            }
            if (newLocal) {
                newKinds[part.name] = kind
                if (linked.parts.any { it.remote && it.name in downloads }) needsRewrite = true
                if (linked.importsLocalCss) newLocalImport = true
            }
            queue.addAll(linked.parts)
        }
        localKinds.putAll(newKinds)
        if (needsRewrite || newLocalImport && usesDownloaded) revision++
        return missing
    }

    fun prepare(sectionPath: String, checkActive: () -> Unit) {
        if (downloads.isEmpty()) return
        try {
            pending(sectionPath, checkActive)
        } catch (_: DiscoveryLimit) {
            // The consent dialog reports the limit; the chapter can still display its local content.
            checkActive()
        }
    }

    fun add(url: String, bytes: ByteArray, finalUrl: String) {
        val kind = requireNotNull(requested[url])
        if (url in downloads) return
        val base = requireNotNull(documentHttpUrl(finalUrl))
        val ext = base.pathSegments.last().substringAfterLast('.', "").lowercase()
        val suffix = when {
            kind == Kind.CSS -> "css"
            bytes.size >= 12 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP" -> "webp"
            bytes.size >= 12 && bytes.decodeToString(4, 8) == "ftyp" -> when (bytes.decodeToString(8, 12)) {
                "avif", "avis" -> "avif"
                "heic", "heix", "hevc", "hevx", "mif1", "msf1" -> "heif"
                else -> "bin"
            }
            ext.length in 1..8 && ext.all { it in 'a'..'z' || it in '0'..'9' } -> ext
            else -> "bin"
        }
        downloads[url] = Download("$directory/${downloads.size}.$suffix", base.toString(), bytes)
        revision++
    }

    fun clear() {
        downloads.clear()
        requested.clear()
        edges.clear()
        localKinds.clear()
    }

    fun rewriteLocal(path: String, bytes: ByteArray, checkActive: () -> Unit): ByteArray {
        if (downloads.isEmpty()) return bytes
        val part = Part(path, localKinds[path] ?: return bytes, false)
        return rewrite(part, bytes, path, emptySet(), ImportBudget(), checkActive) ?: bytes
    }

    fun writeDownloaded(checkActive: () -> Unit, write: (String, ByteArray) -> Unit) {
        for ((url, resource) in downloads) {
            checkActive()
            val part = Part(url, requested.getValue(url), true)
            write(resource.path, rewrite(part, resource.bytes, resource.path, emptySet(), ImportBudget(), checkActive) ?: resource.bytes)
        }
    }

    private class ImportBudget {
        var calls = 0
        var remaining = MAX_TEXT_BYTES
    }

    private fun rewrite(part: Part, bytes: ByteArray, outputPath: String, parents: Set<Part>,
        budget: ImportBudget, checkActive: () -> Unit): ByteArray? {
        val kind = contentKind(part)
        if (kind == Kind.ASSET) return null
        return process(kind, bytes, checkActive, reference = { raw, type ->
            val target = resolve(part, raw, type)
            val dest = when {
                target == null -> null
                target.remote -> downloads[target.name]?.path
                outputPath != part.name && !part.remote -> target.name
                else -> null
            }
            when {
                dest != null -> relativePath(outputPath, dest) + fragment(raw)
                part.remote && target?.remote == true -> "about:blank"
                else -> null
            }
        }, importSheet = { raw ->
            val target = resolve(part, raw, Kind.CSS)
            if (target == null || target == part || target in parents || parents.size >= 12 || budget.calls >= 128) null else {
                checkActive()
                budget.calls++
                val css = sourceBytes(target, budget.remaining)
                if (css == null) null else {
                    budget.remaining -= css.size
                    val embedded = rewrite(target, css, outputPath, parents + part, budget, checkActive)
                    when {
                        embedded == null -> cssText(css)
                        embedded.size > budget.remaining -> null
                        else -> { budget.remaining -= embedded.size; embedded.decodeToString() }
                    }
                }
            }
        })
    }

    private fun fileKind(path: String): Kind = when (mediaTypes[path]) {
        "text/css" -> Kind.CSS
        "application/xhtml+xml", "text/html", "image/svg+xml" -> Kind.MARKUP
        null -> when (path.substringAfterLast('.', "").lowercase()) {
            "css" -> Kind.CSS
            "svg", "xhtml", "html", "htm" -> Kind.MARKUP
            else -> Kind.ASSET
        }
        else -> Kind.ASSET
    }

    private fun contentKind(part: Part): Kind {
        if (part.kind != Kind.ASSET) return part.kind
        if (!part.remote) return if (mediaTypes[part.name] == "image/svg+xml" || part.name.endsWith(".svg", true)) Kind.MARKUP else Kind.ASSET
        val download = downloads[part.name] ?: return Kind.ASSET
        if (download.path.endsWith(".svg")) return Kind.MARKUP
        val prefix = download.bytes.decodeToString(0, minOf(512, download.bytes.size))
        return if (prefix.trimStart('\uFEFF', ' ', '\r', '\n', '\t').startsWith("<") &&
            "<svg" in prefix) Kind.MARKUP else Kind.ASSET
    }

    private fun sourceBytes(part: Part, remaining: Int = MAX_TEXT_BYTES): ByteArray? {
        if (part.remote) return downloads[part.name]?.bytes?.takeIf { it.size <= remaining }
        val entry = zip.getEntry(part.name) ?: return null
        if (entry.isDirectory || entry.size > remaining) return null
        return ReadingDocument.readPart(zip, part.name)
    }

    private fun resolve(base: Part, value: String, kind: Kind): Part? {
        if (value.isEmpty() || value.startsWith("#") || value.length > 8192 ||
            value.any { it == '\\' || it < ' ' || it == '\u007f' }) return null
        val ref = try { URI(value.replace(" ", "%20")) } catch (_: URISyntaxException) { return null }
        if (ref.rawUserInfo != null) return null
        val url = when {
            ref.isAbsolute -> documentHttpUrl(value)
            base.remote -> {
                val parent = documentHttpUrl(downloads.getValue(base.name).finalUrl) ?: return null
                parent.resolve(value)?.let { documentHttpUrl(it.toString()) }
            }
            ref.rawAuthority != null -> documentHttpUrl("https:$value")
            else -> return packagePath(base.name, value)?.let { Part(it, kind, false) }
        }
        return url?.let { Part(it.toString(), kind, true) }
    }

    private fun process(kind: Kind, bytes: ByteArray, checkActive: () -> Unit,
        reference: (String, Kind) -> String?, importSheet: (String) -> String? = { null }): ByteArray? {
        if (bytes.size > MAX_TEXT_BYTES || kind == Kind.ASSET) return null
        fun css(text: String) = epubCss(text, checkActive,
            url = { ref, stylesheet -> reference(ref, if (stylesheet) Kind.CSS else Kind.ASSET) },
            importSheet = importSheet)
        if (kind == Kind.CSS) return css(cssText(bytes))?.toByteArray()
        val root = try {
            ReadingDocument.xml(bytes, relaxed = true)
        } catch (_: XmlPullParserException) {
            null
        } catch (_: DOMException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        var changed = false
        fun visit(element: Element) {
            checkActive()
            fun attribute(name: String, type: Kind) {
                val attr = element.getAttributeNode(name) ?: return
                val updated = reference(attr.value, type) ?: return
                if (attr.value != updated) { attr.value = updated; changed = true }
            }
            val tag = element.localName ?: element.tagName
            when (tag.lowercase()) {
                "img" -> attribute("src", Kind.ASSET)
                "image" -> {
                    attribute("xlink:href", Kind.ASSET)
                    attribute("href", Kind.ASSET)
                }
                "link" -> if (element.getAttribute("rel").equals("stylesheet", ignoreCase = true) &&
                    element.getAttribute("type") in setOf("", "text/css")) attribute("href", Kind.CSS)
                "style" -> css(element.textContent)?.let { element.textContent = it; changed = true }
            }
            var node = element.firstChild
            while (node != null) {
                if (node is Element) visit(node)
                node = node.nextSibling
            }
        }
        visit(root)
        return if (changed) ReadingDocument.xmlBytes(root) else null
    }

    private fun cssText(bytes: ByteArray): String = when {
        bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() ||
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> bytes.toString(Charsets.UTF_16)
        else -> bytes.decodeToString().removePrefix("\uFEFF")
    }

    private fun relativePath(from: String, to: String): String {
        val parent = from.split('/').dropLast(1)
        val items = to.split('/')
        var common = 0
        while (common < minOf(parent.size, items.size - 1) && parent[common] == items[common]) common++
        return "../".repeat(parent.size - common) + items.drop(common).joinToString("/", transform = ::encodePathSegment)
    }

    private fun fragment(value: String): String {
        val fragment = value.substringAfter('#', "")
        return if (fragment.isEmpty()) "" else "#" + encodePathSegment(Uri.decode(fragment))
    }

    private fun encodePathSegment(value: String) = Uri.encode(value).replace("'", "%27").replace("(", "%28").replace(")", "%29")

    private companion object {
        const val MAX_REFERENCES = 4096
        const val MAX_TEXT_BYTES = 8 * 1024 * 1024
    }
}
