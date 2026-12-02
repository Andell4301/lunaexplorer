package com.lunaexplorer.core

import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

object IsoVideoMetadata {
    fun strip(source: SeekableByteChannel, output: OutputStream, checkCancelled: () -> Unit = {}) {
        val video = VideoContainer(source, checkCancelled)
        video.copyWithoutMetadata(output)
    }
}

private class VideoContainer(private val file: SeekableByteChannel, private val checkCancelled: () -> Unit) {
    private val length = file.size()
    private val reader = VideoBoxReader(file, length)
    private val patches = ArrayList<VideoPatch>()
    private val chunks = ArrayList<VideoSpan>()
    private var boxCount = 0

    fun copyWithoutMetadata(output: OutputStream) {
        val top = scan(0, length, ROOT_BOXES, topLevel = true)
        top.optional("ftyp")?.let { box ->
            if (box.dataSize < 8 || box.dataSize % 4 != 0L || box.dataSize > 4096) invalidVideo()
        }
        val movie = scan(top.required("moov"), MOVIE_BOXES)
        movie.optional("iods")?.let { erase(it) }
        stripDates(movie.required("mvhd"), 100, 112)
        val tracks = movie.filter { it.type == "trak" }
        if (tracks.size !in 1..64 || tracks.map(::track).none { it == "vide" }) unsupportedVideo()
        cleanMedia(top.filter { it.type == "mdat" })

        val patchesInOrder = patches.sortedBy { it.span.start }
        var processed = 0L
        for (patch in patchesInOrder) {
            if (patch.span.start < processed || patch.span.end > length) invalidVideo()
            processed = patch.span.end
        }
        val buffer = ByteArray(128 * 1024)
        val zeros = ByteArray(buffer.size)
        processed = 0
        for (patch in patchesInOrder) {
            copy(output, buffer, processed, patch.span.start)
            if (patch.replacement != null) output.write(patch.replacement)
            else {
                var remaining = patch.span.end - patch.span.start
                while (remaining > 0) {
                    checkCancelled()
                    val count = minOf(remaining, zeros.size.toLong()).toInt()
                    output.write(zeros, 0, count)
                    remaining -= count
                }
            }
            processed = patch.span.end
        }
        copy(output, buffer, processed, length)
        checkCancelled()
    }

    private fun scan(box: VideoBox, allowed: Set<String>): List<VideoBox> = scan(box.data, box.end, allowed)

    private fun scan(start: Long, end: Long, allowed: Set<String>, topLevel: Boolean = false): List<VideoBox> = buildList {
        var position = start
        while (position < end) {
            checkCancelled()
            val box = boxAt(position, end, topLevel)
            when (box.type) {
                "free", "skip" -> zero(box.data, box.end)
                "wide" -> if (box.dataSize != 0L) invalidVideo()
                in OPTIONAL_METADATA -> erase(box)
                in allowed -> add(box)
                else -> unsupportedVideo()
            }
            position = box.end
        }
    }

    private fun boxAt(start: Long, limit: Long, topLevel: Boolean = false): VideoBox {
        if (++boxCount > 100_000) unsupportedVideo()
        if (limit - start < 8) invalidVideo()
        val size = reader.uint(start)
        val extended = size == 1L
        val header = if (extended) 16L else 8L
        if (limit - start < header) invalidVideo()
        val total = when {
            extended -> reader.long(start + 8)
            size == 0L && topLevel -> limit - start
            else -> size
        }
        if (total < header || total > limit - start) invalidVideo()
        return VideoBox(reader.type(start + 4), start, start + header, start + total)
    }

