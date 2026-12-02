package com.lunaexplorer.core

import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

internal fun interface PsdColorProfile {
    fun rgb(first: Double, second: Double, third: Double, fourth: Double, linear: Boolean): Int

    companion object {
        fun decode(mode: Int, bytes: ByteArray): PsdColorProfile? {
            val space = when (mode) {
                1 -> GRAY
                2, RGB -> IC_RGB
                4 -> CMYK
                else -> return null
            }
            if (bytes.size < 132) return null
            val input = ByteBuffer.wrap(bytes)
            val length = input.getInt(0)
            val pcs = input.getInt(20)
            val count = input.getInt(128)
            if (length !in 132..bytes.size || count !in 1..minOf(512, (length - 132) / 12) ||
                input.getInt(36) != 0x61637370 || input.getInt(16) != space || (pcs != XYZ && pcs != LAB)) return null
            val tags = mutableMapOf<Int, ByteBuffer>()
            for (index in 0 until count) {
                val at = 132 + index * 12
                val start = input.getInt(at + 4)
                val size = input.getInt(at + 8)
                if (start !in (132 + count * 12)..length || size !in 8..(length - start)) return null
                if (tags.put(input.getInt(at), ByteBuffer.wrap(bytes, start, size).slice()) != null) return null
            }
            val channels = when (space) { GRAY -> 1; CMYK -> 4; else -> 3 }
            val matrix = if (pcs == XYZ) matrixProfile(space, tags) else null
            val lut = (tags[0x41324231]?.lookup(channels, pcs) ?: tags[0x41324230]?.lookup(channels, pcs))
            if (lut == null) return matrix
            return PsdColorProfile { a, b, c, d, linear ->
                if (linear && matrix != null) matrix.rgb(a, b, c, d, true)
                else lut.rgb(a, b, c, d, linear)
            }
        }
    }
}

internal fun PsdColorProfile.applyToRaster(image: PsdImage, checkCancelled: () -> Unit): PsdImage {
    var index = 0
    repeat(image.height) {
        checkCancelled()
        repeat(image.width) {
            val pixel = image.argb[index]
            if (pixel ushr 24 != 0) {
                val red = (pixel ushr 16 and 255) / 255.0
                val green = (pixel ushr 8 and 255) / 255.0
                val blue = (pixel and 255) / 255.0
                image.argb[index] = (pixel and 0xff000000.toInt()) or rgb(red, green, blue, 0.0, false)
            }
            index++
        }
    }
    return image
}

private fun matrixProfile(space: Int, tags: Map<Int, ByteBuffer>): PsdColorProfile? {
    if (space == GRAY) {
        val curve = tags[0x6b545243]?.curve() ?: return null
        return PsdColorProfile { a, _, _, _, linear ->
            val intensity = srgbByte(if (linear) a else curve.apply(a))
            intensity * 0x010101
        }
    }
    if (space != IC_RGB) return null
    val r = tags[0x7258595a]?.xyz() ?: return null
    val g = tags[0x6758595a]?.xyz() ?: return null
    val b = tags[0x6258595a]?.xyz() ?: return null
    val red = tags[0x72545243]?.curve() ?: return null
    val green = tags[0x67545243]?.curve() ?: return null
    val blue = tags[0x62545243]?.curve() ?: return null
    return PsdColorProfile { a, b1, c, _, linear ->
        val rr = if (linear) a else red.apply(a)
        val gg = if (linear) b1 else green.apply(b1)
        val bb = if (linear) c else blue.apply(c)
        xyzToRgb(r[0] * rr + g[0] * gg + b[0] * bb, r[1] * rr + g[1] * gg + b[1] * bb,
            r[2] * rr + g[2] * gg + b[2] * bb)
    }
}

private fun ByteBuffer.xyz(): DoubleArray? =
    if (limit() >= 20 && getInt(0) == XYZ) DoubleArray(3) { fixed(8 + it * 4) } else null

private fun interface ToneCurve { fun apply(x: Double): Double }

