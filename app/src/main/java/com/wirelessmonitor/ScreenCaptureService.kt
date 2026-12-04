package com.wirelessmonitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.wirelessmonitor.ACTION_START"
        const val ACTION_STOP = "com.wirelessmonitor.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_UDP_PORT = "udp_port"
        const val EXTRA_HIGH_QUALITY = "high_quality"

        const val DEFAULT_UDP_PORT = 50000
        const val DISCOVERY_BEACON_PORT = 50001
        private const val CHANNEL_ID = "wireless_monitor_stream"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_UDP_PAYLOAD = 1360

        const val PACKET_VIDEO: Byte = 0x01
        const val PACKET_AUDIO: Byte = 0x02
        const val PACKET_KEYFRAME_REQ: Byte = 0x03
        const val PACKET_CONFIG: Byte = 0x04
        const val PACKET_TOUCH: Byte = 0x05
        const val PACKET_HEARTBEAT: Byte = 0x07
        const val PACKET_HEARTBEAT_ACK: Byte = 0x08
        const val PACKET_CODEC_CSD: Byte = 0x09
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioRecord: AudioRecord? = null

    private var udpSocket: DatagramSocket? = null
    private var targetAddress: InetAddress? = null
    private var targetPort: Int = DEFAULT_UDP_PORT

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val isRunning = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)
    private val audioFrameCounter = AtomicInteger(0)

    private var streamWidth = 1400
    private var streamHeight = 1000
    private var maxBitrate = 14_000_000
    private var currentBitrate = 14_000_000
    private var useHevc = true
    @Volatile private var cachedConfigNal: ByteArray? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopStreaming()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopStreaming()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        val targetIp = intent?.getStringExtra(EXTRA_TARGET_IP) ?: return START_NOT_STICKY
        targetPort = intent?.getIntExtra(EXTRA_UDP_PORT, DEFAULT_UDP_PORT) ?: DEFAULT_UDP_PORT
        val highQuality = intent?.getBooleanExtra(EXTRA_HIGH_QUALITY, false) ?: false

        // Cleanly terminate any existing session before starting a fresh one
        if (isRunning.get()) {
            stopStreaming()
        }

        if (highQuality) {
            streamWidth = 1680
            streamHeight = 1200
            maxBitrate = 18_000_000
        } else {
            streamWidth = 1400
            streamHeight = 1000
            maxBitrate = 14_000_000
        }
        currentBitrate = maxBitrate

        startForegroundCompat()

        if (resultCode != -1 && data != null) {
            startStreaming(resultCode, data, targetIp)
        }

        return START_STICKY
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Low-Latency Screen Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("WirelessMonitor Active")
                .setContentText("Streaming 7:5 adaptive video, audio & touch")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("WirelessMonitor Active")
                .setContentText("Streaming 7:5 adaptive video, audio & touch")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .build()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WirelessMonitor::StreamLock").apply {
            acquire(4 * 60 * 60 * 1000L)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(lockMode, "WirelessMonitor::LowLatencyWifi").apply {
            acquire()
        }
    }

    private fun startStreaming(resultCode: Int, data: Intent, targetIp: String) {
        isRunning.set(true)
        acquireLocks()

        Thread({
            try {
                targetAddress = InetAddress.getByName(targetIp)
                udpSocket = DatagramSocket().apply {
                    sendBufferSize = 512 * 1024
                    trafficClass = 0x10
                }

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, data)
                mediaProjection = projection
                projection?.registerCallback(projectionCallback, mainHandler)

                setupVideoEncoder()
                virtualDisplay = projection?.createVirtualDisplay(
                    "WirelessMonitor7x5",
                    streamWidth,
                    streamHeight,
                    240,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface,
                    null,
                    mainHandler
                )

                startControlListenerThread()
                startAudioCaptureThread()
                runVideoEncodeLoop()
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                stopStreaming()
            }
        }, "WM-VideoEncode").start()
    }

    private fun setupVideoEncoder() {
        val mimeTypes = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)

        for (mime in mimeTypes) {
            try {
                val format = MediaFormat.createVideoFormat(mime, streamWidth, streamHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, currentBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                    }
                }
                val codec = MediaCodec.createEncoderByType(mime)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                inputSurface = codec.createInputSurface()
                codec.start()
                videoEncoder = codec
                useHevc = (mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
                sendStreamMetadata()
                return
            } catch (_: Exception) {
            }
        }
    }

    private fun adjustBitrate(droppedFrames: Int) {
        val nextBitrate = if (droppedFrames > 1) {
            (currentBitrate * 0.75).toInt().coerceAtLeast(6_000_000)
        } else {
            (currentBitrate + 1_500_000).coerceAtMost(maxBitrate)
        }
        if (nextBitrate != currentBitrate) {
            currentBitrate = nextBitrate
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, currentBitrate)
            }
            try {
                videoEncoder?.setParameters(params)
            } catch (_: Exception) {}
        }
    }

    private fun sendStreamMetadata() {
        val csd = cachedConfigNal
        val csdLen = csd?.size ?: 0
        val meta = ByteBuffer.allocate(13 + csdLen).apply {
            put(if (useHevc) 1.toByte() else 0.toByte())
            putInt(streamWidth)
            putInt(streamHeight)
            putInt(currentBitrate)
            if (csd != null && csdLen > 0) {
                put(csd)
            }
        }.array()
        sendPacketized(PACKET_CONFIG, 0, System.nanoTime() / 1000L, meta)
    }

    private fun runVideoEncodeLoop() {
        val bufferInfo = MediaCodec.BufferInfo()
        val encoder = videoEncoder ?: return

        while (isRunning.get()) {
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outIndex >= 0) {
                val encodedBuffer = encoder.getOutputBuffer(outIndex)
                if (encodedBuffer != null && bufferInfo.size > 0) {
                    encodedBuffer.position(bufferInfo.offset)
                    encodedBuffer.limit(bufferInfo.offset + bufferInfo.size)
                    val bytes = ByteArray(bufferInfo.size)
                    encodedBuffer.get(bytes)

                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (isConfig) {
                        cachedConfigNal = bytes
                        sendStreamMetadata()
                        val fid = frameCounter.incrementAndGet()
                        sendPacketized(PACKET_CODEC_CSD, fid, bufferInfo.presentationTimeUs, bytes)
                    } else {
                        val fid = frameCounter.incrementAndGet()
                        sendPacketized(PACKET_VIDEO, fid, bufferInfo.presentationTimeUs, bytes)
                    }
                }
                encoder.releaseOutputBuffer(outIndex, false)
            }
        }
    }

    private fun startControlListenerThread() {
        Thread({
            val socket = udpSocket ?: return@Thread
            val buf = ByteArray(128)
            val packet = DatagramPacket(buf, buf.size)
            while (isRunning.get()) {
                try {
                    socket.receive(packet)
                    if (packet.length <= 0) continue
                    when (buf[0]) {
                        PACKET_KEYFRAME_REQ -> {
                            sendStreamMetadata()
                            val params = Bundle().apply {
                                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                            }
                            videoEncoder?.setParameters(params)
                        }
                        PACKET_TOUCH -> {
                            if (packet.length >= 10) {
                                val bb = ByteBuffer.wrap(buf, 1, 9)
                                val action = bb.get().toInt()
                                val normX = bb.float
                                val normY = bb.float
                                val ratio = streamWidth.toFloat() / streamHeight.toFloat()
                                mainHandler.post {
                                    RemoteInputService.instance?.handleRemoteTouch(action, normX, normY, ratio)
                                }
                            }
                        }
                        PACKET_HEARTBEAT -> {
                            if (packet.length >= 13) {
                                val bb = ByteBuffer.wrap(buf, 1, 12)
                                val clientTs = bb.long
                                val dropped = bb.int
                                adjustBitrate(dropped)

                                val ack = ByteBuffer.allocate(13).apply {
                                    put(PACKET_HEARTBEAT_ACK)
                                    putLong(clientTs)
                                    putInt(currentBitrate)
                                }.array()
                                targetAddress?.let { addr ->
                                    socket.send(DatagramPacket(ack, ack.size, addr, targetPort))
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }, "WM-ControlListener").start()
    }

    private fun startAudioCaptureThread() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val projection = mediaProjection ?: return

        Thread({
            try {
                val sampleRate = 48000
                val channelConfig = AudioFormat.CHANNEL_IN_STEREO
                val encoding = AudioFormat.ENCODING_PCM_16BIT

                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .build()

                val audioFormat = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
                val chunkBytes = 1920

                val recorder = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(maxOf(minBuf, chunkBytes * 2))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                audioRecord = recorder
                recorder.startRecording()

                val pcmBuf = ByteArray(chunkBytes)
                while (isRunning.get()) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0) {
                        val payload = if (read == pcmBuf.size) pcmBuf else pcmBuf.copyOf(read)
                        val afid = audioFrameCounter.incrementAndGet()
                        sendPacketized(PACKET_AUDIO, afid, System.nanoTime() / 1000L, payload)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, "WM-AudioCapture").start()
    }

    private fun sendPacketized(type: Byte, frameId: Int, ptsUs: Long, data: ByteArray) {
        val socket = udpSocket ?: return
        val addr = targetAddress ?: return
        val totalChunks = ((data.size + MAX_UDP_PAYLOAD - 1) / MAX_UDP_PAYLOAD).coerceAtLeast(1)

        for (chunkIdx in 0 until totalChunks) {
            val start = chunkIdx * MAX_UDP_PAYLOAD
            val end = minOf(start + MAX_UDP_PAYLOAD, data.size)
            val payloadLen = end - start

            val packetBuf = ByteBuffer.allocate(17 + payloadLen).apply {
                put(type)
                putInt(frameId)
                putShort(chunkIdx.toShort())
                putShort(totalChunks.toShort())
                putLong(ptsUs)
                put(data, start, payloadLen)
            }

            val raw = packetBuf.array()
            try {
                socket.send(DatagramPacket(raw, raw.size, addr, targetPort))
            } catch (_: Exception) {
            }
        }
    }

    private fun stopStreaming() {
        if (!isRunning.getAndSet(false)) return
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopStreaming()
        super.onDestroy()
    }
}
