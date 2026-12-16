package com.resolutionstudy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Draws a bitmap scaled to fit, keeping its aspect ratio. Scaling up uses nearest
 * neighbour so every output pixel stays a crisp square. Software layer so very large
 * bitmaps (a full-resolution photo) are not limited by GPU texture size.
 */
class PixelView(context: Context) : View(context) {

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    var placeholder: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** When true, shrinking (never enlarging) is smoothed. Used for the original only. */
    var smoothDownscale: Boolean = false

    private val bitmapPaint = Paint().apply {
        isAntiAlias = false
        isDither = false
        isFilterBitmap = false
    }
    private val outlinePaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#3A3E44")
        strokeWidth = resources.displayMetrics.density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A8E95")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics
        )
    }
    private val dst = Rect()

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        setBackgroundColor(Color.parseColor("#16181B"))
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap
        if (b == null) {
            val lines = placeholder.split("\n")
            val lineHeight = textPaint.fontSpacing
            val centerOffset = (textPaint.ascent() + textPaint.descent()) / 2f
            var y = height / 2f - (lines.size - 1) * lineHeight / 2f - centerOffset
            for (line in lines) {
                canvas.drawText(line, width / 2f, y, textPaint)
                y += lineHeight
            }
            return
        }

        val scale = min(width.toFloat() / b.width, height.toFloat() / b.height)
        val dw = max(1, (b.width * scale).roundToInt())
        val dh = max(1, (b.height * scale).roundToInt())
        val left = (width - dw) / 2
        val top = (height - dh) / 2
        dst.set(left, top, left + dw, top + dh)

        bitmapPaint.isFilterBitmap = smoothDownscale && scale < 1f
        canvas.drawBitmap(b, null, dst, bitmapPaint)
        canvas.drawRect(
            dst.left - 0.5f, dst.top - 0.5f, dst.right + 0.5f, dst.bottom + 0.5f, outlinePaint
        )
    }
}