private fun ByteBuffer.curve(): ToneCurve? {
    if (limit() < 12) return null
    if (getInt(0) == 0x63757276) {
        val count = getInt(8)
        if (count !in 0..(limit() - 12) / 2) return null
        if (count == 0) return ToneCurve { it }
        if (count == 1) return gamma(ushort(12) / 256.0)
        val values = FloatArray(count) { ushort(12 + it * 2) / 65535f }
        return ToneCurve { interpolate(values, 0, count, it) }
    }
    if (getInt(0) != 0x70617261) return null
    val type = ushort(8)
    val count = when (type) { 0 -> 1; 1 -> 3; 2 -> 4; 3 -> 5; 4 -> 7; else -> return null }
    if (limit() < 12 + count * 4) return null
    val g = fixed(12)
    if (type == 0) return gamma(g)
    val a = fixed(16)
    val b = fixed(20)
    if (g <= 0 || a <= 0) return null
    val c = if (type >= 2) fixed(24) else 0.0
    val d = if (type >= 3) fixed(28) else -b / a
    val e = if (type == 4) fixed(32) else if (type == 2) c else 0.0
    val f = if (type == 4) fixed(36) else if (type == 2) c else 0.0
    return sampleCurve { x -> if (x >= d) (a * x + b).coerceAtLeast(0.0).pow(g) + e else
        if (type >= 3) c * x + f else f }
}

private fun gamma(exponent: Double): ToneCurve? =
    if (exponent > 0.0) sampleCurve { it.pow(exponent) } else null

private fun sampleCurve(curve: (Double) -> Double): ToneCurve {
    val values = FloatArray(4097) { curve(it / 4096.0).coerceIn(0.0, 1.0).toFloat() }
    return ToneCurve { interpolate(values, 0, values.size, it) }
}

private fun ByteBuffer.lookup(channels: Int, pcs: Int): PsdColorProfile? {
    if (limit() < 52 || unsigned(8) != channels || unsigned(9) != 3) return null
    val bytes = when (getInt(0)) { 0x6d667431 -> 1; 0x6d667432 -> 2; else -> return null }
    if (bytes == 1 && pcs != LAB) return null
    val points = unsigned(10)
    if (points < 2) return null
    val inputs = if (bytes == 1) 256 else ushort(48)
    val outputs = if (bytes == 1) 256 else ushort(50)
    if (inputs < 2 || outputs < 2) return null
    val grid = (1..channels).fold(3L) { entries, _ -> entries * points }
    val start = if (bytes == 1) 48 else 52
    val entries = inputs.toLong() * channels + grid + outputs * 3
    if (entries > (limit() - start) / bytes) return null
    val values = FloatArray(entries.toInt()) {
        val at = start + it * bytes
        if (bytes == 1) unsigned(at) / 255f else ushort(at) / 65535f
    }
    return ProfileLookup(channels, points, inputs, outputs, grid.toInt(), values, pcs, legacyLab = bytes == 2)
}