    private fun track(box: VideoBox): String {
        val track = scan(box, TRACK_BOXES)
        stripDates(track.required("tkhd"), 84, 96)
        track.optional("edts")?.let {
            val edits = scan(it, EDIT_BOXES).required("elst")
            checkedTable(edits, if (version(edits) == 1) 20 else 12, MAX_CHUNKS, allowVersionOne = true)
        }
        track.optional("tapt")?.let {
            for (aperture in scan(it, APERTURE_BOXES)) if (aperture.dataSize != 12L) invalidVideo()
        }
        track.optional("tref")?.let {
            for (reference in scan(it, TRACK_REFERENCES)) {
                if (reference.dataSize !in 4..256 || reference.dataSize % 4 != 0L) invalidVideo()
            }
        }
        val media = scan(track.required("mdia"), MEDIA_BOXES)
        stripDates(media.required("mdhd"), 24, 36)
        val kind = cleanHandler(media.required("hdlr"))
        if (kind !in setOf("vide", "soun")) unsupportedVideo()
        val info = scan(media.required("minf"), MEDIA_INFO_BOXES)
        info.optional("hdlr")?.let(::cleanHandler)
        val mediaHeader = info.required(if (kind == "vide") "vmhd" else "smhd")
        if (mediaHeader.dataSize != (if (kind == "vide") 12L else 8L)) invalidVideo()
        val references = scan(info.required("dinf"), DATA_BOXES).required("dref")
        val table = scan(info.required("stbl"), SAMPLE_TABLE_BOXES)
        val descriptionCount = sampleDescriptions(table.required("stsd"), kind, localReferenceCount(references))
        trackChunks(table, descriptionCount)
        return kind
    }

    private fun cleanHandler(box: VideoBox): String {
        if (box.dataSize < 24 || reader.uint(box.data) != 0L) invalidVideo()
        zero(box.data + 12, box.end)
        return reader.type(box.data + 8)
    }

    private fun stripDates(box: VideoBox, shortSize: Long, longSize: Long) {
        if (box.dataSize < 4) invalidVideo()
        val version = reader.u8(box.data)
        val (size, dateSize) = when (version) {
            0 -> shortSize to 8
            1 -> longSize to 16
            else -> unsupportedVideo()
        }
        if (box.dataSize != size) invalidVideo()
        zero(box.data + 4, box.data + 4 + dateSize)
    }

    private fun localReferenceCount(box: VideoBox): Int {
        val count = countIn(box, 64)
        var next = box.data + 8
        repeat(count) {
            val reference = boxAt(next, box.end)
            if (reference.type != "url " && reference.type != "alis") unsupportedVideo()
            if (reference.dataSize < 4 || reader.uint(reference.data) != 1L) unsupportedVideo()
            zero(reference.data + 4, reference.end)
            next = reference.end
        }
        if (next != box.end || count == 0) invalidVideo()
        return count
    }

    private fun sampleDescriptions(box: VideoBox, kind: String, references: Int): Int {
        val count = countIn(box, 64)
        var next = box.data + 8
        repeat(count) {
            checkCancelled()
            val entry = boxAt(next, box.end)
            if (entry.dataSize < 8 || reader.u16(entry.data + 6) !in 1..references) invalidVideo()
            zero(entry.data, entry.data + 6)
            if (kind == "vide") visualSample(entry) else audioSample(entry)
            next = entry.end
        }
        if (next != box.end || count == 0) invalidVideo()
        return count
    }

    private fun visualSample(entry: VideoBox) {
        val config = VIDEO_CONFIG[entry.type] ?: unsupportedVideo()
        if (entry.dataSize < 78 || reader.u16(entry.data + 8) != 0) unsupportedVideo()
        zero(entry.data + 8, entry.data + 24)
        zero(entry.data + 36, entry.data + 40)
        zero(entry.data + 42, entry.data + 74)
        val values = scan(entry.data + 78, entry.end, VISUAL_SAMPLE_BOXES + config)
        if (values.required(config).dataSize == 0L) invalidVideo()
        for (box in values) {
            when (box.type) {
                "colr" -> {
                    if (box.dataSize < 4) invalidVideo()
                    val color = when (reader.type(box.data)) {
                        "nclc" -> 10L
                        "nclx" -> 11L
                        else -> unsupportedVideo()
                    }
                    if (box.dataSize != color) invalidVideo()
                }
                in VISUAL_BOX_SIZES -> if (box.dataSize != VISUAL_BOX_SIZES.getValue(box.type)) invalidVideo()
            }
        }
    }

