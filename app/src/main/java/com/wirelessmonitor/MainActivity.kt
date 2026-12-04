package com.wirelessmonitor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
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
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 2001
        private const val REQ_PERMISSIONS = 2002
    }

    private lateinit var ipInput: EditText
    private lateinit var highQualityCheck: CheckBox
    private lateinit var statusText: TextView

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

        ipInput = EditText(this).apply {
            hint = "Enter Receiver IP (e.g. 192.168.x.x)"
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
                    Toast.makeText(this@MainActivity, "Enter valid Pad 2 IP address", Toast.LENGTH_SHORT).show()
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
            text = "Tip: Connect Pad 2 to OnePlus 13 5GHz Hotspot for 1ms latency."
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
        container.addView(ipInput)
        container.addView(highQualityCheck)
        container.addView(enableTouchBtn)
        container.addView(startSenderBtn)
        container.addView(stopSenderBtn)
        container.addView(statusText)

        scroll.addView(container)
        setContentView(scroll)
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
}
