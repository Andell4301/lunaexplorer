package com.lunaexplorer.core

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest

enum class JsonTreeKind {
    OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL;

    val container: Boolean get() = this == OBJECT || this == ARRAY
}

class JsonTreeNode internal constructor(
    val offset: Long,
    val index: Int,
    val key: String?,
    val kind: JsonTreeKind,
    val childCount: Int,
    val preorderIndex: Int,
    val subtreeCount: Int,
    val preview: String,
    val keyTruncated: Boolean,
    internal val end: Int,
    internal val keyStart: Int,
    internal val keyEnd: Int,
    internal val containerIndex: Int,
) {
    val valueBytes: Long get() = end - offset
}

data class JsonTreeMatch(val ancestors: List<JsonTreeNode>, val node: JsonTreeNode)
data class JsonTreeSearch(val matches: List<JsonTreeMatch>, val hasMore: Boolean)

class JsonTreeException(message: String, val offset: Long) : IllegalArgumentException("$message at byte ${offset + 1}")

class JsonTreeDocument private constructor(
    private val input: JsonBytes,
    private val containers: JsonContainers,
    val root: JsonTreeNode,
    val byteCount: Long,
    val sha256: String,
) {
    @Synchronized
    fun children(node: JsonTreeNode, start: Int, limit: Int, checkActive: () -> Unit = {}): List<JsonTreeNode> = reading(checkActive) {
        require(start >= 0 && limit >= 0)
        if (start >= node.childCount || limit == 0) return@reading emptyList()
        val pageSize = minOf(limit, node.childCount - start)
        val result = ArrayList<JsonTreeNode>(pageSize)
        val span = JsonSpan()
        val first = seekChild(node, start)
        var index = first.index
        var row = first.row
        while (result.size < pageSize) {
            input.checkActive()
            span.readStart(input, node.kind, index, row, null)
            span.skipValue(input, containers)
            if (index >= start) result += nodeFrom(input, containers, span)
            row += span.subtreeCount
            index++
            if (index < node.childCount) input.nextMember()
        }
        result
    }

    @Synchronized
    fun preorder(start: Int, limit: Int, checkActive: () -> Unit = {}): List<JsonTreeMatch> = reading(checkActive) {
        require(start >= 0 && limit >= 0)
        if (start >= root.subtreeCount || limit == 0) return@reading emptyList()
        val collector = JsonTraversal(containers, limit, firstRow = start)
        walkJson(input, null, collector)
        collector.matches
    }

    @Synchronized
    fun value(node: JsonTreeNode, limit: Int = COPY_BYTES, checkActive: () -> Unit = {}): String? = reading(checkActive) {
        require(limit >= 0)
        val start = node.offset.toInt()
        if (node.end - start > limit) null else input.text(start, node.end)
    }

    @Synchronized
    fun find(query: String, limit: Int = 100, afterOffset: Long = -1, checkActive: () -> Unit = {}): JsonTreeSearch = reading(checkActive) {
        require(limit >= 0)
        if (query.isEmpty()) return@reading JsonTreeSearch(emptyList(), false)
        val collector = JsonTraversal(containers, limit, needle = JsonNeedle(query), afterOffset = afterOffset)
        walkJson(input, null, collector)
        JsonTreeSearch(collector.matches, collector.hasMore)
    }

    @Synchronized
    fun resolve(pointer: String, checkActive: () -> Unit = {}): JsonTreeMatch? = reading(checkActive) {
        if (pointer.isEmpty()) return@reading JsonTreeMatch(emptyList(), root)
        if (pointer.first() != '/') return@reading null
        val ancestors = ArrayList<JsonTreeNode>()
        var current = root
        var start = 1
        while (true) {
            input.checkActive()
            val slash = pointer.indexOf('/', start)
            val segment = decodePointerSegment(pointer, start, if (slash == -1) pointer.length else slash) ?: return@reading null
            ancestors += current
            current = when (current.kind) {
                JsonTreeKind.ARRAY -> arrayMember(current, segment)
                JsonTreeKind.OBJECT -> objectMember(current, segment)
                else -> null
            } ?: return@reading null
            if (slash == -1) break
            start = slash + 1
        }
        JsonTreeMatch(ancestors, current)
    }

    @Synchronized
    fun pointer(ancestorsAndNode: List<JsonTreeNode>, checkActive: () -> Unit = {}): String? = reading(checkActive) {
        val pointer = StringBuilder()
        for (index in 1 until ancestorsAndNode.size) {
            input.checkActive()
            val node = ancestorsAndNode[index]
            val key = if (node.keyTruncated) {
                if (node.keyEnd - node.keyStart > COPY_BYTES) return@reading null
                input.decodedKey(node.keyStart, COPY_BYTES).first
            } else node.key
            pointer.append('/')
            if (key == null) {
                pointer.append(node.index)
            } else {
                for (char in key) {
                    when (char) {
                        '~' -> pointer.append("~0")
                        '/' -> pointer.append("~1")
                        else -> pointer.append(char)
                    }
                    if (pointer.length > COPY_BYTES) return@reading null
                }
            }
            if (pointer.length > COPY_BYTES) return@reading null
        }
        pointer.toString()
    }

    private fun seekChild(node: JsonTreeNode, start: Int): JsonAnchor {
        val anchors = containers.anchors[node.containerIndex]
        val anchor = anchors?.before(start)
        if (anchor == null) {
            input.position = node.offset.toInt() + 1
            input.whitespace()
            return JsonAnchor(0, input.position, node.preorderIndex + 1)
        }
        input.position = anchor.offset
        input.nextMember()
        return anchor
    }

    private fun arrayMember(node: JsonTreeNode, key: String): JsonTreeNode? {
        if (key.isEmpty() || key.length > 1 && key[0] == '0' || key.any { it !in '0'..'9' }) return null
        val target = key.toIntOrNull()?.takeIf { it < node.childCount } ?: return null
        val span = JsonSpan()
        val first = seekChild(node, target)
        var row = first.row
        for (index in first.index..target) {
            span.readStart(input, node.kind, index, row, null)
            span.skipValue(input, containers)
            row += span.subtreeCount
            if (index != target) input.nextMember()
        }
        return nodeFrom(input, containers, span)
    }

    private fun objectMember(node: JsonTreeNode, key: String): JsonTreeNode? {
        val span = JsonSpan()
        val keyMatch = JsonKeyMatch(key)
        var result: JsonTreeNode? = null
        val first = seekChild(node, 0)
        var index = first.index
        var row = first.row
        while (index < node.childCount) {
            input.checkActive()
            val matches = span.readStart(input, node.kind, index, row, keyMatch)
            span.skipValue(input, containers)
            if (matches) {
                if (result != null) return null
                result = nodeFrom(input, containers, span)
            }
            row += span.subtreeCount
            index++
            if (index < node.childCount) input.nextMember()
        }
        return result
    }

    private fun <T> reading(checkActive: () -> Unit, read: () -> T): T {
        input.checkActive = checkActive
        try {
            checkActive()
            return read()
        } finally {
            input.checkActive = {}
        }
    }

    companion object {
        const val MAX_BYTES: Long = Int.MAX_VALUE.toLong()
        private const val COPY_BYTES = 64 * 1024

        // The caller owns the source and keeps it open for the lifetime of the index.
        fun open(source: SeekableByteChannel, checkActive: () -> Unit = {}): JsonTreeDocument {
            val digest = MessageDigest.getInstance("SHA-256")
            val input = JsonBytes(source, checkActive, digest)
            val containers = JsonContainers()
            val rootStart = walkJson(input, containers)
            input.digest = null
            input.position = rootStart
            val root = JsonSpan().apply {
                readStart(input, null, 0, 0, null)
                skipValue(input, containers)
            }
            val document = JsonTreeDocument(input, containers, nodeFrom(input, containers, root),
                input.length.toLong(), digest.digest().toHexString())
            input.checkActive = {}
            return document
        }

        fun validate(source: SeekableByteChannel, checkActive: () -> Unit = {}) {
            walkJson(JsonBytes(source, checkActive), null)
        }

        internal fun validateValue(value: ByteArray, checkActive: () -> Unit) {
            walkJson(JsonBytes(value, checkActive), null, allowBom = false)
        }
    }
}