    private fun audioSample(entry: VideoBox) {
        if (entry.type != "mp4a" && entry.type !in PCM_TYPES) unsupportedVideo()
        if (entry.dataSize < 28) invalidVideo()
        val version = reader.u16(entry.data + 8)
        val header = when (version) {
            0 -> 28L
            1 -> 44L
            else -> unsupportedVideo()
        }
        if (entry.dataSize < header) invalidVideo()
        zero(entry.data + 10, entry.data + 16)
        val values = scan(entry.data + header, entry.end, AUDIO_SAMPLE_BOXES)
        val wave = values.optional("wave")?.let { box -> scan(box, WAVE_BOXES) }.orEmpty()
        val config = (values + wave).optional("esds")
        if (entry.type == "mp4a") validateAac(config ?: unsupportedVideo())
        if (entry.type in PCM_TYPES && config != null) unsupportedVideo()
        for (value in values + wave) {
            when (value.type) {
                "chan" -> {
                    if (value.dataSize < 16) invalidVideo()
                    val channels = reader.uint(value.data + 12)
                    if (value.dataSize != 16 + channels * 20) invalidVideo()
                }
                "btrt" -> if (value.dataSize != 12L) invalidVideo()
                "frma", "mp4a" -> if (value.dataSize != 4L) invalidVideo()
                "\u0000\u0000\u0000\u0000" -> if (value.dataSize != 0L) invalidVideo()
            }
        }
    }

    private fun validateAac(box: VideoBox) {
        if (box.dataSize !in 20..1024 || reader.uint(box.data) != 0L) unsupportedVideo()
        val es = descriptor(box.data + 4, box.end, 3)
        if (es.end != box.end || es.end - es.start < 3 || reader.u8(es.start + 2) and 0xe0 != 0) unsupportedVideo()
        val config = descriptor(es.start + 3, es.end, 4)
        if (config.end - config.start < 13 || reader.u8(config.start) !in AAC_OBJECT_TYPES) unsupportedVideo()
        val specific = descriptor(config.start + 13, config.end, 5)
        if (specific.end != config.end || specific.end - specific.start !in 2..128) unsupportedVideo()
        val sl = descriptor(config.end, es.end, 6)
        if (sl.end != es.end || sl.end - sl.start != 1L || reader.u8(sl.start) !in 1..2) unsupportedVideo()
    }

    private fun descriptor(start: Long, end: Long, tag: Int): VideoSpan {
        if (end - start < 2 || reader.u8(start) != tag) unsupportedVideo()
        var position = start + 1
        var size = 0L
        repeat(4) {
            if (position == end) invalidVideo()
            val field = reader.u8(position++)
            size = size * 128 + (field and 127)
            if (field and 128 == 0) {
                if (size > end - position) invalidVideo()
                return VideoSpan(position, position + size)
            }
        }
        invalidVideo()
    }

