package com.fastcam.redmi

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * Hardware SurfaceView that enforces the exact camera stream aspect ratio
 * so the viewfinder matches iPhone's 4:3 (Photo) and 16:9 (Video) framing with zero distortion.
 */
class AutoFitSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : SurfaceView(context, attrs, defStyle) {

    private var aspectRatio = 0.75f // 3:4 in portrait

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val newRatio = width.toFloat() / height.toFloat()
        if (aspectRatio != newRatio) {
            aspectRatio = newRatio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val availWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (availWidth == 0 || availHeight == 0) return

        val finalWidth: Int
        val finalHeight: Int
        if (availWidth.toFloat() / availHeight.toFloat() > aspectRatio) {
            finalHeight = availHeight
            finalWidth = (availHeight * aspectRatio).roundToInt()
        } else {
            finalWidth = availWidth
            finalHeight = (availWidth / aspectRatio).roundToInt()
        }
        setMeasuredDimension(finalWidth, finalHeight)
    }
}