private fun decodePointerSegment(source: String, from: Int, until: Int): String? {
    val segment = StringBuilder(until - from)
    var position = from
    while (position < until) {
        val char = source[position++]
        if (char != '~') {
            segment.append(char)
        } else {
            if (position == until) return null
            segment.append(when (source[position++]) {
                '0' -> '~'
                '1' -> '/'
                else -> return null
            })
        }
    }
    return segment.toString()
}

private fun nodeFrom(input: JsonBytes, containers: JsonContainers, span: JsonSpan): JsonTreeNode {
    val (key, complete) = if (span.keyStart < 0) null to true else input.decodedKey(span.keyStart, 160)
    val preview = if (span.kind.container) "" else input.preview(span.offset, span.end)
    val count = if (span.kind.container) containers.count(span.containerIndex) else 0
    return JsonTreeNode(span.offset.toLong(), span.index, key, span.kind, count, span.preorderIndex, span.subtreeCount, preview, !complete,
        span.end, span.keyStart, span.keyEnd, span.containerIndex)
}

private class JsonSpan {
    var index = 0
    var offset = 0
    var end = 0
    var keyStart = -1
    var keyEnd = -1
    var kind = JsonTreeKind.NULL
    var containerIndex = -1
    var preorderIndex = 0
    var subtreeCount = 1

