package com.wirelessmonitor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 2001
        private const val REQ_PERMISSIONS = 2002
    }

    private lateinit var ipInput: EditText
    private lateinit var highQualityCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var autoDiscoverBtn: Button

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val isResolvingNsd = AtomicBoolean(false)
    private val beaconListenerRunning = AtomicBoolean(false)
    private var beaconListenSocket: DatagramSocket? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("wm_prefs", Context.MODE_PRIVATE)
        val savedIp = prefs.getString("last_ip", "192.168.") ?: "192.168."

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }

        val title = TextView(this).apply {
            text = "WirelessMonitor 7:5"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val localIpLabel = TextView(this).apply {
            text = "This Device IP: ${getLocalIpAddress()}"
            textSize = 15f
            setTextColor(Color.parseColor("#80CBC4"))
            setPadding(0, 16, 0, 32)
        }

        val receiverHeader = TextView(this).apply {
            text = "1. RECEIVER MODE (OnePlus Pad 2)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val startReceiverBtn = Button(this).apply {
            text = "Open Fullscreen 7:5 Receiver"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, ReceiverActivity::class.java))
            }
        }

        val senderHeader = TextView(this).apply {
            text = "2. SENDER MODE (OnePlus 13)"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 48, 0, 8)
        }

        autoDiscoverBtn = Button(this).apply {
            text = "Searching for OnePlus Pad 2..."
            isEnabled = false
        }

        ipInput = EditText(this).apply {
            hint = "Or enter Receiver IP manually"
            setText(savedIp)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            inputType = InputType.TYPE_CLASS_PHONE
        }

        highQualityCheck = CheckBox(this).apply {
            text = "High Res 1680x1200 (Unchecked = 1400x1000)"
            setTextColor(Color.LTGRAY)
        }

        val enableTouchBtn = Button(this).apply {
            text = "Enable Remote Touch Control (Accessibility)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this@MainActivity, "Enable WirelessMonitor under Downloaded Apps", Toast.LENGTH_LONG).show()
            }
        }

        val startSenderBtn = Button(this).apply {
            text = "Start Low-Latency UDP Stream"
            setOnClickListener {
                val targetIp = ipInput.text.toString().trim()
                if (targetIp.length < 7) {
                    Toast.makeText(this@MainActivity, "Enter or auto-detect Pad 2 IP", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.edit().putString("last_ip", targetIp).apply()
                requestPermissionsAndCapture()
            }
        }

        val stopSenderBtn = Button(this).apply {
            text = "Stop Stream"
            setOnClickListener {
                val stopIntent = Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_STOP
                }
                startService(stopIntent)
                statusText.text = "Status: Stopped"
            }
        }

        statusText = TextView(this).apply {
            text = "Tip: Tap the top-right FPS/Ping HUD on Pad 2 to dim or brighten it."
            textSize = 13f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding(0, 32, 0, 0)
            gravity = Gravity.START
        }

        container.addView(title)
        container.addView(localIpLabel)
        container.addView(receiverHeader)
        container.addView(startReceiverBtn)
        container.addView(senderHeader)
        container.addView(autoDiscoverBtn)
        container.addView(ipInput)
        container.addView(highQualityCheck)
        container.addView(enableTouchBtn)
        container.addView(startSenderBtn)
        container.addView(stopSenderBtn)
        container.addView(statusText)

        scroll.addView(container)
        setContentView(scroll)
        startNsdDiscovery()
        startBeaconListener()
    }

    private fun onReceiverDiscovered(hostIp: String) {
        runOnUiThread {
            if (ipInput.text.toString().trim() != hostIp) {
                ipInput.setText(hostIp)
            }
            autoDiscoverBtn.text = "Found Pad 2 ($hostIp) — Tap to Stream"
            autoDiscoverBtn.isEnabled = true
            autoDiscoverBtn.setOnClickListener {
                getSharedPreferences("wm_prefs", Context.MODE_PRIVATE)
                    .edit().putString("last_ip", hostIp).apply()
                requestPermissionsAndCapture()
            }
        }
    }

    private fun startBeaconListener() {
        beaconListenerRunning.set(true)
        Thread({
            try {
                val socket = DatagramSocket(ScreenCaptureService.DISCOVERY_BEACON_PORT).apply {
                    reuseAddress = true
                    broadcast = true
                }
                beaconListenSocket = socket
                val buf = ByteArray(128)
                val packet = DatagramPacket(buf, buf.size)
                while (beaconListenerRunning.get()) {
                    socket.receive(packet)
                    val msg = String(buf, 0, packet.length, Charsets.UTF_8)
                    if (msg.startsWith("WM_PAD2_READY:")) {
                        val hostIp = packet.address?.hostAddress ?: continue
                        onReceiverDiscovered(hostIp)
                    }
                }
            } catch (_: Exception) {
            }
        }, "WM-BeaconListener").start()
    }

    private fun startNsdDiscovery() {
        try {
            val manager = getSystemService(NSD_SERVICE) as NsdManager
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceType.contains("wirelessmonitor") || service.serviceName.contains("OnePlusPad2")) {
                        if (isResolvingNsd.compareAndSet(false, true)) {
                            @Suppress("DEPRECATION")
                            manager.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                    isResolvingNsd.set(false)
                                }
                                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                    isResolvingNsd.set(false)
                                    @Suppress("DEPRECATION")
                                    val hostIp = serviceInfo.host?.hostAddress ?: return
                                    onReceiverDiscovered(hostIp)
                                }
                            })
                        }
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            manager.discoverServices(ReceiverActivity.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            discoveryListener = listener
        } catch (_: Exception) {}
    }

    private fun requestPermissionsAndCapture() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        } else {
            launchMediaProjectionPrompt()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            launchMediaProjectionPrompt()
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            val targetIp = ipInput.text.toString().trim()
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, data)
                putExtra(ScreenCaptureService.EXTRA_TARGET_IP, targetIp)
                putExtra(ScreenCaptureService.EXTRA_HIGH_QUALITY, highQualityCheck.isChecked)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            statusText.text = "Status: Streaming 7:5 UDP to $targetIp"
        }
    }

    private fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: "Unknown"
                    }
                }
            }
        } catch (_: Exception) {}
        return "Connect Wi-Fi / Hotspot"
    }

    override fun onDestroy() {
        beaconListenerRunning.set(false)
        try { beaconListenSocket?.close() } catch (_: Exception) {}
        try {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
