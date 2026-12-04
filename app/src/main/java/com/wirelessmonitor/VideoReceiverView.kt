package com.wirelessmonitor

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView

class VideoReceiverView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    private var videoWidth: Int = 1400
    private var videoHeight: Int = 1000

    var onSurfaceReady: ((SurfaceHolder) -> Unit)? = null
    var onSurfaceDestroyed: (() -> Unit)? = null
    var onNormalizedTouch: ((action: Int, normX: Float, normY: Float) -> Unit)? = null

    init {
        holder.addCallback(this)
        keepScreenOn = true
    }

    fun setVideoAspectRatio(width: Int, height: Int) {
        if (width > 0 && height > 0 && (videoWidth != width || videoHeight != height)) {
            videoWidth = width
            videoHeight = height
            post { requestLayout() }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width > 0 && height > 0) {
            val normX = (event.x / width.toFloat()).coerceIn(0f, 1f)
            val normY = (event.y / height.toFloat()).coerceIn(0f, 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> onNormalizedTouch?.invoke(0, normX, normY)
                MotionEvent.ACTION_MOVE -> onNormalizedTouch?.invoke(2, normX, normY)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onNormalizedTouch?.invoke(1, normX, normY)
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val availableHeight = MeasureSpec.getSize(heightMeasureSpec)

        if (availableWidth == 0 || availableHeight == 0 || videoWidth == 0 || videoHeight == 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val targetRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val viewRatio = availableWidth.toFloat() / availableHeight.toFloat()

        val finalWidth: Int
        val finalHeight: Int

        if (viewRatio > targetRatio) {
            finalHeight = availableHeight
            finalWidth = (availableHeight * targetRatio).toInt()
        } else {
            finalWidth = availableWidth
            finalHeight = (availableWidth / targetRatio).toInt()
        }

        setMeasuredDimension(finalWidth, finalHeight)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        onSurfaceReady?.invoke(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyed?.invoke()
    }
}
