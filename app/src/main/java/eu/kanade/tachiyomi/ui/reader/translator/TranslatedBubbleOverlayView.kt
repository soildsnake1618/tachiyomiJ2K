package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/**
 * Lightweight Canvas overlay that renders translated speech bubbles over the page
 * without running heavy on-device inpainting models.
 */
class TranslatedBubbleOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var imageBounds: (() -> RectF?)? = null

    private var bubbles: List<TranslatedBubble> = emptyList()
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val rect = RectF()
    private val cornerRadiusPx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics
    )
    private val padPx = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics
    )

    fun setBubbles(items: List<TranslatedBubble>) {
        bubbles = items
        visibility = if (items.isEmpty()) GONE else VISIBLE
        invalidate()
    }

    fun clear() {
        bubbles = emptyList()
        visibility = GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bubbles.isEmpty() || width <= 0 || height <= 0) return

        val bounds = imageBounds?.invoke() ?: return
        val viewW = bounds.width()
        val viewH = bounds.height()
        if (viewW <= 0f || viewH <= 0f) return
        canvas.save()
        canvas.clipRect(bounds)
        canvas.translate(bounds.left, bounds.top)

        for (bubble in bubbles) {
            val left = (bubble.xmin / 1000f) * viewW
            val top = (bubble.ymin / 1000f) * viewH
            val right = (bubble.xmax / 1000f) * viewW
            val bottom = (bubble.ymax / 1000f) * viewH
            if (right <= left + 4f || bottom <= top + 4f) continue

            rect.set(left, top, right, bottom)
            bgPaint.color = safeColor(bubble.bgColorHex, Color.WHITE)
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, bgPaint)

            val innerW = (rect.width() - padPx * 2).toInt().coerceAtLeast(16)
            val innerH = (rect.height() - padPx * 2).toInt().coerceAtLeast(16)

            textPaint.color = safeColor(bubble.textColorHex, Color.parseColor("#111111"))
            val alignment = when (bubble.align.lowercase()) {
                "left", "start" -> Layout.Alignment.ALIGN_NORMAL
                "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
                else -> Layout.Alignment.ALIGN_CENTER
            }

            val layout = buildBestFitLayout(bubble.translated, innerW, innerH, alignment)
            val offsetY = rect.top + (rect.height() - layout.height) / 2f

            canvas.save()
            canvas.clipRect(rect)
            canvas.translate(rect.left + padPx, offsetY)
            layout.draw(canvas)
            canvas.restore()
        }
        canvas.restore()
    }

    private fun buildBestFitLayout(
        text: String,
        maxWidth: Int,
        maxHeight: Int,
        alignment: Layout.Alignment,
    ): StaticLayout {
        var low = 1f
        var high = (maxHeight / resources.displayMetrics.scaledDensity).coerceAtLeast(1f)
        var best = makeLayout(text, maxWidth, alignment, low)
        repeat(7) {
            val mid = (low + high) / 2f
            val candidate = makeLayout(text, maxWidth, alignment, mid)
            if (candidate.height <= maxHeight) {
                best = candidate
                low = mid
            } else {
                high = mid
            }
        }
        return best
    }

    private fun makeLayout(
        text: String,
        maxWidth: Int,
        alignment: Layout.Alignment,
        textSizeSp: Float,
    ): StaticLayout {
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, textSizeSp, resources.displayMetrics
        )
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, maxWidth)
            .setAlignment(alignment)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()
    }

    private fun safeColor(hex: String, fallback: Int): Int {
        return runCatching { Color.parseColor(hex) }.getOrDefault(fallback)
    }
}
