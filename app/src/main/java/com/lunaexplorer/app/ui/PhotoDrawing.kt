package com.lunaexplorer.app.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Size
import androidx.compose.ui.geometry.Offset
import kotlin.math.ceil

internal data class PhotoStroke(val points: List<Offset>, val width: Float, val color: Int, val erase: Boolean = false) {
    val left = points.minOf { it.x }
    val top = points.minOf { it.y }
    val right = points.maxOf { it.x }
    val bottom = points.maxOf { it.y }
}

internal enum class PhotoTextFont(val label: String, val typeface: Typeface) {
    SANS("Sans serif", Typeface.SANS_SERIF), SERIF("Serif", Typeface.SERIF), MONOSPACE("Monospace", Typeface.MONOSPACE),
}

internal data class PhotoTextStyle(
    val color: Int = -1,
    val size: Float = .08f,
    val font: PhotoTextFont = PhotoTextFont.SANS,
    val bold: Boolean = false,
    val italic: Boolean = false,
)

internal data class PhotoText(
    val id: Int,
    val text: String,
    val position: Offset,
    val style: PhotoTextStyle = PhotoTextStyle(),
    val turns: Int = 0,
    val mirrored: Boolean = false,
)

internal fun drawPhotoStrokes(canvas: Canvas, size: Size, position: Matrix, strokes: List<PhotoStroke>,
    checkCancelled: () -> Unit = {}) {
    if (strokes.isEmpty()) return
    val shortSide = minOf(size.width, size.height)
    val saved = canvas.save()
    try {
        canvas.concat(position)
        val clip = canvas.clipBounds
        fun visible(stroke: PhotoStroke): Boolean {
            val margin = stroke.width * shortSide / 2f + 1f
            return stroke.right * size.width + margin > clip.left && stroke.left * size.width - margin < clip.right &&
                stroke.bottom * size.height + margin > clip.top && stroke.top * size.height - margin < clip.bottom
        }
        // CLEAR applies to the drawing layer while leaving the underlying photo intact.
        if (strokes.any { it.erase && visible(it) }) canvas.saveLayer(null, null)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (stroke in strokes) {
            checkCancelled()
            if (!visible(stroke)) continue
            val diameter = stroke.width * shortSide
            paint.color = if (stroke.erase) Color.BLACK else stroke.color
            paint.xfermode = if (stroke.erase) eraseStroke else null
            val start = stroke.points.first()
            if (stroke.points.size == 1) {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(start.x * size.width, start.y * size.height, diameter / 2f, paint)
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = diameter
                val path = Path().apply {
                    moveTo(start.x * size.width, start.y * size.height)
                    for (index in 1 until stroke.points.size) {
                        val point = stroke.points[index]
                        lineTo(point.x * size.width, point.y * size.height)
                    }
                }
                canvas.drawPath(path, paint)
            }
        }
    } finally {
        canvas.restoreToCount(saved)
    }
}

private val eraseStroke = PorterDuffXfermode(PorterDuff.Mode.CLEAR)

internal fun drawPhotoText(canvas: Canvas, size: Size, position: Matrix, texts: List<PhotoText>,
    checkCancelled: () -> Unit = {}) {
    if (texts.isEmpty()) return
    val saved = canvas.save()
    try {
        canvas.concat(position)
        for (label in texts) {
            checkCancelled()
            val style = label.style
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = style.color
                textSize = (style.size * minOf(size.width, size.height)).coerceAtLeast(1f)
                typeface = Typeface.create(style.font.typeface, when {
                    style.bold && style.italic -> Typeface.BOLD_ITALIC
                    style.bold -> Typeface.BOLD
                    style.italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                })
            }
            val maxWidth = if (label.turns % 2 == 0) size.width else size.height
            val width = ceil(Layout.getDesiredWidth(label.text, paint)).toInt().coerceIn(1, maxWidth)
            val layout = StaticLayout.Builder.obtain(label.text, 0, label.text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
            val labelState = canvas.save()
            try {
                canvas.translate(label.position.x * size.width, label.position.y * size.height)
                canvas.rotate(-label.turns * 90f)
                if (label.mirrored) canvas.scale(-1f, 1f)
                canvas.translate(-layout.width / 2f, -layout.height / 2f)
                layout.draw(canvas)
            } finally {
                canvas.restoreToCount(labelState)
            }
        }
    } finally {
        canvas.restoreToCount(saved)
    }
}