    fun readStart(input: JsonBytes, parent: JsonTreeKind?, index: Int, row: Int, keyMatch: JsonCharacters?): Boolean {
        this.index = index
        preorderIndex = row
        subtreeCount = 1
        keyStart = -1
        keyEnd = -1
        containerIndex = -1
        var matches = false
        if (parent == JsonTreeKind.OBJECT) {
            keyStart = input.position
            keyMatch?.reset()
            input.string(keyMatch)
            keyEnd = input.position
            matches = keyMatch?.matches == true
            input.whitespace()
            input.expect(':')
            input.whitespace()
        }
        offset = input.position
        kind = input.kind()
        return matches
    }

    fun skipValue(input: JsonBytes, containers: JsonContainers) {
        if (kind.container) {
            locateContainer(input, containers)
            input.position = end
        } else input.atom(kind, null)
        end = input.position
    }

    fun locateContainer(input: JsonBytes, containers: JsonContainers) {
        containerIndex = containers.at(offset)
        if (containerIndex < 0) input.fail("The JSON changed while it was open")
        end = containers.end(containerIndex)
        subtreeCount = containers.subtreeCount(containerIndex)
    }

    fun copyFrom(source: JsonSpan) {
        index = source.index
        offset = source.offset
        end = source.end
        keyStart = source.keyStart
        keyEnd = source.keyEnd
        kind = source.kind
        containerIndex = source.containerIndex
        preorderIndex = source.preorderIndex
        subtreeCount = source.subtreeCount
    }
}

private class JsonFrame {
    val span = JsonSpan()
    var count = 0
    var checkpoints: JsonAnchors? = null
    var described: JsonTreeNode? = null

    fun reset(token: JsonSpan) {
        span.copyFrom(token)
        count = 0
        checkpoints = null
        described = null
    }

    fun record(position: Int, row: Int, containers: JsonContainers) {
        if (count == JsonAnchors.INITIAL_STRIDE) checkpoints = containers.newAnchors()
        checkpoints?.append(count, position, row)
    }
}

