package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.TextureView
import com.lunaexplorer.app.playback.PlaybackSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal data class AssSelection(val identity: MediaTrackIdentity, val sidecar: Uri?)

internal enum class AssPlaybackStatus { LOADING, RENDERING, UNAVAILABLE }

internal class AssPlaybackOverlay(
    private val source: PlaybackSource,
    private val subtitleTime: () -> Long,
    private val isPlaying: () -> Boolean,
    private val statusChanged: (AssPlaybackStatus?) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var selection: AssSelection? = null
    private var job: Job? = null
    private var view: TextureView? = null
    var active = true
        set(value) {
            if (field == value) return
            field = value
            requestFrame()
        }
    var videoWidth = 0
    var videoHeight = 0

    fun createView(context: Context) = TextureView(context).apply {
        isOpaque = false
        importantForAccessibility = TextureView.IMPORTANT_FOR_ACCESSIBILITY_NO
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = requestFrame()
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = requestFrame()
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                requestFrame()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        view = this
        requestFrame()
    }

    fun removeView() {
        view = null
        requestFrame()
    }

    fun requestFrame() {
        wake.trySend(Unit)
    }

    fun select(track: AssSelection?) {
        if (selection == track) return
        selection = track
        job?.cancel()
        job = null
        statusChanged(if (track != null) AssPlaybackStatus.LOADING else null)
        if (track != null) job = scope.launch { display(track) }
    }

    private suspend fun display(track: AssSelection) {
        var renderer: LibassRenderer? = null
        var bitmap: Bitmap? = null
        try {
            while (!active || view == null) wake.receive()
            check(LibassRenderer.available)
            val data = if (track.sidecar == null) readAssSubtitles(source, track.identity) else readAssSidecar(source, track.sidecar)
            val native = runInterruptible(Dispatchers.Default) {
                data.authoredOnly()?.let { LibassRenderer(it).also { opened -> renderer = opened } }
            }
            if (native == null) {
                statusChanged(null)
                return
            }
            var previous: Frame? = null
            var redraw = true
            var visible = false
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            while (true) {
                currentCoroutineContext().ensureActive()
                val surface = view
                if (!active || surface == null) {
                    previous = null
                    wake.receive()
                    continue
                }
                val texture = surface.surfaceTexture
                if (texture != null && surface.width > 0 && surface.height > 0) {
                    val scale = minOf(1f, 1920f / maxOf(surface.width, surface.height))
                    val frame = Frame(surface, texture, (surface.width * scale).roundToInt().coerceAtLeast(1),
                        (surface.height * scale).roundToInt().coerceAtLeast(1),
                        videoWidth, videoHeight, subtitleTime())
                    if (previous != frame) {
                        val oldFrame = previous
                        val shown = withContext(Dispatchers.Default) {
                            val pixels = bitmap?.takeIf { it.width == frame.width && it.height == frame.height }
                                ?: Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                                    bitmap?.recycle()
                                    bitmap = it
                                }
                            val changed = native.render(pixels, frame.time, frame.videoWidth, frame.videoHeight)
                            if (changed || redraw || oldFrame == null || oldFrame.texture !== frame.texture ||
                                oldFrame.width != frame.width || oldFrame.height != frame.height)
                                frame.draw(pixels, paint)
                            else true
                        }
                        redraw = !shown
                        if (shown && surface === view) {
                            previous = frame
                            if (!visible) {
                                visible = true
                                statusChanged(AssPlaybackStatus.RENDERING)
                            }
                        }
                    }
                } else {
                    previous = null
                }
                if (isPlaying() || redraw && texture != null) delay(16L) else wake.receive()
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            statusChanged(AssPlaybackStatus.UNAVAILABLE)
        } catch (_: LinkageError) {
            currentCoroutineContext().ensureActive()
            statusChanged(AssPlaybackStatus.UNAVAILABLE)
        } finally {
            withContext(NonCancellable + Dispatchers.Default) {
                bitmap?.recycle()
                renderer?.close()
            }
        }
    }

    override fun close() {
        scope.cancel()
        view = null
    }

    private data class Frame(val view: TextureView, val texture: SurfaceTexture, val width: Int, val height: Int,
        val videoWidth: Int, val videoHeight: Int, val time: Long) {
        fun draw(bitmap: Bitmap, paint: Paint): Boolean {
            val canvas = try { view.lockCanvas() } catch (_: IllegalStateException) { null } ?: return false
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), paint)
            } finally {
                view.unlockCanvasAndPost(canvas)
            }
            return true
        }
    }
}
