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
        private const val SEGMENT_DURATION_MS = 16L
        private const val MAX_CONCURRENT_POINTERS = 10
        private const val MAX_CHAIN_SEGMENTS = 2400
    }

    private class PointerState(
        var prevStroke: GestureDescription.StrokeDescription?,
        var lastX: Float,
        var lastY: Float,
        var targetX: Float,
        var targetY: Float,
        var isNew: Boolean,
        var pendingUp: Boolean
    )

    private val pointers = LinkedHashMap<Int, PointerState>()
    private var isGestureInProgress = false
    private var chainSegments = 0

    // Fallback for API 24-25
    private var fallbackPath: Path? = null
    private var fallbackStartTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        resetAllPointers()
    }

    override fun onDestroy() {
        resetAllPointers()
        instance = null
        super.onDestroy()
    }

    private fun resetAllPointers() {
        pointers.clear()
        isGestureInProgress = false
        chainSegments = 0
    }

    fun handleRemoteTouch(
        action: Int,
        pointerId: Int,
        normX: Float,
        normY: Float,
        streamRatio: Float = 1.4f
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels.toFloat()
        val screenH = metrics.heightPixels.toFloat()
        if (screenW <= 0f || screenH <= 0f) return

        val deviceRatio = screenW / screenH
        val mappedX: Float
        val mappedY: Float

        if (deviceRatio < streamRatio) {
            val activeFrac = deviceRatio / streamRatio
            val margin = (1f - activeFrac) * 0.5f
            mappedX = ((normX - margin) / activeFrac).coerceIn(0f, 1f)
            mappedY = normY.coerceIn(0f, 1f)
        } else {
            val activeFrac = streamRatio / deviceRatio
            val margin = (1f - activeFrac) * 0.5f
            mappedX = normX.coerceIn(0f, 1f)
            mappedY = ((normY - margin) / activeFrac).coerceIn(0f, 1f)
        }

        val px = (mappedX * screenW).coerceIn(0f, screenW - 1f)
        val py = (mappedY * screenH).coerceIn(0f, screenH - 1f)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            handleMultiTouch(action, pointerId, px, py)
        } else if (pointerId == 0) {
            handleLegacyTouch(action, px, py)
        }
    }

    private fun handleMultiTouch(action: Int, pointerId: Int, px: Float, py: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        when (action) {
            0 -> { // DOWN / POINTER_DOWN
                if (!pointers.containsKey(pointerId) && pointers.size >= MAX_CONCURRENT_POINTERS) return
                pointers[pointerId] = PointerState(
                    prevStroke = null,
                    lastX = px,
                    lastY = py,
                    targetX = px,
                    targetY = py,
                    isNew = true,
                    pendingUp = false
                )
                if (!isGestureInProgress) {
                    dispatchNextFrame()
                }
            }

            2 -> { // MOVE
                val p = pointers[pointerId] ?: return
                p.targetX = px
                p.targetY = py
                if (!isGestureInProgress) {
                    dispatchNextFrame()
                }
            }

            1 -> { // UP / POINTER_UP
                val p = pointers[pointerId] ?: return
                p.targetX = px
                p.targetY = py
                p.pendingUp = true
                if (!isGestureInProgress) {
                    dispatchNextFrame()
                }
            }

            3 -> { // CANCEL ALL
                for (p in pointers.values) {
                    p.pendingUp = true
                }
                if (!isGestureInProgress) {
                    dispatchNextFrame()
                }
            }
        }
    }

    private fun dispatchNextFrame() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (isGestureInProgress) return
        if (pointers.isEmpty()) {
            chainSegments = 0
            return
        }

        // Gracefully break extremely long continuous chains before Android's 60s gesture limit
        val forceBreak = chainSegments >= MAX_CHAIN_SEGMENTS

        try {
            val builder = GestureDescription.Builder()
            var strokeCount = 0
            val nextStrokes = HashMap<Int, GestureDescription.StrokeDescription>()
            val toRemove = ArrayList<Int>()
            val toReinit = ArrayList<Int>()

            for ((id, p) in pointers) {
                if (p.isNew) {
                    val path = Path().apply {
                        moveTo(p.targetX, p.targetY)
                    }
                    val willContinue = !p.pendingUp && !forceBreak
                    val stroke = GestureDescription.StrokeDescription(
                        path,
                        0L,
                        SEGMENT_DURATION_MS,
                        willContinue
                    )
                    builder.addStroke(stroke)
                    strokeCount++
                    p.lastX = p.targetX
                    p.lastY = p.targetY
                    p.isNew = false
                    if (willContinue) {
                        nextStrokes[id] = stroke
                    } else if (p.pendingUp) {
                        toRemove.add(id)
                    } else {
                        toReinit.add(id)
                    }
                } else {
                    val prev = p.prevStroke
                    if (prev != null) {
                        val path = Path().apply {
                            moveTo(p.lastX, p.lastY)
                            lineTo(p.targetX, p.targetY)
                        }
                        val willContinue = !p.pendingUp && !forceBreak
                        val stroke = prev.continueStroke(
                            path,
                            0L,
                            SEGMENT_DURATION_MS,
                            willContinue
                        )
                        builder.addStroke(stroke)
                        strokeCount++
                        p.lastX = p.targetX
                        p.lastY = p.targetY
                        if (willContinue) {
                            nextStrokes[id] = stroke
                        } else if (p.pendingUp) {
                            toRemove.add(id)
                        } else {
                            toReinit.add(id)
                        }
                    } else {
                        toRemove.add(id)
                    }
                }
            }

            for (id in toRemove) {
                pointers.remove(id)
            }
            for ((id, s) in nextStrokes) {
                pointers[id]?.prevStroke = s
            }
            for (id in toReinit) {
                pointers[id]?.apply {
                    prevStroke = null
                    isNew = true
                }
            }

            if (forceBreak) {
                chainSegments = 0
            } else {
                chainSegments++
            }

            if (strokeCount == 0) {
                chainSegments = 0
                return
            }

            isGestureInProgress = true
            val dispatched = dispatchGesture(builder.build(), object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isGestureInProgress = false
                    if (pointers.isNotEmpty()) {
                        dispatchNextFrame()
                    } else {
                        chainSegments = 0
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    resetAllPointers()
                }
            }, null)

            if (!dispatched) {
                resetAllPointers()
            }
        } catch (_: Exception) {
            resetAllPointers()
        }
    }

    private fun handleLegacyTouch(action: Int, px: Float, py: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        when (action) {
            0 -> {
                fallbackPath = Path().apply { moveTo(px, py) }
                fallbackStartTime = System.currentTimeMillis()
            }
            2 -> {
                fallbackPath?.lineTo(px, py)
            }
            1 -> {
                val path = fallbackPath ?: Path().apply { moveTo(px, py) }
                path.lineTo(px, py)
                val duration = (System.currentTimeMillis() - fallbackStartTime).coerceIn(15L, 2500L)
                val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
                fallbackPath = null
            }
        }
    }
}
