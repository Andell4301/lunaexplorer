package com.lunaexplorer.app.ui

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException

internal class LibassRenderer(data: AssSubtitleData) : AutoCloseable {
    private var handle = 0L
    private var lastBitmap: Bitmap? = null
    private var pixels = IntArray(0)

    init {
        check(available) { "ASS subtitle rendering is unavailable" }
        val session = LibassNative.create()
        check(session != 0L) { "ASS subtitle renderer could not start" }
        try {
            fun checkInterrupted() {
                if (Thread.currentThread().isInterrupted) throw CancellationException()
            }
            data.fonts.forEach { font ->
                checkInterrupted()
                LibassNative.addFont(session, font.name, font.bytes)
            }
            val script = data.script
            val loaded = if (script != null) LibassNative.readScript(session, script)
                else LibassNative.setHeader(session, requireNotNull(data.codecPrivate))
            check(loaded) { "The ASS subtitle track could not be read" }
            data.events.forEach { event ->
                checkInterrupted()
                LibassNative.addEvent(session, event.bytes, event.startMs, event.durationMs)
            }
            handle = session
        } finally {
            if (handle == 0L) LibassNative.close(session)
        }
    }

    @Synchronized
    fun render(bitmap: Bitmap, timeMs: Long, videoWidth: Int, videoHeight: Int): Boolean {
        check(handle != 0L)
        require(bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888)
        val width = bitmap.width
        val height = bitmap.height
        require(width.toLong() * height <= 16L * 1024 * 1024)
        if (pixels.size != width * height) {
            pixels.fill(0)
            pixels = IntArray(width * height)
        }
        val changed = LibassNative.render(handle, width, height, videoWidth, videoHeight, timeMs, bitmap !== lastBitmap, pixels)
        if (changed) {
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            lastBitmap = bitmap
        }
        return changed
    }

    @Synchronized
    override fun close() {
        if (handle == 0L) return
        LibassNative.close(handle)
        handle = 0
        pixels.fill(0)
        pixels = IntArray(0)
        lastBitmap = null
    }

    companion object {
        val available: Boolean get() = LibassNative.loaded
    }
}

private object LibassNative {
    val loaded = try {
        System.loadLibrary("luna_ass")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    external fun create(): Long
    external fun close(handle: Long)
    external fun setHeader(handle: Long, header: ByteArray): Boolean
    external fun readScript(handle: Long, script: ByteArray): Boolean
    external fun addFont(handle: Long, name: String, data: ByteArray)
    external fun addEvent(handle: Long, data: ByteArray, startMs: Long, durationMs: Long)
    external fun render(handle: Long, width: Int, height: Int, videoWidth: Int, videoHeight: Int, timeMs: Long,
        force: Boolean, pixels: IntArray): Boolean
}