    private fun trackChunks(table: List<VideoBox>, descriptions: Int) {
        val offsets = table.oneOf("stco", "co64")
        val width = if (offsets.type == "co64") 8 else 4
        val offsetCount = checkedTable(offsets, width, MAX_CHUNKS)
        if (offsetCount > MAX_CHUNKS - chunks.size || offsetCount == 0) unsupportedVideo()
        val map = table.required("stsc")
        val runCount = checkedTable(map, 12, offsetCount)
        if (runCount == 0) invalidVideo()
        val sizes = table.oneOf("stsz", "stz2")
        if (sizes.dataSize < 12 || reader.uint(sizes.data) != 0L) invalidVideo()
        val sampleCount = reader.uint(sizes.data + 8)
        if (sampleCount !in 1..MAX_SAMPLES) unsupportedVideo()
        val uniformSize = reader.uint(sizes.data + 4).takeIf { sizes.type == "stsz" } ?: 0L
        val bits = if (sizes.type == "stz2") reader.u8(sizes.data + 7) else if (uniformSize == 0L) 32 else 0
        if (sizes.type == "stz2" && (bits !in setOf(4, 8, 16) || reader.uint(sizes.data + 4) != bits.toLong())) invalidVideo()
        if (sizes.dataSize != 12 + (sampleCount * bits + 7) / 8) invalidVideo()
        if (bits == 4 && sampleCount % 2L != 0L && reader.u8(sizes.end - 1) and 15 != 0) invalidVideo()
        validateTables(table, sampleCount)

        val offsetReader = VideoBoxReader(file, length)
        val sizeReader = VideoBoxReader(file, length)
        var index = 0L
        var chunk = 1
        for (run in 0 until runCount) {
            checkCancelled()
            val field = map.data + 8 + 12L * run
            if (reader.uint(field) != chunk.toLong()) invalidVideo()
            val samplesPerChunk = reader.uint(field + 4)
            if (samplesPerChunk == 0L || reader.uint(field + 8) !in 1L..descriptions.toLong()) invalidVideo()
            val next = if (run == runCount - 1) offsetCount + 1L else reader.uint(field + 12)
            if (next !in chunk + 1L..offsetCount + 1L) invalidVideo()
            while (chunk < next) {
                checkCancelled()
                if (samplesPerChunk > sampleCount - index) invalidVideo()
                val fieldOffset = offsets.data + 8 + width.toLong() * (chunk - 1)
                val offset = if (width == 8) offsetReader.long(fieldOffset) else offsetReader.uint(fieldOffset)
                val end = index + samplesPerChunk
                val size = if (uniformSize != 0L) uniformSize * samplesPerChunk else {
                    var total = 0L
                    while (index < end) {
                        if (index % 1024L == 0L) checkCancelled()
                        total += sizeReader.readSize(sizes.data + 12, index, bits)
                        index++
                    }
                    total
                }
                if (offset < 0 || offset > length || size <= 0 || size > length - offset) invalidVideo()
                chunks += VideoSpan(offset, offset + size)
                index = end
                chunk++
            }
        }
        if (index != sampleCount) invalidVideo()
    }

    private fun VideoBoxReader.readSize(start: Long, index: Long, bits: Int): Long = when (bits) {
        4 -> {
            val pair = u8(start + index / 2)
            (if (index % 2 == 0L) pair ushr 4 else pair and 15).toLong()
        }
        8 -> u8(start + index).toLong()
        16 -> u16(start + index * 2).toLong()
        else -> uint(start + index * 4)
    }

    private fun validateTables(table: List<VideoBox>, sampleCount: Long) {
        table.required("stts")
        for (box in table) when (box.type) {
            "stts", "ctts" -> {
                val entries = checkedTable(box, 8, sampleCount.toInt(), allowVersionOne = box.type == "ctts")
                var samples = 0L
                for (entry in 0 until entries) {
                    if (entry % 1024 == 0) checkCancelled()
                    samples += reader.uint(box.data + 8 + 8L * entry)
                    if (samples > sampleCount) invalidVideo()
                }
                if (samples != sampleCount) invalidVideo()
            }
            "stss", "stps" -> checkedTable(box, 4, sampleCount.toInt())
            "stsh" -> checkedTable(box, 8, sampleCount.toInt())
            "sdtp" -> if (version(box) != 0 || box.dataSize != 4 + sampleCount) invalidVideo()
            "cslg" -> {
                val size = when (version(box)) { 0 -> 24L; 1 -> 44L; else -> unsupportedVideo() }
                if (box.dataSize != size) invalidVideo()
            }
            "sbgp", "sgpd" -> sampleGroup(box)
        }
    }

