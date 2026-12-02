package com.lunaexplorer.app.ui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.Size
import androidx.compose.ui.geometry.Offset

internal data class PhotoStroke(val points: List<Offset>, val width: Float, val color: Int) {
    val left = points.minOf { it.x }
    val top = points.minOf { it.y }
    val right = points.maxOf { it.x }
    val bottom = points.maxOf { it.y }
}

internal fun drawPhotoStrokes(canvas: Canvas, size: Size, position: Matrix, strokes: List<PhotoStroke>,
    checkCancelled: () -> Unit = {}) {
    if (strokes.isEmpty()) return
    val saved = canvas.save()
    try {
        canvas.concat(position)
        val clip = canvas.clipBounds
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val shortSide = minOf(size.width, size.height)
        for (stroke in strokes) {
            checkCancelled()
            val diameter = stroke.width * shortSide
            val margin = diameter / 2f + 1f
            if (stroke.right * size.width + margin <= clip.left || stroke.left * size.width - margin >= clip.right ||
                stroke.bottom * size.height + margin <= clip.top || stroke.top * size.height - margin >= clip.bottom) continue
            paint.color = stroke.color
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