private fun walkJson(input: JsonBytes, containers: JsonContainers?, collector: JsonTraversal? = null, allowBom: Boolean = true): Int {
    input.position = 0
    input.checkActive()
    if (allowBom && input.peek() == 0xef) {
        input.expectByte(0xef)
        input.expectByte(0xbb)
        input.expectByte(0xbf)
    }
    input.whitespace()
    val rootStart = input.position
    val frames = ArrayList<JsonFrame>()
    val token = JsonSpan()
    var depth = 0
    var row = 0
    var hasRoot = false
    while (!hasRoot || depth > 0) {
        input.whitespace()
        val parent = if (depth == 0) null else frames[depth - 1]
        if (parent != null) {
            val end = if (parent.span.kind == JsonTreeKind.OBJECT) '}' else ']'
            if (input.peek() == end.code) {
                input.take()
                containers?.finish(parent.span.containerIndex, input.position, parent.count,
                    row - parent.span.preorderIndex, parent.checkpoints)
                depth--
                continue
            }
            if (containers != null) parent.record(input.position, row, containers)
            if (parent.count > 0) input.nextMember()
        }
        val keyMatch = token.readStart(input, parent?.span?.kind, parent?.count ?: 0, row, collector?.needle)
        if (parent != null) parent.count++
        hasRoot = true
        val beforeCursor = collector != null && collector.beforeCursor(token)
        if (beforeCursor && collector.skipPriorContainer(input, token)) {
            row += token.subtreeCount
            continue
        }
        row++
        val valueMatch = if (token.kind.container) {
            if (depth >= 4096) input.fail("JSON is nested too deeply")
            if (containers != null) token.containerIndex = containers.add(token.offset)
            input.take()
            false
        } else {
            val needle = if (beforeCursor) null else collector?.needle
            needle?.reset()
            input.atom(token.kind, needle)
            token.end = input.position
            needle?.matches == true
        }
        if (collector != null && !beforeCursor && (collector.needle == null || keyMatch || valueMatch)) {
            if (!collector.add(input, frames, depth, token)) return rootStart
        }
        if (token.kind.container) {
            if (depth == frames.size) frames += JsonFrame()
            frames[depth].reset(token)
            if (beforeCursor) row = collector.seekPriorMember(input, frames[depth]) ?: row
            depth++
        }
    }
    input.whitespace()
    if (input.peek() != -1) input.fail("Unexpected content after the JSON value")
    return rootStart
}

private class JsonTraversal(
    private val containers: JsonContainers,
    private val limit: Int,
    val needle: JsonNeedle? = null,
    private val afterOffset: Long = -1,
    private val firstRow: Int = 0,
) {
    val matches = ArrayList<JsonTreeMatch>()
    var hasMore = false
        private set

    fun add(input: JsonBytes, frames: List<JsonFrame>, depth: Int, token: JsonSpan): Boolean {
        if (matches.size == limit) {
            hasMore = true
            return false
        }
        val ancestors = ArrayList<JsonTreeNode>(depth)
        for (index in 0 until depth) {
            val frame = frames[index]
            ancestors += frame.described ?: node(input, frame.span).also { frame.described = it }
        }
        matches += JsonTreeMatch(ancestors, node(input, token))
        return needle != null || matches.size < limit
    }

    fun beforeCursor(token: JsonSpan): Boolean = token.offset <= afterOffset || token.preorderIndex < firstRow

    fun skipPriorContainer(input: JsonBytes, token: JsonSpan): Boolean {
        if (!token.kind.container) return false
        token.locateContainer(input, containers)
        val skip = token.end <= afterOffset || token.preorderIndex + token.subtreeCount <= firstRow
        if (skip) input.position = token.end
        return skip
    }

    fun seekPriorMember(input: JsonBytes, frame: JsonFrame): Int? {
        val anchors = containers.anchors[frame.span.containerIndex] ?: return null
        val anchor = if (needle == null) anchors.beforeRow(firstRow) else anchors.beforeOffset(afterOffset)
        if (anchor == null) return null
        frame.count = anchor.index
        input.position = anchor.offset
        return anchor.row
    }

    private fun node(input: JsonBytes, token: JsonSpan): JsonTreeNode {
        if (token.kind.container && token.containerIndex < 0) token.locateContainer(input, containers)
        return nodeFrom(input, containers, token)
    }
}

private class JsonContainers {
    private val chunks = ArrayList<IntArray>()
    val anchors = HashMap<Int, JsonAnchors>()
    private var size = 0
    private var anchorGroups = 0
    private var anchorSlots = 0

    fun add(start: Int): Int {
        if (size == MAX_CONTAINERS) throw JsonTreeException("JSON contains too many objects or arrays", start.toLong())
        if (size % CHUNK == 0) chunks += IntArray(CHUNK * STRIDE)
        val index = size++
        set(index, 0, start)
        return index
    }

    fun finish(index: Int, end: Int, count: Int, subtreeCount: Int, checkpoints: JsonAnchors?) {
        set(index, 1, end)
        set(index, 2, count)
        set(index, 3, subtreeCount)
        if (checkpoints != null) anchors[index] = checkpoints
    }

    fun end(index: Int): Int = get(index, 1)
    fun count(index: Int): Int = get(index, 2)
    fun subtreeCount(index: Int): Int = get(index, 3)

