package com.lunaexplorer.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.icu.text.BreakIterator
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.View
import android.view.accessibility.CaptioningManager
import androidx.media3.common.text.Cue
import androidx.media3.common.text.HorizontalTextInVerticalContextSpan
import androidx.media3.common.text.RubySpan
import androidx.media3.common.text.TextAnnotation
import androidx.media3.common.text.TextEmphasisSpan
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.lunaexplorer.app.model.SubtitleAppearance
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.tan

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VerticalSubtitleView(context: Context, private val previewSizeSp: Float?) : View(context) {
    private var cues = emptyList<Cue>()
    private var appearance = SubtitleAppearance()
    private var layouts = emptyList<VerticalCueLayout>()

    fun update(cues: List<Cue>, appearance: SubtitleAppearance) {
        if (this.cues == cues && this.appearance == appearance) return
        this.cues = cues
        this.appearance = appearance
        rebuild()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuild()

    private fun rebuild() {
        layouts = if (cues.isEmpty() || width <= 0 || height <= 0) emptyList() else {
            val captions = context.getSystemService(CaptioningManager::class.java)
            val useSystemStyle = !appearance.enabled && captions?.isEnabled == true
            val style = when {
                appearance.enabled -> subtitleCaptionStyle(appearance)
                useSystemStyle -> CaptionStyleCompat.createFromCaptionStyle(captions.userStyle)
                else -> CaptionStyleCompat.DEFAULT
            }
            val scale = when {
                appearance.enabled -> appearance.textSizePercent.coerceIn(50, 200) / 100f
                useSystemStyle -> captions.fontScale
                else -> 1f
            }
            val defaultSize = (previewSizeSp?.let {
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, it, resources.displayMetrics)
            } ?: (height * SubtitleView.DEFAULT_TEXT_SIZE_FRACTION)) * scale
            val margin = if (appearance.enabled) appearance.verticalMarginPercent / 100f
                else SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
            val stroke = resources.displayMetrics.density * 2f *
                (if (appearance.enabled) appearance.outlineThicknessPercent / 100f else 1f)
            cues.mapNotNull { cue ->
                val size = when (cue.textSizeType) {
                    Cue.TEXT_SIZE_TYPE_ABSOLUTE -> cue.textSize
                    Cue.TEXT_SIZE_TYPE_FRACTIONAL, Cue.TEXT_SIZE_TYPE_FRACTIONAL_IGNORE_PADDING -> cue.textSize * height
                    else -> defaultSize
                }
                if (size > 0 && !cue.text.isNullOrEmpty())
                    VerticalCueLayout(cue, width, height, size, margin, style, stroke, resources.displayMetrics.density)
                else null
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for (layout in layouts) layout.draw(canvas)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class VerticalCueLayout(
    cue: Cue, width: Int, height: Int, size: Float, margin: Float,
    style: CaptionStyleCompat, stroke: Float, density: Float,
) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        this.density = density
        color = style.foregroundColor
        typeface = style.typeface
        textSize = size
        bgColor = style.backgroundColor
        if (style.edgeType == CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW) setShadowLayer(stroke, stroke, stroke, style.edgeColor)
        if (style.edgeType == CaptionStyleCompat.EDGE_TYPE_RAISED) setShadowLayer(stroke, -stroke / 2, -stroke / 2, Color.WHITE)
        if (style.edgeType == CaptionStyleCompat.EDGE_TYPE_DEPRESSED) setShadowLayer(stroke, stroke / 2, stroke / 2, Color.WHITE)
    }
    private val text = verticalText(checkNotNull(cue.text))
    private val length = (if (cue.size == Cue.DIMEN_UNSET)
        ceil(Layout.getDesiredWidth(text, paint)).toInt() else (height * cue.size).roundToInt()).coerceIn(1, height)
    private val alignment = cue.multiRowAlignment ?: cue.textAlignment ?: Layout.Alignment.ALIGN_CENTER
    private val layout = textLayout(text, paint, length, alignment)
    private val edge = if (style.edgeType == CaptionStyleCompat.EDGE_TYPE_OUTLINE) {
        val plain = SpannableString(text)
        plain.getSpans(0, plain.length, ForegroundColorSpan::class.java).forEach(plain::removeSpan)
        plain.getSpans(0, plain.length, BackgroundColorSpan::class.java).forEach(plain::removeSpan)
        val edgePaint = TextPaint(paint).also {
            it.color = style.edgeColor
            it.bgColor = Color.TRANSPARENT
            it.style = Paint.Style.FILL_AND_STROKE
            it.strokeJoin = Paint.Join.ROUND
            it.strokeWidth = stroke
        }
        textLayout(plain, edgePaint, length, alignment)
    } else null
    private val rightToLeft = cue.verticalType == Cue.VERTICAL_TYPE_RL
    private val annotations = Array(layout.lineCount) { mutableListOf<ColumnAnnotation>() }
    private val columnWidths = FloatArray(layout.lineCount)
    private val breadth: Float
    private val left: Float
    private val top: Float
    private val window = Paint().apply { color = if (cue.windowColorSet) cue.windowColor else style.windowColor }
    private val shear = tan(Math.toRadians(cue.shearDegrees.toDouble())).toFloat()

    init {
        for (ruby in text.getSpans(0, text.length, RubySpan::class.java)) {
            addAnnotation(text.getSpanStart(ruby), text.getSpanEnd(ruby), ruby.rubyText, ruby.position, .5f)
        }
        for (emphasis in text.getSpans(0, text.length, TextEmphasisSpan::class.java)) {
            val open = emphasis.markFill == TextEmphasisSpan.MARK_FILL_OPEN
            val mark = when (emphasis.markShape) {
                TextEmphasisSpan.MARK_SHAPE_CIRCLE -> if (open) "○" else "●"
                TextEmphasisSpan.MARK_SHAPE_DOT -> if (open) "◦" else "•"
                TextEmphasisSpan.MARK_SHAPE_SESAME -> if (open) "﹆" else "﹅"
                else -> continue
            }
            val from = text.getSpanStart(emphasis)
            val until = text.getSpanEnd(emphasis)
            val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
            breaks.setText(text.subSequence(from, until).toString())
            var start = breaks.first()
            var end = breaks.next()
            while (end != BreakIterator.DONE) {
                if (!text[from + start].isWhitespace()) addAnnotation(from + start, from + end, mark, emphasis.position, .4f)
                start = end
                end = breaks.next()
            }
        }
        for (i in columnWidths.indices) {
            columnWidths[i] = (layout.getLineBottom(i) - layout.getLineTop(i)) + sideSpace(i, true) + sideSpace(i, false)
        }
        breadth = columnWidths.sum()
        val inline = if (cue.position == Cue.DIMEN_UNSET) .5f else cue.position
        top = inline * height - anchorFraction(cue.positionAnchor) * length
        val distance = when {
            cue.line == Cue.DIMEN_UNSET -> width * (1f - margin) - breadth
            cue.lineType == Cue.LINE_TYPE_FRACTION -> width * cue.line - breadth * anchorFraction(cue.lineAnchor)
            cue.line >= 0 -> cue.line * size * 1.2f
            else -> width - (-cue.line - 1) * size * 1.2f - breadth
        }
        left = if (rightToLeft) width - distance - breadth else distance
    }

    private fun sideSpace(line: Int, right: Boolean): Float =
        annotations[line].filter { it.right == right }.maxOfOrNull { it.layout.height.toFloat() } ?: 0f

    private fun addAnnotation(start: Int, end: Int, label: String, position: Int, scale: Float) {
        if (label.isEmpty() || end <= start) return
        val line = layout.getLineForOffset(start)
        val startY = layout.getPrimaryHorizontal(start)
        val endY = if (end >= layout.getLineEnd(line)) layout.getLineRight(line) else layout.getPrimaryHorizontal(end)
        val available = kotlin.math.abs(endY - startY).coerceAtLeast(1f)
        val small = TextPaint(paint).apply { textSize *= scale }
        val annotated = verticalText(label)
        val desired = Layout.getDesiredWidth(annotated, small).coerceAtLeast(1f)
        val reading = textLayout(annotated, small, ceil(desired).toInt().coerceAtLeast(1), Layout.Alignment.ALIGN_CENTER)
        val right = (position != TextAnnotation.POSITION_AFTER) == rightToLeft
        annotations[line].add(ColumnAnnotation(reading, (startY + endY) / 2, (available / desired).coerceAtMost(1f), right))
    }

    fun draw(canvas: Canvas) {
        val saved = canvas.save()
        canvas.translate(left, top)
        if (shear != 0f) canvas.skew(0f, shear)
        if (Color.alpha(window.color) != 0) canvas.drawRect(0f, 0f, breadth, length.toFloat(), window)
        var boundary = if (rightToLeft) breadth else 0f
        for (line in columnWidths.indices) {
            val columnLeft = if (rightToLeft) boundary - columnWidths[line] else boundary
            val baseLeft = columnLeft + sideSpace(line, false)
            val lineTop = layout.getLineTop(line).toFloat()
            val lineBottom = layout.getLineBottom(line).toFloat()
            val baseRight = baseLeft + lineBottom - lineTop
            val body = canvas.save()
            canvas.translate(baseRight, 0f)
            canvas.rotate(90f)
            canvas.translate(0f, -lineTop)
            canvas.clipRect(0f, lineTop, length.toFloat(), lineBottom)
            edge?.draw(canvas)
            layout.draw(canvas)
            canvas.restoreToCount(body)
            for (note in annotations[line]) {
                val annotation = canvas.save()
                canvas.translate(if (note.right) baseRight + note.layout.height else baseLeft, note.center)
                canvas.rotate(90f)
                canvas.scale(note.scale, 1f)
                canvas.translate(-note.layout.width / 2f, 0f)
                note.layout.draw(canvas)
                canvas.restoreToCount(annotation)
            }
            boundary += if (rightToLeft) -columnWidths[line] else columnWidths[line]
        }
        canvas.restoreToCount(saved)
    }
}

private data class ColumnAnnotation(val layout: StaticLayout, val center: Float, val scale: Float, val right: Boolean)

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun anchorFraction(anchor: Int): Float = when (anchor) {
    Cue.ANCHOR_TYPE_END -> 1f
    Cue.ANCHOR_TYPE_MIDDLE -> .5f
    else -> 0f
}

private fun textLayout(text: CharSequence, paint: TextPaint, width: Int, alignment: Layout.Alignment): StaticLayout =
    StaticLayout.Builder.obtain(text, 0, text.length, paint, width).setAlignment(alignment).setIncludePad(false).build()

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun verticalText(source: CharSequence): SpannableString {
    val text = SpannableString(source)
    val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
    breaks.setText(text.toString())
    var start = breaks.first()
    while (start < text.length) {
        var end = breaks.following(start)
        if (end == BreakIterator.DONE) break
        val combined = text.getSpans(start, end, HorizontalTextInVerticalContextSpan::class.java)
            .firstOrNull { text.getSpanEnd(it) > start }
        if (combined != null) end = text.getSpanEnd(combined)
        if (combined != null || isUpright(Character.codePointAt(text, start))) {
            text.setSpan(UprightGlyph(combined != null), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        start = end
    }
    return text
}

private fun isUpright(codePoint: Int): Boolean {
    if (Build.VERSION.SDK_INT >= 29) {
        val orientation = UCharacter.getIntPropertyValue(codePoint, UProperty.VERTICAL_ORIENTATION)
        return orientation == UCharacter.VerticalOrientation.UPRIGHT || orientation == UCharacter.VerticalOrientation.TRANSFORMED_UPRIGHT
    }
    val width = UCharacter.getIntPropertyValue(codePoint, UProperty.EAST_ASIAN_WIDTH)
    return width == UCharacter.EastAsianWidth.WIDE || width == UCharacter.EastAsianWidth.FULLWIDTH ||
        UCharacter.hasBinaryProperty(codePoint, UProperty.EMOJI_PRESENTATION)
}

// StaticLayout shapes sideways runs together. Only upright graphemes and tate-chu-yoko turn back inside a column.
private class UprightGlyph(private val combined: Boolean) : ReplacementSpan() {
    private val drawing = TextPaint()

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) paint.getFontMetricsInt(fm)
        return ceil(paint.textSize).toInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
                      top: Int, y: Int, bottom: Int, paint: Paint) {
        val saved = canvas.save()
        drawing.set(paint)
        drawing.bgColor = (paint as? TextPaint)?.bgColor ?: Color.TRANSPARENT
        if (text is Spanned) for (span in text.getSpans(start, end, CharacterStyle::class.java)) {
            if (span !is MetricAffectingSpan) span.updateDrawState(drawing)
        }
        if (Color.alpha(drawing.bgColor) != 0) {
            val foreground = drawing.color
            drawing.color = drawing.bgColor
            canvas.drawRect(x, top.toFloat(), x + paint.textSize, bottom.toFloat(), drawing)
            drawing.color = foreground
        }
        if (!combined) drawing.fontFeatureSettings = "'vert' 1, 'vrt2' 1"
        val width = drawing.measureText(text, start, end)
        canvas.translate(x + paint.textSize / 2f, y + (paint.ascent() + paint.descent()) / 2f)
        canvas.rotate(-90f)
        if (combined && width > paint.textSize) canvas.scale(paint.textSize / width, 1f)
        canvas.drawText(text, start, end, -width / 2f, -(drawing.ascent() + drawing.descent()) / 2f, drawing)
        canvas.restoreToCount(saved)
    }
}