    private fun sampleGroup(box: VideoBox) {
        val version = version(box)
        if (box.dataSize < 12) invalidVideo()
        val size = SAMPLE_GROUP_SIZES[reader.type(box.data + 4)] ?: unsupportedVideo()
        if (box.type == "sbgp") {
            val header = when (version) { 0 -> 12; 1 -> 16; else -> unsupportedVideo() }
            if (box.dataSize < header || box.dataSize != header + 8 * reader.uint(box.data + header - 4)) invalidVideo()
            return
        }
        val header = when (version) { 0 -> 12; 1 -> 16; 2 -> 20; else -> unsupportedVideo() }
        if (box.dataSize < header) invalidVideo()
        val count = reader.uint(box.data + header - 4)
        val defaultSize = if (version == 0) size else reader.uint(box.data + 8)
        if (defaultSize != 0L && defaultSize != size) unsupportedVideo()
        val stride = if (defaultSize == 0L) size + 4 else size
        if (box.dataSize != header + stride * count) invalidVideo()
        if (defaultSize == 0L) {
            for (index in 0 until count) {
                if (index % 1024L == 0L) checkCancelled()
                if (reader.uint(box.data + header + stride * index) != size) unsupportedVideo()
            }
        }
    }

    private fun cleanMedia(media: List<VideoBox>) {
        val used = chunks.sortedBy { it.start }
        var index = 0
        for (box in media) {
            var position = box.data
            while (index < used.size && used[index].start < box.end) {
                checkCancelled()
                val range = used[index++]
                if (range.start < position || range.end > box.end) invalidVideo()
                zero(position, range.start)
                position = range.end
            }
            zero(position, box.end)
        }
        if (index != used.size) invalidVideo()
    }

    private fun checkedTable(box: VideoBox, entrySize: Int, max: Int, allowVersionOne: Boolean = false): Int {
        val count = countIn(box, max, allowVersionOne)
        if (box.dataSize != 8 + entrySize.toLong() * count) invalidVideo()
        return count
    }

    private fun countIn(box: VideoBox, max: Int, allowVersionOne: Boolean = false): Int {
        if (box.dataSize < 8 || version(box) !in 0..if (allowVersionOne) 1 else 0) invalidVideo()
        val count = reader.uint(box.data + 4)
        if (count > max) unsupportedVideo()
        return count.toInt()
    }

    private fun version(box: VideoBox): Int {
        if (box.dataSize < 4 || reader.uint(box.data) and 0xffffffL != 0L) invalidVideo()
        return reader.u8(box.data)
    }

    private fun erase(box: VideoBox) {
        // Keep box sizes so chunk offsets and edit lists stay valid.
        patches += VideoPatch(VideoSpan(box.start + 4, box.start + 8), FREE_BOX_TYPE)
        zero(box.data, box.end)
    }

    private fun zero(start: Long, end: Long) {
        if (end > start) patches += VideoPatch(VideoSpan(start, end))
    }

    private fun copy(output: OutputStream, bytes: ByteArray, start: Long, end: Long) {
        if (start == end) return
        file.position(start)
        val buffer = ByteBuffer.wrap(bytes)
        var position = start
        while (position < end) {
            checkCancelled()
            val size = minOf(end - position, bytes.size.toLong()).toInt()
            buffer.clear().limit(size)
            file.fillVideoBuffer(buffer)
            output.write(bytes, 0, size)
            position += size
        }
    }
}

private data class VideoSpan(val start: Long, val end: Long)

private data class VideoPatch(val span: VideoSpan, val replacement: ByteArray? = null)

private data class VideoBox(val type: String, val start: Long, val data: Long, val end: Long) {
    val dataSize: Long get() = end - data
}

private fun List<VideoBox>.optional(type: String): VideoBox? {
    val matching = filter { it.type == type }
    if (matching.size > 1) invalidVideo()
    return matching.firstOrNull()
}

private fun List<VideoBox>.required(type: String): VideoBox = optional(type) ?: invalidVideo()

private fun List<VideoBox>.oneOf(first: String, second: String): VideoBox =
    filter { it.type == first || it.type == second }.singleOrNull() ?: invalidVideo()

private class VideoBoxReader(private val file: SeekableByteChannel, private val length: Long) {
    private val cache = ByteBuffer.allocate(64 * 1024)
    private var start = -1L
    private var end = -1L

