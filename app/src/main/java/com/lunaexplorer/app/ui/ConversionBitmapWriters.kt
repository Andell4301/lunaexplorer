package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun writeConversionBmp(bitmap: Bitmap, output: OutputStream, checkCancelled: () -> Unit) {
    val stride = (bitmap.width * 3 + 3) and -4
    val pixelBytes = stride * bitmap.height
    val header = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN)
    header.put('B'.code.toByte()).put('M'.code.toByte()).putInt(54 + pixelBytes).putInt(0).putInt(54)
    header.putInt(40).putInt(bitmap.width).putInt(bitmap.height).putShort(1).putShort(24)
    header.putInt(0).putInt(pixelBytes)
    output.write(header.array())
    val pixels = IntArray(bitmap.width)
    val row = ByteArray(stride)
    for (y in bitmap.height - 1 downTo 0) {
        checkCancelled()
        bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
        var at = 0
        for (pixel in pixels) {
            row[at++] = pixel.toByte()
            row[at++] = (pixel ushr 8).toByte()
            row[at++] = (pixel ushr 16).toByte()
        }
        output.write(row)
    }
}

internal fun writeConversionTiff(bitmap: Bitmap, output: OutputStream, checkCancelled: () -> Unit) {
    val alpha = bitmap.hasAlpha()
    val channels = if (alpha) 4 else 3
    val entries = if (alpha) 11 else 10
    val channelBitsOffset = 8 + 2 + entries * 12 + 4
    val dataOffset = channelBitsOffset + channels * 2
    val tiff = DataOutputStream(output)
    tiff.writeShort(0x4d4d)
    tiff.writeShort(42)
    tiff.writeInt(8)
    tiff.writeShort(entries)
    fun longTag(tag: Int, value: Int) {
        tiff.writeShort(tag)
        tiff.writeShort(4)
        tiff.writeInt(1)
        tiff.writeInt(value)
    }
    fun shortTag(tag: Int, value: Int) {
        tiff.writeShort(tag)
        tiff.writeShort(3)
        tiff.writeInt(1)
        tiff.writeShort(value)
        tiff.writeShort(0)
    }
    longTag(256, bitmap.width)
    longTag(257, bitmap.height)
    tiff.writeShort(258)
    tiff.writeShort(3)
    tiff.writeInt(channels)
    tiff.writeInt(channelBitsOffset)
    shortTag(259, 1)
    shortTag(262, 2)
    longTag(273, dataOffset)
    shortTag(277, channels)
    longTag(278, bitmap.height)
    longTag(279, bitmap.width * bitmap.height * channels)
    shortTag(284, 1)
    if (alpha) shortTag(338, 2)
    tiff.writeInt(0)
    repeat(channels) { tiff.writeShort(8) }
    val pixels = IntArray(bitmap.width)
    val row = ByteArray(bitmap.width * channels)
    repeat(bitmap.height) { y ->
        checkCancelled()
        bitmap.getPixels(pixels, 0, bitmap.width, 0, y, bitmap.width, 1)
        var at = 0
        for (pixel in pixels) {
            row[at++] = (pixel ushr 16).toByte()
            row[at++] = (pixel ushr 8).toByte()
            row[at++] = pixel.toByte()
            if (alpha) row[at++] = (pixel ushr 24).toByte()
        }
        tiff.write(row)
    }
}
