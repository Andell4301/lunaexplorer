package com.lunaexplorer.app.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.annotation.Keep
import com.artifex.mupdf.fitz.Context
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import com.lunaexplorer.core.Entry
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.IdentityHashMap
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.w3c.dom.Element
import org.w3c.dom.Node

internal const val MAX_SVG_BYTES = 4 * 1024 * 1024
private const val SVG_MIME = "image/svg+xml"
private const val SVG_NAMESPACE = "http://www.w3.org/2000/svg"
private const val MAX_EMBEDDED_PIXELS = 12_000_000L
private const val MAX_RENDER_WEIGHT = 16 * 1024 * 1024

internal fun isSvg(entry: Entry): Boolean =
    entry.mimeType.substringBefore(';').equals(SVG_MIME, ignoreCase = true) || entry.name.endsWith(".svg", ignoreCase = true)

internal object SvgPreview {
    @Keep
    private object QuietLog : Context.Log {
        override fun error(message: String) = Unit
        override fun warning(message: String) = Unit
    }

    fun decode(input: InputStream, maxEdge: Int, checkActive: () -> Unit = {}): Bitmap {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            checkActive()
            val read = input.read(buffer)
            if (read < 0) break
            require(read > 0 && bytes.size() + read <= MAX_SVG_BYTES)
            bytes.write(buffer, 0, read)
        }
        return decode(bytes.toByteArray(), maxEdge, checkActive)
    }

    fun decode(bytes: ByteArray, maxEdge: Int = 2048, checkActive: () -> Unit = {}): Bitmap {
        val prepared = prepare(bytes, checkActive)
        checkActive()
        Context.setLog(QuietLog)
        val document = Document.openDocument(prepared, SVG_MIME)
        try {
            val page = document.loadPage(0)
            try {
                val bounds = page.bounds
                val width = (bounds.x1 - bounds.x0).toDouble()
                val height = (bounds.y1 - bounds.y0).toDouble()
                require(width > 0 && height > 0 && width.isFinite() && height.isFinite())
                val fit = minOf(maxEdge.coerceIn(1, 2048) / maxOf(width, height), sqrt(4_000_000 / (width * height)))
                val scale = fit.toFloat()
                require(scale.isFinite() && scale > 0f)
                val bitmap = Bitmap.createBitmap((width * fit).roundToInt().coerceAtLeast(1),
                    (height * fit).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                var complete = false
                try {
                    val device = AndroidDrawDevice(bitmap, false)
                    try {
                        val matrix = Matrix(scale, 0f, 0f, scale, -bounds.x0 * scale, -bounds.y0 * scale)
                        page.run(device, matrix)
                        device.close()
                    } finally {
                        device.destroy()
                    }
                    checkActive()
                    complete = true
                    return bitmap
                } finally {
                    if (!complete) bitmap.recycle()
                }
            } finally {
                page.destroy()
            }
        } finally {
            document.destroy()
        }
    }

    internal fun prepare(bytes: ByteArray, checkActive: () -> Unit = {}): ByteArray {
        require(bytes.size in 1..MAX_SVG_BYTES)
        val root = requireNotNull(ReadingDocument.xml(bytes))
        require(root.localName == "svg" && (root.namespaceURI == null || root.namespaceURI == SVG_NAMESPACE))
        val ids = mutableMapOf<String, Element>()
        val embedded = IdentityHashMap<Element, Long>()
        sanitize(root, ids, embedded, checkActive)
        checkRenderWeight(root, ids, embedded, checkActive)
        return ReadingDocument.xmlBytes(root)
    }

    private fun sanitize(element: Element, ids: MutableMap<String, Element>, embedded: MutableMap<Element, Long>,
        checkActive: () -> Unit) {
        checkActive()
        element.getAttribute("id").takeIf(String::isNotEmpty)?.let { require(ids.put(it, element) == null) }
        for (index in element.attributes.length - 1 downTo 0) {
            val attribute = element.attributes.item(index)
            if (attribute.localName != "href") continue
            val href = attribute.nodeValue
            if (element.localName == "image") {
                val pixels = embeddedPixels(href)
                if (pixels == 0L) element.attributes.removeNamedItem(attribute.nodeName)
                else embedded[element] = maxOf(embedded[element] ?: 0L, pixels)
            } else if (!href.startsWith('#')) {
                element.attributes.removeNamedItem(attribute.nodeName)
            }
        }
        var child = element.firstChild
        while (child != null) {
            if (child is Element) sanitize(child, ids, embedded, checkActive)
            child = child.nextSibling
        }
    }

    private fun embeddedPixels(href: String): Long {
        val type = when {
            href.startsWith("data:image/png;base64,") -> "image/png"
            href.startsWith("data:image/jpeg;base64,") -> "image/jpeg"
            else -> return 0
        }
        val bytes = Base64.decode(href.substringAfter(','), Base64.DEFAULT)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        require(options.outMimeType == type && options.outWidth > 0 && options.outHeight > 0)
        return (options.outWidth.toLong() * options.outHeight).also { require(it <= MAX_EMBEDDED_PIXELS) }
    }

    private fun checkRenderWeight(root: Element, ids: Map<String, Element>, embedded: Map<Element, Long>, checkActive: () -> Unit) {
        // A small tree can expand exponentially when <use> refers to another group with references.
        var weight = 0L
        var pixels = 0L
        fun visit(node: Node, depth: Int) {
            checkActive()
            require(depth <= 128)
            weight += 64L + node.nodeValue.orEmpty().length
            if (node is Element) {
                for (index in 0 until node.attributes.length) weight += node.attributes.item(index).nodeValue.length
                pixels += embedded[node] ?: 0L
            }
            require(weight <= MAX_RENDER_WEIGHT && pixels <= MAX_EMBEDDED_PIXELS)
            if (node is Element && node.localName == "use") {
                val href = node.getAttributeNode("xlink:href") ?: node.getAttributeNode("href")
                val target = href?.value?.removePrefix("#")?.let(ids::get)
                if (target != null) visit(target, depth + 1)
            }
            var child = node.firstChild
            while (child != null) {
                visit(child, depth + 1)
                child = child.nextSibling
            }
        }
        visit(root, 0)
    }
}
