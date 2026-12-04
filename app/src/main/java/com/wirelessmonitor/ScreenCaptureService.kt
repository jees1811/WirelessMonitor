package com.wirelessmonitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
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
import android.os.BatteryManager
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
        @Volatile
        var isStreamingActive: Boolean = false

        const val ACTION_START = "com.wirelessmonitor.ACTION_START"
        const val ACTION_STOP = "com.wirelessmonitor.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_UDP_PORT = "udp_port"
        const val EXTRA_WIDTH = "stream_width"
        const val EXTRA_HEIGHT = "stream_height"
        const val EXTRA_BITRATE = "max_bitrate"
        const val EXTRA_FPS = "stream_fps"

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
        const val PACKET_AUDIO_OPUS: Byte = 0x0A
        const val PACKET_VIDEO_FEC: Byte = 0x0B
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var audioRecord: AudioRecord? = null

    private var udpSocket: DatagramSocket? = null
    private var targetAddress: InetAddress? = null
    private var targetPort: Int = DEFAULT_UDP_PORT
    private val socketSendLock = Any()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val isRunning = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)
    private val audioFrameCounter = AtomicInteger(0)

    private var streamWidth = 1400
    private var streamHeight = 1000
    private var streamFps = 60
    private var actualFps = 60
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

        if (isRunning.get()) {
            stopStreaming()
        }

        streamWidth = intent?.getIntExtra(EXTRA_WIDTH, 1400) ?: 1400
        streamHeight = intent?.getIntExtra(EXTRA_HEIGHT, 1000) ?: 1000
        maxBitrate = intent?.getIntExtra(EXTRA_BITRATE, 14_000_000) ?: 14_000_000
        streamFps = (intent?.getIntExtra(EXTRA_FPS, 60) ?: 60).coerceIn(60, 120)
        actualFps = streamFps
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

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stopPendingIntent = PendingIntent.getService(this, 1002, stopIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder
            .setContentTitle("WirelessMonitor Active")
            .setContentText("Streaming ${streamWidth}x${streamHeight} @ ${streamFps} FPS (Opus + FEC)")
            .setSmallIcon(android.R.drawable.ic_media_play)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val stopAction = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                "Stop Stream",
                stopPendingIntent
            ).build()
            builder.addAction(stopAction)
        }

        val notification = builder.build()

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

    private fun getBatteryTelemetry(): Pair<Int, Int> {
        return try {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            Pair(pct.coerceIn(0, 100), tempTenths.coerceIn(0, 1500))
        } catch (_: Exception) {
            Pair(0, 0)
        }
    }

    private fun startStreaming(resultCode: Int, data: Intent, targetIp: String) {
        isRunning.set(true)
        isStreamingActive = true
        acquireLocks()

        Thread({
            try {
                targetAddress = InetAddress.getByName(targetIp)
                udpSocket = DatagramSocket().apply {
                    sendBufferSize = 1024 * 1024
                    trafficClass = 0x10
                }

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, data)
                mediaProjection = projection
                projection?.registerCallback(projectionCallback, mainHandler)

                setupVideoEncoder()
                virtualDisplay = projection?.createVirtualDisplay(
                    "WirelessMonitorStream",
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
        val fpsCandidates = listOf(streamFps, 60).distinct()
        val mimeTypes = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)

        for (fps in fpsCandidates) {
            for (mime in mimeTypes) {
                var codec: MediaCodec? = null
                try {
                    val format = MediaFormat.createVideoFormat(mime, streamWidth, streamHeight).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, currentBitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LATENCY, 1)
                        }
                    }
                    codec = MediaCodec.createEncoderByType(mime)
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    inputSurface = codec.createInputSurface()
                    codec.start()
                    videoEncoder = codec
                    useHevc = (mime == MediaFormat.MIMETYPE_VIDEO_HEVC)
                    actualFps = fps
                    sendStreamMetadata()
                    return
                } catch (_: Exception) {
                    try { codec?.release() } catch (_: Exception) {}
                }
            }
        }
    }

    private fun setupOpusAudioEncoder(): MediaCodec? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        var codec: MediaCodec? = null
        return try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            codec
        } catch (_: Exception) {
            try { codec?.release() } catch (_: Exception) {}
            null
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
        val meta = ByteBuffer.allocate(17 + csdLen).apply {
            put(if (useHevc) 1.toByte() else 0.toByte())
            putInt(streamWidth)
            putInt(streamHeight)
            putInt(currentBitrate)
            putInt(actualFps)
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
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 8_000)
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
                            if (packet.length >= 11) {
                                val bb = ByteBuffer.wrap(buf, 1, 10)
                                val action = bb.get().toInt()
                                val pointerId = bb.get().toInt() and 0xFF
                                val normX = bb.float
                                val normY = bb.float
                                val ratio = streamWidth.toFloat() / streamHeight.toFloat()
                                mainHandler.post {
                                    RemoteInputService.instance?.handleRemoteTouch(action, pointerId, normX, normY, ratio)
                                }
                            }
                        }
                        PACKET_HEARTBEAT -> {
                            if (packet.length >= 13) {
                                val bb = ByteBuffer.wrap(buf, 1, 12)
                                val clientTs = bb.long
                                val dropped = bb.int
                                adjustBitrate(dropped)
                                val (battPct, tempTenths) = getBatteryTelemetry()

                                val ack = ByteBuffer.allocate(16).apply {
                                    put(PACKET_HEARTBEAT_ACK)
                                    putLong(clientTs)
                                    putInt(currentBitrate)
                                    put(battPct.toByte())
                                    putShort(tempTenths.toShort())
                                }.array()
                                targetAddress?.let { addr ->
                                    synchronized(socketSendLock) {
                                        socket.send(DatagramPacket(ack, ack.size, addr, targetPort))
                                    }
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

                val opusCodec = setupOpusAudioEncoder()
                audioEncoder = opusCodec

                val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
                val chunkBytes = if (opusCodec != null) 1920 else 1280

                val recorder = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(maxOf(minBuf, chunkBytes * 4))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()

                audioRecord = recorder
                recorder.startRecording()

                val pcmBuf = ByteArray(chunkBytes)
                val outInfo = MediaCodec.BufferInfo()
                var totalSamples = 0L

                while (isRunning.get()) {
                    val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                    if (read <= 0) continue

                    val encoder = audioEncoder
                    if (encoder != null) {
                        try {
                            val inIdx = encoder.dequeueInputBuffer(5_000)
                            if (inIdx >= 0) {
                                val inBuf = encoder.getInputBuffer(inIdx)
                                inBuf?.clear()
                                inBuf?.put(pcmBuf, 0, read)
                                val ptsUs = (totalSamples * 1_000_000L) / sampleRate
                                encoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                totalSamples += (read / 4)
                            }

                            var outIdx = encoder.dequeueOutputBuffer(outInfo, 0)
                            while (outIdx >= 0) {
                                val outBuf = encoder.getOutputBuffer(outIdx)
                                val isConfig = (outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (!isConfig && outBuf != null && outInfo.size > 0) {
                                    outBuf.position(outInfo.offset)
                                    outBuf.limit(outInfo.offset + outInfo.size)
                                    val opusBytes = ByteArray(outInfo.size)
                                    outBuf.get(opusBytes)
                                    val afid = audioFrameCounter.incrementAndGet()
                                    sendPacketized(PACKET_AUDIO_OPUS, afid, outInfo.presentationTimeUs, opusBytes)
                                }
                                encoder.releaseOutputBuffer(outIdx, false)
                                outIdx = encoder.dequeueOutputBuffer(outInfo, 0)
                            }
                        } catch (_: Exception) {
                            try { encoder.stop(); encoder.release() } catch (_: Exception) {}
                            audioEncoder = null
                        }
                    } else {
                        val safeLen = minOf(read, 1280)
                        val payload = pcmBuf.copyOf(safeLen)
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
        val emitFec = (type == PACKET_VIDEO && totalChunks in 2..64)
        val parityBuf = if (emitFec) ByteArray(MAX_UDP_PAYLOAD) else null
        var parityLenXor = 0

        for (chunkIdx in 0 until totalChunks) {
            val start = chunkIdx * MAX_UDP_PAYLOAD
            val end = minOf(start + MAX_UDP_PAYLOAD, data.size)
            val payloadLen = end - start

            if (parityBuf != null) {
                parityLenXor = parityLenXor xor payloadLen
                for (i in 0 until payloadLen) {
                    parityBuf[i] = (parityBuf[i].toInt() xor data[start + i].toInt()).toByte()
                }
            }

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
                synchronized(socketSendLock) {
                    socket.send(DatagramPacket(raw, raw.size, addr, targetPort))
                }
            } catch (_: Exception) {
            }
        }

        if (parityBuf != null) {
            val fecBuf = ByteBuffer.allocate(17 + parityBuf.size).apply {
                put(PACKET_VIDEO_FEC)
                putInt(frameId)
                putShort(parityLenXor.toShort())
                putShort(totalChunks.toShort())
                putLong(ptsUs)
                put(parityBuf)
            }
            val fecRaw = fecBuf.array()
            try {
                synchronized(socketSendLock) {
                    socket.send(DatagramPacket(fecRaw, fecRaw.size, addr, targetPort))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopStreaming() {
        isStreamingActive = false
        if (!isRunning.getAndSet(false)) return
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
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