    fun newAnchors(): JsonAnchors? {
        if (anchorGroups == MAX_ANCHOR_GROUPS || !reserveAnchors(JsonAnchors.INITIAL_CAPACITY)) return null
        anchorGroups++
        return JsonAnchors(::reserveAnchors)
    }

    private fun reserveAnchors(count: Int): Boolean {
        if (count > MAX_ANCHOR_SLOTS - anchorSlots) return false
        anchorSlots += count
        return true
    }

    fun at(offset: Int): Int {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val start = get(middle, 0)
            when {
                start < offset -> low = middle + 1
                start > offset -> high = middle - 1
                else -> return middle
            }
        }
        return -1
    }

    private fun get(index: Int, field: Int): Int = chunks[index / CHUNK][index % CHUNK * STRIDE + field]

    private fun set(index: Int, field: Int, value: Int) {
        chunks[index / CHUNK][index % CHUNK * STRIDE + field] = value
    }

    companion object {
        private const val CHUNK = 4096
        // Four integers per container keep the retained index below 62 MiB.
        private const val MAX_CONTAINERS = 4_000_000
        private const val STRIDE = 4
        private const val MAX_ANCHOR_GROUPS = 8192
        private const val MAX_ANCHOR_SLOTS = 1_048_576
    }
}

private data class JsonAnchor(val index: Int, val offset: Int, val row: Int)

private class JsonAnchors(private val reserveSlots: (Int) -> Boolean) {
    private var entries = IntArray(INITIAL_CAPACITY)
    private var size = 0
    private var stride = INITIAL_STRIDE

    fun append(index: Int, offset: Int, row: Int) {
        if (index % stride != 0) return
        if (size * FIELDS == entries.size) {
            if (size < 16384 && reserveSlots(entries.size)) {
                entries = entries.copyOf(entries.size * 2)
            } else {
                for (slot in 0 until size / 2) {
                    val from = (slot * 2 + 1) * FIELDS
                    entries[slot * FIELDS + BYTE_OFFSET] = entries[from + BYTE_OFFSET]
                    entries[slot * FIELDS + PREORDER_ROW] = entries[from + PREORDER_ROW]
                }
                size /= 2
                stride *= 2
                if (index % stride != 0) return
            }
        }
        entries[size * FIELDS + BYTE_OFFSET] = offset
        entries[size * FIELDS + PREORDER_ROW] = row
        size++
    }

    fun before(index: Int): JsonAnchor? {
        val slot = (index / stride).coerceAtMost(size)
        return at(slot)
    }

    fun beforeOffset(offset: Long): JsonAnchor? = before(BYTE_OFFSET, offset)

    fun beforeRow(row: Int): JsonAnchor? = before(PREORDER_ROW, row.toLong())

    private fun before(field: Int, value: Long): JsonAnchor? {
        var low = 0
        var high = size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (entries[middle * FIELDS + field] <= value) low = middle + 1 else high = middle
        }
        return at(low)
    }

    private fun at(slot: Int): JsonAnchor? {
        if (slot == 0) return null
        val entry = (slot - 1) * FIELDS
        return JsonAnchor(slot * stride, entries[entry + BYTE_OFFSET], entries[entry + PREORDER_ROW])
    }

    companion object {
        const val INITIAL_STRIDE = 128
        const val INITIAL_CAPACITY = 8
        private const val FIELDS = 2
        private const val BYTE_OFFSET = 0
        private const val PREORDER_ROW = 1
    }
}

private interface JsonCharacters {
    val matches: Boolean
    fun reset()
    fun append(char: Char)
}

private class JsonKeyMatch(private val key: String) : JsonCharacters {
    private var consumed = 0
    override val matches: Boolean get() = consumed == key.length

    override fun reset() { consumed = 0 }

    override fun append(char: Char) {
        if (consumed < 0) return
        consumed = if (consumed < key.length && key[consumed] == char) consumed + 1 else -1
    }
}

private class JsonNeedle(query: String) : JsonCharacters {
    private val pattern = CharArray(query.length) { query[it].foldCase() }
    private val prefix = IntArray(query.length)
    private var length = 0
    override val matches: Boolean get() = length == pattern.size