private class ProfileLookup(
    private val channels: Int,
    private val points: Int,
    private val inputSize: Int,
    private val outputSize: Int,
    gridSize: Int,
    private val values: FloatArray,
    private val pcs: Int,
    private val legacyLab: Boolean,
) : PsdColorProfile {
    private val grid = inputSize * channels
    private val output = grid + gridSize
    private val thirdStride = 3
    private val secondStride = points * thirdStride
    private val firstStride = points * secondStride
    private val planeStride = points * firstStride

    override fun rgb(first: Double, second: Double, third: Double, fourth: Double, linear: Boolean): Int {
        val a = if (channels == 4) 1 - first else if (linear) srgb(first) else first
        val b = if (channels == 4) 1 - second else if (linear) srgb(second) else second
        val c = if (channels == 4) 1 - third else if (linear) srgb(third) else third
        val aa = coordinate(0, a)
        val bb = if (channels > 1) coordinate(1, b) else 0.0
        val cc = if (channels > 1) coordinate(2, c) else 0.0
        val dd = if (channels == 4) coordinate(3, 1 - fourth) else 0.0
        val x = sample(aa, bb, cc, dd, 0)
        val y = sample(aa, bb, cc, dd, 1)
        val z = sample(aa, bb, cc, dd, 2)
        return if (pcs == XYZ) xyzToRgb(x * XYZ_LIMIT, y * XYZ_LIMIT, z * XYZ_LIMIT) else {
            val scale = if (legacyLab) 65535.0 / 65280.0 else 1.0
            labToRgb(x * scale * 100.0, y * scale * 255.0 - 128.0, z * scale * 255.0 - 128.0)
        }
    }

    private fun coordinate(channel: Int, input: Double): Double =
        interpolate(values, channel * inputSize, inputSize, input).coerceIn(0.0, 1.0) * (points - 1)

    private fun sample(a: Double, b: Double, c: Double, d: Double, component: Int): Double {
        val from = grid + component
        val value = when (channels) {
            1 -> {
                val x = a.toInt().coerceAtMost(points - 2)
                lerp(values[from + x * 3].toDouble(), values[from + x * 3 + 3].toDouble(), a - x)
            }
            3 -> tetrahedral(from, a, b, c)
            else -> {
                val x = a.toInt().coerceAtMost(points - 2)
                val layer = from + x * planeStride
                lerp(tetrahedral(layer, b, c, d), tetrahedral(layer + planeStride, b, c, d), a - x)
            }
        }
        return interpolate(values, output + component * outputSize, outputSize, value)
    }

    private fun tetrahedral(from: Int, a: Double, b: Double, c: Double): Double {
        val x = a.toInt().coerceAtMost(points - 2)
        val y = b.toInt().coerceAtMost(points - 2)
        val z = c.toInt().coerceAtMost(points - 2)
        val dx = a - x
        val dy = b - y
        val dz = c - z
        val low = from + x * firstStride + y * secondStride + z * thirdStride
        val high = low + firstStride + secondStride + thirdStride
        return when {
            dx >= dy && dy >= dz -> tetra(low, low + firstStride, high - thirdStride, high, dx, dy, dz)
            dx >= dz && dz >= dy -> tetra(low, low + firstStride, high - secondStride, high, dx, dz, dy)
            dy >= dx && dx >= dz -> tetra(low, low + secondStride, high - thirdStride, high, dy, dx, dz)
            dy >= dz && dz >= dx -> tetra(low, low + secondStride, high - firstStride, high, dy, dz, dx)
            dz >= dx && dx >= dy -> tetra(low, low + thirdStride, high - secondStride, high, dz, dx, dy)
            else -> tetra(low, low + thirdStride, high - firstStride, high, dz, dy, dx)
        }
    }

    private fun tetra(low: Int, first: Int, second: Int, high: Int, a: Double, b: Double, c: Double): Double =
        values[low] + (values[first] - values[low]) * a + (values[second] - values[first]) * b +
            (values[high] - values[second]) * c
}

private fun interpolate(values: FloatArray, offset: Int, count: Int, input: Double): Double {
    val x = input.coerceIn(0.0, 1.0) * (count - 1)
    val start = x.toInt().coerceAtMost(count - 2)
    return lerp(values[offset + start].toDouble(), values[offset + start + 1].toDouble(), x - start)
}

private fun lerp(a: Double, b: Double, share: Double): Double = a + (b - a) * share

internal fun labToRgb(l: Double, a: Double, b: Double): Int {
    val y = (l + 16.0) / 116.0
    return xyzToRgb(0.9642 * labInverse(y + a / 500.0), labInverse(y), 0.8249 * labInverse(y - b / 200.0))
}

private fun labInverse(t: Double): Double = if (t > 6.0 / 29.0) t * t * t else (116.0 * t - 16.0) / (24389.0 / 27.0)

private fun xyzToRgb(x: Double, y: Double, z: Double): Int =
    (srgbByte(3.1338561 * x - 1.6168667 * y - 0.4906146 * z) shl 16) or
        (srgbByte(-0.9787684 * x + 1.9161415 * y + 0.0334540 * z) shl 8) or
        srgbByte(0.0719453 * x - 0.2289914 * y + 1.4052427 * z)

internal fun srgbByte(value: Double): Int = unitByte(srgb(value))

internal fun unitByte(value: Double): Int = (value.coerceIn(0.0, 1.0) * 255.0).roundToInt()

private fun srgb(value: Double): Double = when {
    value <= 0.0 -> 0.0
    value >= 1.0 -> 1.0
    value <= 0.0031308 -> 12.92 * value
    else -> 1.055 * value.pow(1.0 / 2.4) - 0.055
}

private fun ByteBuffer.unsigned(at: Int): Int = get(at).toInt() and 255
private fun ByteBuffer.ushort(at: Int): Int = getShort(at).toInt() and 65535
private fun ByteBuffer.fixed(at: Int): Double = getInt(at) / 65536.0

private const val GRAY = 0x47524159
private const val IC_RGB = 0x52474220
private const val CMYK = 0x434d594b
private const val XYZ = 0x58595a20
private const val LAB = 0x4c616220
private const val XYZ_LIMIT = 65535.0 / 32768.0