    fun u8(position: Long): Int = cache.get(index(position, 1)).toInt() and 255
    fun u16(position: Long): Int = cache.getShort(index(position, 2)).toInt() and 65535
    fun uint(position: Long): Long = cache.getInt(index(position, 4)).toLong() and 0xffffffffL
    fun long(position: Long): Long = cache.getLong(index(position, 8))
    fun type(position: Long): String {
        val index = index(position, 4)
        return String(cache.array(), index, 4, Charsets.ISO_8859_1)
    }

    private fun index(offset: Long, bytes: Int): Int {
        if (offset < 0 || offset > length - bytes) invalidVideo()
        if (offset < start || offset > end - bytes) {
            start = offset
            val count = minOf(length - start, cache.capacity().toLong()).toInt()
            file.position(start)
            cache.clear().limit(count)
            file.fillVideoBuffer(cache)
            end = start + count
        }
        return (offset - start).toInt()
    }
}

private fun SeekableByteChannel.fillVideoBuffer(buffer: ByteBuffer) {
    while (buffer.hasRemaining()) if (read(buffer) <= 0) invalidVideo()
}

private fun invalidVideo(): Nothing = throw IOException("Invalid MP4 or QuickTime file")
private fun unsupportedVideo(): Nothing = throw IOException("This video cannot be cleaned losslessly")

private const val MAX_CHUNKS = 400_000
private const val MAX_SAMPLES = 100_000_000L
private val FREE_BOX_TYPE = "free".encodeToByteArray()
private val OPTIONAL_METADATA = setOf("meta", "udta", "uuid", "XMP_", "xml ", "bxml", "pnot", "name", "titl", "dscp", "cprt", "loci")
private val ROOT_BOXES = setOf("ftyp", "moov", "mdat")
private val MOVIE_BOXES = setOf("mvhd", "trak", "iods")
private val TRACK_BOXES = setOf("tkhd", "mdia", "edts", "tapt", "tref")
private val TRACK_REFERENCES = setOf("chap", "cdsc", "sync", "tmcd", "clcp", "thmb", "auxl")
private val APERTURE_BOXES = setOf("clef", "prof", "enof")
private val EDIT_BOXES = setOf("elst")
private val MEDIA_BOXES = setOf("mdhd", "hdlr", "minf")
private val MEDIA_INFO_BOXES = setOf("vmhd", "smhd", "dinf", "stbl", "hdlr")
private val DATA_BOXES = setOf("dref")
private val SAMPLE_TABLE_BOXES = setOf("stsd", "stts", "ctts", "cslg", "stss", "stps", "stsc", "stsz", "stz2", "stco",
    "co64", "stsh", "sdtp", "sbgp", "sgpd")
private val SAMPLE_GROUP_SIZES = mapOf("roll" to 2L, "prol" to 2L, "rap " to 1L, "sync" to 1L, "tele" to 1L)
private val VIDEO_CONFIG = mapOf("avc1" to "avcC", "avc3" to "avcC", "hvc1" to "hvcC", "hev1" to "hvcC",
    "av01" to "av1C", "vp09" to "vpcC")
private val VISUAL_BOX_SIZES = mapOf("pasp" to 8L, "btrt" to 12L, "clap" to 32L, "fiel" to 2L, "gama" to 4L,
    "mdcv" to 24L, "clli" to 4L)
private val VISUAL_SAMPLE_BOXES = VISUAL_BOX_SIZES.keys + "colr"
private val PCM_TYPES = setOf("sowt", "twos", "raw ", "in24", "in32", "fl32", "fl64")
private val AUDIO_SAMPLE_BOXES = setOf("esds", "wave", "chan", "btrt")
private val WAVE_BOXES = setOf("esds", "frma", "mp4a", "\u0000\u0000\u0000\u0000")
private val AAC_OBJECT_TYPES = setOf(0x40, 0x66, 0x67, 0x68)