    init {
        var matched = 0
        for (index in 1 until pattern.size) {
            while (matched > 0 && pattern[matched] != pattern[index]) matched = prefix[matched - 1]
            if (pattern[index] == pattern[matched]) matched++
            prefix[index] = matched
        }
    }

    override fun reset() { length = 0 }

    override fun append(char: Char) {
        if (matches) return
        val folded = char.foldCase()
        while (length > 0 && pattern[length] != folded) length = prefix[length - 1]
        if (pattern[length] == folded) length++
    }

    private fun Char.foldCase(): Char = uppercaseChar().lowercaseChar()
}

private class JsonBytes private constructor(
    private val source: SeekableByteChannel?,
    val length: Int,
    private val window: ByteArray,
    var checkActive: () -> Unit,
    var digest: MessageDigest?,
) {
    constructor(source: SeekableByteChannel, checkActive: () -> Unit, digest: MessageDigest? = null) : this(
        source, source.size().also {
            require(it in 0..JsonTreeDocument.MAX_BYTES) { "This JSON file is too large to open" }
        }.toInt(), ByteArray(64 * 1024), checkActive, digest,
    )

    constructor(bytes: ByteArray, checkActive: () -> Unit) : this(null, bytes.size, bytes, checkActive, null)

    private val target = ByteBuffer.wrap(window)
    private var windowStart = 0
    private var windowSize = if (source == null) length else 0
    var position = 0

    fun peek(): Int {
        val relative = position - windowStart
        if (relative >= 0 && relative < windowSize) return window[relative].toInt() and 0xff
        if (position >= length) return -1
        refill()
        return window[0].toInt() and 0xff
    }

    private fun refill() {
        checkActive()
        val source = checkNotNull(source)
        source.position(position.toLong())
        target.clear()
        target.limit(minOf(window.size, length - position))
        val read = source.read(target)
        if (read <= 0) fail("The JSON changed while it was open")
        digest?.update(window, 0, read)
        windowStart = position
        windowSize = read
    }

    fun take(): Int {
        val char = peek()
        if (char < 0) fail("Unexpected end of JSON")
        position++
        return char
    }

    fun expect(char: Char) {
        if (peek() != char.code) fail("Expected '$char'")
        position++
    }

    fun expectByte(byte: Int) {
        if (peek() != byte) fail("Invalid UTF-8 byte order mark")
        position++
    }

    fun nextMember() {
        whitespace()
        expect(',')
        whitespace()
    }

    fun whitespace() {
        while (when (peek()) { 0x20, 0x09, 0x0a, 0x0d -> true; else -> false }) position++
    }

    fun kind(): JsonTreeKind = when (peek()) {
        '{'.code -> JsonTreeKind.OBJECT
        '['.code -> JsonTreeKind.ARRAY
        '"'.code -> JsonTreeKind.STRING
        '-'.code, in '0'.code..'9'.code -> JsonTreeKind.NUMBER
        't'.code, 'f'.code -> JsonTreeKind.BOOLEAN
        'n'.code -> JsonTreeKind.NULL
        else -> fail("Expected a JSON value")
    }

    fun atom(kind: JsonTreeKind, receiver: JsonCharacters?) {
        when (kind) {
            JsonTreeKind.STRING -> string(receiver)
            JsonTreeKind.NUMBER -> number(receiver)
            JsonTreeKind.BOOLEAN -> literal(if (peek() == 't'.code) "true" else "false", receiver)
            JsonTreeKind.NULL -> literal("null", receiver)
            else -> error("Expected a scalar JSON value")
        }
    }

    private fun literal(literal: String, receiver: JsonCharacters?) {
        for (char in literal) {
            if (peek() != char.code) fail("Invalid JSON literal")
            position++
            receiver?.append(char)
        }
    }

    private fun number(receiver: JsonCharacters?) {
        if (peek() == '-'.code) numberChar(receiver)
        when (peek()) {
            '0'.code -> numberChar(receiver)
            in '1'.code..'9'.code -> digits(receiver)
            else -> fail("Expected a digit")
        }
        if (peek() == '.'.code) {
            numberChar(receiver)
            digits(receiver)
        }
        if (peek() == 'e'.code || peek() == 'E'.code) {
            numberChar(receiver)
            if (peek() == '+'.code || peek() == '-'.code) numberChar(receiver)
            digits(receiver)
        }
    }

    private fun digits(receiver: JsonCharacters?) {
        if (peek() !in '0'.code..'9'.code) fail("Expected a digit")
        do { numberChar(receiver) } while (peek() in '0'.code..'9'.code)
    }

    private fun numberChar(receiver: JsonCharacters?) {
        receiver?.append(peek().toChar())
        position++
    }

    fun string(receiver: JsonCharacters?, limit: Int = Int.MAX_VALUE): Boolean {
        expect('"')
        var count = 0
        while (true) {
            val byte = take()
            if (byte == '"'.code) return true
            if (count == limit) return false
            val scalar = when {
                byte == '\\'.code -> escape()
                byte in 0x20..0x7f -> byte
                byte < 0x20 -> fail("Unescaped control character in a JSON string", position - 1)
                else -> utf8(byte)
            }
            if (receiver == null) continue
            if (scalar <= 0xffff) {
                receiver.append(scalar.toChar())
                count++
            } else {
                if (count >= limit - 1) return false
                val pair = scalar - 0x10000
                receiver.append((0xd800 or (pair ushr 10)).toChar())
                receiver.append((0xdc00 or (pair and 1023)).toChar())
                count += 2
            }
        }
    }

    private fun escape(): Int = when (val byte = take()) {
        '"'.code, '\\'.code, '/'.code -> byte
        'b'.code -> '\b'.code
        'f'.code -> 0x0c
        'n'.code -> '\n'.code
        'r'.code -> '\r'.code
        't'.code -> '\t'.code
        'u'.code -> {
            var value = 0
            repeat(4) {
                val digit = when (val hex = take()) {
                    in '0'.code..'9'.code -> hex - '0'.code
                    in 'a'.code..'f'.code -> hex - 'a'.code + 10
                    in 'A'.code..'F'.code -> hex - 'A'.code + 10
                    else -> fail("Invalid Unicode escape", position - 1)
                }
                value = value shl 4 or digit
            }
            value
        }
        else -> fail("Invalid JSON escape", position - 1)
    }

    private fun utf8(first: Int): Int {
        val width = when (first) {
            in 0xc2..0xdf -> 2
            in 0xe0..0xef -> 3
            in 0xf0..0xf4 -> 4
            else -> fail("Invalid UTF-8 in a JSON string", position - 1)
        }
        var value = first and (0x7f ushr width)
        repeat(width - 1) {
            val byte = take()
            if (byte !in 0x80..0xbf) fail("Invalid UTF-8 in a JSON string", position - 1)
            value = value shl 6 or (byte and 0x3f)
        }
        val minimum = when (width) { 2 -> 0x80; 3 -> 0x800; else -> 0x10000 }
        if (value < minimum || value > 0x10ffff || value in 0xd800..0xdfff) {
            fail("Invalid UTF-8 in a JSON string", position - width)
        }
        return value
    }

    fun decodedKey(start: Int, limit: Int): Pair<String, Boolean> {
        val saved = position
        position = start
        return try {
            val key = StringBuilder()
            val complete = string(object : JsonCharacters {
                override val matches = false
                override fun reset() = Unit
                override fun append(char: Char) { key.append(char) }
            }, limit)
            key.toString() to complete
        } finally {
            position = saved
        }
    }

    fun preview(start: Int, end: Int): String {
        val previewBytes = 384
        if (end - start <= previewBytes) return text(start, end)
        val saved = position
        position = start + previewBytes
        return try {
            while (peek() in 0x80..0xbf) position--
            text(start, position) + "…"
        } finally {
            position = saved
        }
    }

    fun text(start: Int, end: Int): String {
        val saved = position
        position = start
        return try {
            val result = ByteArray(end - start)
            while (position < end) {
                if (peek() < 0) fail("The JSON changed while it was open")
                val offset = position - windowStart
                val count = minOf(end - position, windowSize - offset)
                window.copyInto(result, position - start, offset, offset + count)
                position += count
            }
            result.toString(Charsets.UTF_8)
        } finally {
            position = saved
        }
    }

    fun fail(message: String, offset: Int = position): Nothing = throw JsonTreeException(message, offset.toLong())
}
