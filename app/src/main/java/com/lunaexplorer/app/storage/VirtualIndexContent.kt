package com.lunaexplorer.app.storage

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.CancellationSignal
import androidx.exifinterface.media.ExifInterface
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.PDFPage
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.Feature
import com.lunaexplorer.core.StorageProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal data class VirtualIndexMedia(
    val width: Long? = null,
    val height: Long? = null,
    val duration: Long? = null,
    val captured: Long? = null,
)

internal data class VirtualIndexText(val text: String, val page: Int? = null)

internal class VirtualIndexContentFailure(message: String) : IOException(message)

internal class VirtualIndexContent(private val context: Context) : Closeable {
    private var ocrEngine: PdfOcr? = null

    suspend fun media(provider: StorageProvider, entry: Entry): VirtualIndexMedia {
        if (entry.directory || entry.link) return VirtualIndexMedia()
        if (entry.mimeType.startsWith("image/")) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            provider.openRead(entry.ref).use { BitmapFactory.decodeStream(it, null, bounds) }
            val captured = if (entry.mimeType in photoDateTypes) try {
                provider.openRead(entry.ref).use { captureTime(ExifInterface(it)) }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                null
            } else null
            return VirtualIndexMedia(bounds.outWidth.toLong().takeIf { it > 0 },
                bounds.outHeight.toLong().takeIf { it > 0 }, captured = captured)
        }
        val recoverMp3 = Feature.NETWORK !in provider.features && entry.isMp3()
        if (!recoverMp3 && entry.mimeType.substringBefore('/') !in setOf("audio", "video")) return VirtualIndexMedia()
        val active = currentCoroutineContext().job::ensureActive
        val channel = provider.openChannel(entry.ref) ?: return VirtualIndexMedia()
        val source = try {
            active()
            val recovery = if (recoverMp3) mp3Recovery(channel, active) else null
            ChannelMediaDataSource(recovery?.open(channel) ?: channel, CancellationSignal())
        } catch (failure: Throwable) {
            try { channel.close() } catch (closing: Throwable) { if (closing !== failure) failure.addSuppressed(closing) }
            throw failure
        }
        return source.use { data ->
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(data)
                fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull()
                VirtualIndexMedia(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), number(MediaMetadataRetriever.METADATA_KEY_DURATION))
            } finally { retriever.release() }
        }.also { active() }
    }

    private fun captureTime(exif: ExifInterface): Long? {
        val timestamp = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: return null
        val captured = runCatching { LocalDateTime.parse(timestamp, exifTimestamp) }.getOrNull() ?: return null
        val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            ?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
        return captured.atZone(offset ?: ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    suspend fun text(provider: StorageProvider, entry: Entry, fullText: Boolean, ocr: Boolean): List<VirtualIndexText> {
        if (entry.directory || entry.link) return emptyList()
        val mime = entry.mimeType.substringBefore(';').lowercase()
        val extension = entry.name.substringAfterLast('.', "").lowercase()
        val active = currentCoroutineContext().job::ensureActive
        return when {
            (fullText || ocr) && (extension == "pdf" || mime == "application/pdf") ->
                provider.openRead(entry.ref).use { input -> pdf(readBounded(input, DOCUMENT_BYTES, active), ocr, active) }
            fullText && (extension == "docx" || extension == "epub" || extension == "pptx") ->
                provider.openRead(entry.ref).use { input -> office(readBounded(input, DOCUMENT_BYTES, active), extension, active) }
            fullText && (mime.startsWith("text/") || extension in textExtensions) ->
                provider.openRead(entry.ref).use { input ->
                    val bytes = readBounded(input, TEXT_BYTES, active)
                    try {
                        val text = when {
                            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> bytes.toString(Charsets.UTF_16LE)
                            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> bytes.toString(Charsets.UTF_16BE)
                            bytes.take(8192).any { it == 0.toByte() } -> ""
                            else -> bytes.toString(Charsets.UTF_8)
                        }
                        text.trimStart('\uFEFF').takeIf(String::isNotBlank)?.let { listOf(VirtualIndexText(it)) }.orEmpty()
                    } finally { bytes.fill(0) }
                }
            ocr && mime.startsWith("image/") -> image(provider, entry, active)
            else -> emptyList()
        }
    }

    private fun pdf(bytes: ByteArray, ocr: Boolean, active: () -> Unit): List<VirtualIndexText> = try {
        val document = Document.openDocument(bytes, "application/pdf")
        try {
            if (document.needsPassword()) throw VirtualIndexContentFailure("PDF requires a password")
            if (!document.hasPermission(Document.PERMISSION_COPY)) throw VirtualIndexContentFailure("PDF restricts text copying")
            buildList {
                var remaining = TEXT_BYTES
                var recognized = 0
                for (pageIndex in 0 until document.countPages()) {
                    active()
                    if (remaining <= 0) throw VirtualIndexContentFailure("Document text exceeds the indexing limit")
                    val page = document.loadPage(pageIndex) as PDFPage
                    try {
                        val text = page.toStructuredText()
                        try {
                            val raw = text.asText().orEmpty()
                            val value = if (!ocr) raw else if (raw.isNotBlank()) "" else {
                                if (recognized++ >= MAX_OCR_PAGES) {
                                    throw VirtualIndexContentFailure("PDF exceeds the $MAX_OCR_PAGES-page OCR limit")
                                }
                                val bitmap = page.renderPdfRegion(PdfEditBounds(0f, 0f, 1f, 1f), 2400, active)
                                try { recognize(bitmap, active) } finally { bitmap.recycle() }
                            }
                            if (value.length > remaining) throw VirtualIndexContentFailure("Document text exceeds the indexing limit")
                            if (value.isNotBlank()) add(VirtualIndexText(value, pageIndex))
                            remaining -= value.length
                        } finally { text.destroy() }
                    } finally { page.destroy() }
                }
            }
        } finally { document.destroy() }
    } finally { bytes.fill(0) }

    private fun office(bytes: ByteArray, extension: String, active: () -> Unit): List<VirtualIndexText> = try {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            buildList {
                var remaining = TEXT_BYTES
                var parts = 0
                var inspectedBytes = 0L
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    active()
                    val part = zip.nextEntry ?: break
                    if (++parts > MAX_PARTS) throw VirtualIndexContentFailure("Document exceeds the $MAX_PARTS-part indexing limit")
                    val wanted = when (extension) {
                        "docx" -> part.name == "word/document.xml"
                        "pptx" -> slideName.matches(part.name)
                        else -> part.name.substringAfterLast('.').lowercase() in setOf("xhtml", "html", "htm")
                    }
                    if (wanted && !part.isDirectory) {
                        val xml = readBounded(zip, XML_PART_BYTES, active)
                        inspectedBytes += xml.size
                        val value = try { xmlText(xml, remaining, extension != "epub", active) }
                            finally { xml.fill(0) }
                        val page = if (extension == "pptx") slideName.matchEntire(part.name)?.groupValues
                            ?.get(1)?.toIntOrNull()?.minus(1) else null
                        if (value.isNotBlank()) add(VirtualIndexText(value, page))
                        remaining -= value.length
                        if (extension == "docx") break
                    } else {
                        while (true) {
                            active()
                            val count = zip.read(buffer)
                            if (count < 0) break
                            inspectedBytes += count
                            if (inspectedBytes > MAX_OFFICE_BYTES) {
                                throw VirtualIndexContentFailure("Expanded document exceeds the indexing size limit")
                            }
                        }
                    }
                    if (inspectedBytes > MAX_OFFICE_BYTES) {
                        throw VirtualIndexContentFailure("Expanded document exceeds the indexing size limit")
                    }
                }
            }
        }
    } finally { bytes.fill(0) }

    private fun xmlText(bytes: ByteArray, maxChars: Int, office: Boolean, active: () -> Unit): String {
        val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            setInput(ByteArrayInputStream(bytes), null)
        }
        return buildString {
            var useText = !office
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                active()
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> if (office) useText = parser.name.substringAfter(':') == "t"
                    XmlPullParser.END_TAG -> if (office && parser.name.substringAfter(':') == "t") useText = false
                    XmlPullParser.TEXT -> if (useText) {
                        val value = parser.text.orEmpty()
                        if (value.isNotEmpty()) {
                            val separator = if (isEmpty()) 0 else 1
                            if (value.length > maxChars - length - separator) {
                                throw VirtualIndexContentFailure("Document text exceeds the indexing limit")
                            }
                            if (separator > 0) append(' ')
                            append(value)
                        }
                    }
                }
                parser.next()
            }
        }
    }

    private suspend fun image(provider: StorageProvider, entry: Entry, active: () -> Unit): List<VirtualIndexText> {
        val bytes = provider.openRead(entry.ref).use { readBounded(it, DOCUMENT_BYTES, active) }
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 3200) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return emptyList()
            try {
                val text = recognize(bitmap, active)
                return text.takeIf(String::isNotBlank)?.let { listOf(VirtualIndexText(it)) }.orEmpty()
            } finally { bitmap.recycle() }
        } finally { bytes.fill(0) }
    }

    private fun recognize(bitmap: android.graphics.Bitmap, active: () -> Unit): String {
        val engine = ocrEngine ?: PdfOcr(context).also { ocrEngine = it }
        return engine.recognizeImage(bitmap, active)
    }

    override fun close() { ocrEngine?.close() }

    private fun readBounded(input: InputStream, limit: Int, active: () -> Unit): ByteArray {
        val temp = ByteArray(64 * 1024)
        val output = ByteArrayOutputStream()
        while (output.size() < limit) {
            active()
            val count = input.read(temp, 0, minOf(temp.size, limit - output.size()))
            if (count < 0) break
            if (count == 0) throw VirtualIndexContentFailure("File stopped returning bytes")
            output.write(temp, 0, count)
        }
        active()
        if (output.size() == limit && input.read() >= 0) {
            throw VirtualIndexContentFailure("Input exceeds the ${limit / (1024 * 1024)} MiB indexing limit")
        }
        return output.toByteArray()
    }

    private companion object {
        const val TEXT_BYTES = 1024 * 1024
        const val DOCUMENT_BYTES = 32 * 1024 * 1024
        const val XML_PART_BYTES = 8 * 1024 * 1024
        const val MAX_OFFICE_BYTES = 128L * 1024 * 1024
        const val MAX_PARTS = 20_000
        const val MAX_OCR_PAGES = 256
        val exifTimestamp = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
        val slideName = Regex("ppt/slides/slide([0-9]+)\\.xml")
        val textExtensions = setOf("txt", "md", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "toml", "ini",
            "properties", "conf", "sh", "kt", "kts", "java", "js", "ts", "py", "rs", "go", "c", "cpp", "h", "sql", "html")
        val photoDateTypes = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif")
    }
}
