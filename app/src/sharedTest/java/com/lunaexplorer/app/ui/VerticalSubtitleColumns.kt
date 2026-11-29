package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import androidx.media3.common.text.Cue
import androidx.media3.common.text.RubySpan
import androidx.media3.common.text.TextAnnotation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun checkVerticalSubtitleColumns(context: Context) {
    val view = LunaSubtitleView(context)
    val text = SpannableString("山海\nABC").apply {
        setSpan(ForegroundColorSpan(Color.RED), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(Color.GREEN), 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(Color.BLUE), 3, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(RubySpan("やま", TextAnnotation.POSITION_BEFORE), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    fun bounds(bitmap: Bitmap, color: Int): android.graphics.Rect {
        val result = android.graphics.Rect()
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            if (bitmap.getPixel(x, y) == color) result.union(x, y, x + 1, y + 1)
        }
        assertFalse("Missing color ${color.toUInt().toString(16)}", result.isEmpty)
        return result
    }
    for (direction in listOf(Cue.VERTICAL_TYPE_RL, Cue.VERTICAL_TYPE_LR)) {
        view.setCues(listOf(Cue.Builder().setText(text).setVerticalType(direction)
            .setTextSize(40f, Cue.TEXT_SIZE_TYPE_ABSOLUTE).setPosition(.1f)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START).setLine(.5f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_MIDDLE).build()))
        val exact = View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY)
        view.measure(exact, exact)
        view.layout(0, 0, 360, 360)
        val frame = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(frame))
        val first = bounds(frame, Color.RED)
        val second = bounds(frame, Color.GREEN)
        val latin = bounds(frame, Color.BLUE)
        val ruby = bounds(frame, Color.WHITE)
        assertTrue(first.bottom <= second.top)
        assertTrue(latin.height() > latin.width())
        if (direction == Cue.VERTICAL_TYPE_RL) {
            assertTrue(latin.right <= second.left + 2)
            assertTrue(ruby.left >= second.right - 2)
        } else {
            assertTrue(latin.left >= second.right - 2)
            assertTrue(ruby.right <= second.left + 2)
        }
    }
    view.setCues(null)
    val empty = Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)
    view.draw(Canvas(empty))
    assertTrue(empty.sameAs(Bitmap.createBitmap(360, 360, Bitmap.Config.ARGB_8888)))
}
