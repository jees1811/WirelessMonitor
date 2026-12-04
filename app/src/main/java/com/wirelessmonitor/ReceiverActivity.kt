package com.wirelessmonitor

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout

class ReceiverActivity : Activity() {

    companion object {
        const val EXTRA_PORT = "udp_port"
    }

    private var receiverView: VideoReceiverView? = null
    private var videoReceiver: VideoReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val port = intent.getIntExtra(EXTRA_PORT, ScreenCaptureService.DEFAULT_UDP_PORT)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        val view = VideoReceiverView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            onSurfaceReady = { holder: SurfaceHolder ->
                startReceiver(holder, port)
            }
            onSurfaceDestroyed = {
                videoReceiver?.stop()
                videoReceiver = null
            }
            onNormalizedTouch = { action, normX, normY ->
                videoReceiver?.sendTouch(action, normX, normY)
            }
        }

        receiverView = view
        root.addView(view)
        setContentView(root)
        enterFullscreen()
    }

    private fun startReceiver(holder: SurfaceHolder, port: Int) {
        videoReceiver?.stop()
        videoReceiver = VideoReceiver(holder.surface, port) { w, h ->
            receiverView?.setVideoAspectRatio(w, h)
        }.also { it.start() }
    }

    private fun enterFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    override fun onDestroy() {
        videoReceiver?.stop()
        super.onDestroy()
    }
}
