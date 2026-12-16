package com.fastcam.redmi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

class FocusSquareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val strokePx = 1.5f * resources.displayMetrics.density
    private val tickPx = 5.5f * resources.displayMetrics.density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = strokePx
        val l = pad
        val t = pad
        val r = width - pad
        val b = height - pad
        val cx = width / 2f
        val cy = height / 2f

        // Outer square
        canvas.drawRect(l, t, r, b, paint)
        // Four iOS inward midpoint ticks
        canvas.drawLine(cx, t, cx, t + tickPx, paint)
        canvas.drawLine(cx, b, cx, b - tickPx, paint)
        canvas.drawLine(l, cy, l + tickPx, cy, paint)
        canvas.drawLine(r, cy, r - tickPx, cy, paint)
    }
}
