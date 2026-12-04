package com.wirelessmonitor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class RemoteInputService : AccessibilityService() {

    companion object {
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

    fun handleRemoteTouch(action: Int, normX: Float, normY: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val metrics = resources.displayMetrics
        val px = (normX.coerceIn(0f, 1f) * metrics.widthPixels)
        val py = (normY.coerceIn(0f, 1f) * metrics.heightPixels)

        when (action) {
            0 -> { // DOWN
                activePath = Path().apply { moveTo(px, py) }
                strokeStartTime = System.currentTimeMillis()
            }
            2 -> { // MOVE
                activePath?.lineTo(px, py)
            }
            1 -> { // UP -> dispatch complete gesture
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
