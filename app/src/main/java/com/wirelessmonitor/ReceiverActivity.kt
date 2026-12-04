package com.wirelessmonitor

import android.app.Activity
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverActivity : Activity() {

    companion object {
        const val EXTRA_PORT = "udp_port"
        const val SERVICE_TYPE = "_wirelessmonitor._udp."
        const val SERVICE_NAME = "OnePlusPad2Receiver"
    }

    private var receiverView: VideoReceiverView? = null
    private var videoReceiver: VideoReceiver? = null
    private var hudText: TextView? = null
    private var controlsBar: LinearLayout? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val beaconRunning = AtomicBoolean(false)
    private var touchEnabled = true
    private var audioMuted = false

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
            onNormalizedTouch = { action, pointerId, normX, normY ->
                if (touchEnabled) {
                    videoReceiver?.sendTouch(action, pointerId, normX, normY)
                }
            }
        }

        val leftControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                setMargins(16, 16, 16, 16)
            }
        }

        fun makePill(label: String, textColor: Int, addMargin: Boolean): TextView {
            return TextView(this).apply {
                text = label
                textSize = 12f
                setTextColor(textColor)
                setBackgroundColor(Color.parseColor("#66000000"))
                setPadding(18, 10, 18, 10)
                if (addMargin) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = 10 }
                }
            }
        }

        val exit = makePill("✕ Exit", Color.WHITE, false).apply {
            setOnClickListener { finish() }
        }

        val touchToggle = makePill("Touch: ON", Color.parseColor("#80CBC4"), true).apply {
            setOnClickListener {
                touchEnabled = !touchEnabled
                text = if (touchEnabled) "Touch: ON" else "Touch: OFF"
                setTextColor(if (touchEnabled) Color.parseColor("#80CBC4") else Color.GRAY)
            }
        }

        val scaleToggle = makePill("Scale: FIT", Color.parseColor("#FFE082"), true).apply {
            setOnClickListener {
                val nextMode = receiverView?.cycleScaleMode() ?: VideoReceiverView.ScaleMode.FIT
                text = "Scale: ${nextMode.name}"
            }
        }

        val muteToggle = makePill("Sound: ON", Color.parseColor("#B9F6CA"), true).apply {
            setOnClickListener {
                audioMuted = !audioMuted
                videoReceiver?.setMuted(audioMuted)
                text = if (audioMuted) "Sound: OFF" else "Sound: ON"
                setTextColor(if (audioMuted) Color.GRAY else Color.parseColor("#B9F6CA"))
            }
        }

        leftControls.addView(exit)
        leftControls.addView(touchToggle)
        leftControls.addView(scaleToggle)
        leftControls.addView(muteToggle)

        val hud = TextView(this).apply {
            text = "Waiting for OnePlus 13..."
            textSize = 12f
            setTextColor(Color.parseColor("#B9F6CA"))
            setBackgroundColor(Color.parseColor("#66000000"))
            setPadding(16, 10, 16, 10)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(16, 16, 16, 16)
            }
            setOnClickListener {
                val nextAlpha = if (alpha > 0.5f) 0.12f else 1.0f
                alpha = nextAlpha
                controlsBar?.alpha = nextAlpha
            }
        }

        receiverView = view
        hudText = hud
        controlsBar = leftControls
        root.addView(view)
        root.addView(leftControls)
        root.addView(hud)
        setContentView(root)
        enterFullscreen()
        registerNsdService(port)
        startUdpBeacon(port)
    }

    override fun onResume() {
        super.onResume()
        enterFullscreen()
        videoReceiver?.triggerReconnectBurst()
    }

    private fun startUdpBeacon(port: Int) {
        beaconRunning.set(true)
        Thread({
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { broadcast = true }
                val msg = "WM_PAD2_READY:$port".toByteArray(Charsets.UTF_8)
                val broadcastAddr = InetAddress.getByName("255.255.255.255")
                val packet = DatagramPacket(msg, msg.size, broadcastAddr, ScreenCaptureService.DISCOVERY_BEACON_PORT)
                while (beaconRunning.get()) {
                    try {
                        socket.send(packet)
                    } catch (_: Exception) {}
                    Thread.sleep(1000)
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }, "WM-UdpBeacon").start()
    }

    private fun registerNsdService(port: Int) {
        try {
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            val manager = getSystemService(NSD_SERVICE) as NsdManager
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {}
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            registrationListener = listener
        } catch (_: Exception) {}
    }

    private fun startReceiver(holder: SurfaceHolder, port: Int) {
        videoReceiver?.stop()
        videoReceiver = VideoReceiver(
            surface = holder.surface,
            listenPort = port,
            onResolutionChanged = { w, h ->
                receiverView?.setVideoAspectRatio(w, h)
            },
            onStatsUpdated = { fps, pingMs, mbps, audioMode, battPct, tempTenths ->
                runOnUiThread {
                    val thermal = if (battPct > 0 || tempTenths > 0) {
                        String.format(" | %.1f°C %d%%", tempTenths / 10f, battPct)
                    } else {
                        ""
                    }
                    hudText?.text = String.format(
                        "%d FPS | %d ms | %.1f Mbps | %s%s",
                        fps,
                        pingMs,
                        mbps,
                        audioMode,
                        thermal
                    )
                }
            }
        ).also {
            it.setMuted(audioMuted)
            it.start()
        }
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
        beaconRunning.set(false)
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Exception) {}
        videoReceiver?.stop()
        super.onDestroy()
    }
}
