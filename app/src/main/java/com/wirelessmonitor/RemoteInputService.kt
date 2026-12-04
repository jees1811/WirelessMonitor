package com.wirelessmonitor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class RemoteInputService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteInputService? = null
    }

    private var activePath: Path? = null
    private var strokeStartTime: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun handleRemoteTouch(action: Int, normX: Float, normY: Float, streamRatio: Float = 1.4f) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels.toFloat()
        val screenH = metrics.heightPixels.toFloat()
        if (screenW <= 0f || screenH <= 0f) return

        // Remap coordinates to account for letterboxing inside the 7:5 stream
        val deviceRatio = screenW / screenH
        val mappedX: Float
        val mappedY: Float

        if (deviceRatio < streamRatio) {
            // Device is narrower than 7:5 (e.g. portrait phone) -> black bars on left & right
            val activeFrac = deviceRatio / streamRatio
            val margin = (1f - activeFrac) * 0.5f
            mappedX = ((normX - margin) / activeFrac).coerceIn(0f, 1f)
            mappedY = normY.coerceIn(0f, 1f)
        } else {
            // Device is wider than 7:5 (e.g. landscape 19.8:9 phone) -> black bars top & bottom
            val activeFrac = streamRatio / deviceRatio
            val margin = (1f - activeFrac) * 0.5f
            mappedX = normX.coerceIn(0f, 1f)
            mappedY = ((normY - margin) / activeFrac).coerceIn(0f, 1f)
        }

        val px = mappedX * screenW
        val py = mappedY * screenH

        when (action) {
            0 -> { // DOWN
                activePath = Path().apply { moveTo(px, py) }
                strokeStartTime = System.currentTimeMillis()
            }
            2 -> { // MOVE
                activePath?.lineTo(px, py)
            }
            1 -> { // UP
                val path = activePath ?: Path().apply { moveTo(px, py) }
                path.lineTo(px, py)
                val duration = (System.currentTimeMillis() - strokeStartTime).coerceIn(15L, 2500L)
                val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGesture(gesture, null, null)
                activePath = null
            }
        }
    }
}
