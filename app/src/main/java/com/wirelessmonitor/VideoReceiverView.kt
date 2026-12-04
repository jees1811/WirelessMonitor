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

    enum class ScaleMode { FIT, FILL, STRETCH }

    private var videoWidth: Int = 1400
    private var videoHeight: Int = 1000
    private var scaleMode: ScaleMode = ScaleMode.FIT

    var onSurfaceReady: ((SurfaceHolder) -> Unit)? = null
    var onSurfaceDestroyed: (() -> Unit)? = null
    var onNormalizedTouch: ((action: Int, pointerId: Int, normX: Float, normY: Float) -> Unit)? = null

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

    fun cycleScaleMode(): ScaleMode {
        scaleMode = when (scaleMode) {
            ScaleMode.FIT -> ScaleMode.FILL
            ScaleMode.FILL -> ScaleMode.STRETCH
            ScaleMode.STRETCH -> ScaleMode.FIT
        }
        post { requestLayout() }
        return scaleMode
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width > 0 && height > 0) {
            val w = width.toFloat()
            val h = height.toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val idx = event.actionIndex
                    val pid = event.getPointerId(idx)
                    val nx = (event.getX(idx) / w).coerceIn(0f, 1f)
                    val ny = (event.getY(idx) / h).coerceIn(0f, 1f)
                    onNormalizedTouch?.invoke(0, pid, nx, ny)
                }

                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until event.pointerCount) {
                        val pid = event.getPointerId(i)
                        val nx = (event.getX(i) / w).coerceIn(0f, 1f)
                        val ny = (event.getY(i) / h).coerceIn(0f, 1f)
                        onNormalizedTouch?.invoke(2, pid, nx, ny)
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    val pid = event.getPointerId(idx)
                    val nx = (event.getX(idx) / w).coerceIn(0f, 1f)
                    val ny = (event.getY(idx) / h).coerceIn(0f, 1f)
                    onNormalizedTouch?.invoke(1, pid, nx, ny)
                }

                MotionEvent.ACTION_CANCEL -> {
                    onNormalizedTouch?.invoke(3, 0, 0f, 0f)
                }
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

        when (scaleMode) {
            ScaleMode.STRETCH -> {
                finalWidth = availableWidth
                finalHeight = availableHeight
            }
            ScaleMode.FILL -> {
                if (viewRatio > targetRatio) {
                    finalWidth = availableWidth
                    finalHeight = (availableWidth / targetRatio).toInt()
                } else {
                    finalHeight = availableHeight
                    finalWidth = (availableHeight * targetRatio).toInt()
                }
            }
            ScaleMode.FIT -> {
                if (viewRatio > targetRatio) {
                    finalHeight = availableHeight
                    finalWidth = (availableHeight * targetRatio).toInt()
                } else {
                    finalWidth = availableWidth
                    finalHeight = (availableWidth / targetRatio).toInt()
                }
            }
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
