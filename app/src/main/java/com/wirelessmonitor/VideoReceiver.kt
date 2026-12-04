package com.wirelessmonitor

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoReceiver(
    private val surface: Surface,
    private val listenPort: Int = ScreenCaptureService.DEFAULT_UDP_PORT,
    private val onResolutionChanged: (Int, Int) -> Unit,
    private val onStatsUpdated: ((fps: Int, pingMs: Long, bitrateMbps: Float) -> Unit)? = null
) {
    private val isRunning = AtomicBoolean(false)
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private var telemetryScheduler: ScheduledExecutorService? = null

    private var udpSocket: DatagramSocket? = null
    private var videoDecoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null

    @Volatile private var senderAddress: InetAddress? = null
    @Volatile private var senderPort: Int = listenPort

    private var currentMime = MediaFormat.MIMETYPE_VIDEO_HEVC
    private var currentWidth = 1400
    private var currentHeight = 1000
    private var decoderConfiguredWithCsd = false

    private var activeFrameId = -1
    private var activeFrameType: Byte = ScreenCaptureService.PACKET_VIDEO
    private var activeChunks: Array<ByteArray?>? = null
    private var receivedChunkCount = 0
    private var lastKeyframeReqTime = 0L

    private val decodedFramesCounter = AtomicInteger(0)
    private val droppedFramesCounter = AtomicInteger(0)
    @Volatile private var lastPingMs = 0L
    @Volatile private var currentBitrateBps = 14_000_000

    fun start() {
        if (isRunning.getAndSet(true)) return
        initAudioTrack()
        initDecoder(currentMime, currentWidth, currentHeight, null)

        telemetryScheduler = Executors.newSingleThreadScheduledExecutor().also { sched ->
            sched.scheduleAtFixedRate({
                val fps = decodedFramesCounter.getAndSet(0) * 2
                val dropped = droppedFramesCounter.getAndSet(0)
                sendHeartbeat(dropped)
                if (fps == 0 && senderAddress != null) {
                    requestKeyframe()
                }
                onStatsUpdated?.invoke(fps, lastPingMs, currentBitrateBps / 1_000_000f)
            }, 500, 500, TimeUnit.MILLISECONDS)
        }

        Thread({
            try {
                val socket = DatagramSocket(listenPort).apply {
                    receiveBufferSize = 1024 * 1024
                    trafficClass = 0x10
                }
                udpSocket = socket
                val buf = ByteArray(2048)
                val packet = DatagramPacket(buf, buf.size)

                while (isRunning.get()) {
                    socket.receive(packet)
                    senderAddress = packet.address
                    senderPort = packet.port
                    if (packet.length >= 13 && buf[0] == ScreenCaptureService.PACKET_HEARTBEAT_ACK) {
                        val bb = ByteBuffer.wrap(buf, 1, 12)
                        val sentTs = bb.long
                        currentBitrateBps = bb.int
                        lastPingMs = ((System.nanoTime() - sentTs) / 1_000_000L).coerceAtLeast(1L)
                    } else if (packet.length >= 17) {
                        handlePacket(buf, packet.length)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, "WM-VideoReceive").start()
    }

    private fun sendHeartbeat(droppedFrames: Int) {
        val addr = senderAddress ?: return
        val socket = udpSocket ?: return
        val payload = ByteBuffer.allocate(13).apply {
            put(ScreenCaptureService.PACKET_HEARTBEAT)
            putLong(System.nanoTime())
            putInt(droppedFrames)
        }.array()
        controlExecutor.execute {
            try {
                socket.send(DatagramPacket(payload, payload.size, addr, senderPort))
            } catch (_: Exception) {}
        }
    }

    fun sendTouch(action: Int, normX: Float, normY: Float) {
        val addr = senderAddress ?: return
        val socket = udpSocket ?: return
        val payload = ByteBuffer.allocate(10).apply {
            put(ScreenCaptureService.PACKET_TOUCH)
            put(action.toByte())
            putFloat(normX)
            putFloat(normY)
        }.array()
        controlExecutor.execute {
            try {
                socket.send(DatagramPacket(payload, payload.size, addr, senderPort))
            } catch (_: Exception) {}
        }
    }

    private fun initDecoder(mime: String, width: Int, height: Int, csdBytes: ByteArray?) {
        try {
            videoDecoder?.stop()
            videoDecoder?.release()
        } catch (_: Exception) {}

        try {
            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (csdBytes != null && csdBytes.isNotEmpty()) {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csdBytes))
                    decoderConfiguredWithCsd = true
                } else {
                    decoderConfiguredWithCsd = false
                }
            }
            val decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, surface, null, 0)
            decoder.start()
            videoDecoder = decoder
            currentMime = mime
            currentWidth = width
            currentHeight = height
            onResolutionChanged(width, height)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun initAudioTrack() {
        try {
            val sampleRate = 48000
            val channelOut = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)

            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelOut)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }

            audioTrack = builder.build().apply { play() }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun handlePacket(raw: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(raw, 0, length)
        val type = bb.get()
        val frameId = bb.int
        val chunkIdx = bb.short.toInt() and 0xFFFF
        val totalChunks = bb.short.toInt() and 0xFFFF
        val ptsUs = bb.long

        val payloadLen = length - 17
        if (payloadLen <= 0) return
        val payload = ByteArray(payloadLen)
        bb.get(payload)

        when (type) {
            ScreenCaptureService.PACKET_CONFIG -> {
                if (payload.size >= 13) {
                    val cfg = ByteBuffer.wrap(payload)
                    val isHevc = cfg.get() == 1.toByte()
                    val w = cfg.int
                    val h = cfg.int
                    currentBitrateBps = cfg.int
                    val csdLen = payload.size - 13
                    val csd = if (csdLen > 0) ByteArray(csdLen).also { cfg.get(it) } else null
                    val targetMime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                    if (targetMime != currentMime || w != currentWidth || h != currentHeight || (!decoderConfiguredWithCsd && csd != null)) {
                        initDecoder(targetMime, w, h, csd)
                    }
                }
            }

            ScreenCaptureService.PACKET_VIDEO, ScreenCaptureService.PACKET_CODEC_CSD -> {
                if (totalChunks <= 0 || chunkIdx >= totalChunks) return

                if (frameId != activeFrameId) {
                    if (activeFrameId != -1 && activeChunks != null && receivedChunkCount < (activeChunks?.size ?: 0)) {
                        droppedFramesCounter.incrementAndGet()
                        requestKeyframe()
                    }
                    if (frameId < activeFrameId && (activeFrameId - frameId) < 1000) {
                        return
                    }
                    activeFrameId = frameId
                    activeFrameType = type
                    activeChunks = arrayOfNulls(totalChunks)
                    receivedChunkCount = 0
                }

                val chunks = activeChunks ?: return
                if (chunks[chunkIdx] == null) {
                    chunks[chunkIdx] = payload
                    receivedChunkCount++
                }

                if (receivedChunkCount == totalChunks) {
                    var totalSize = 0
                    for (c in chunks) totalSize += c?.size ?: 0
                    val fullFrame = ByteArray(totalSize)
                    var offset = 0
                    for (c in chunks) {
                        if (c != null) {
                            System.arraycopy(c, 0, fullFrame, offset, c.size)
                            offset += c.size
                        }
                    }
                    activeChunks = null
                    val flags = if (activeFrameType == ScreenCaptureService.PACKET_CODEC_CSD) {
                        MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    } else {
                        0
                    }
                    decodeVideoFrame(fullFrame, ptsUs, flags)
                }
            }

            ScreenCaptureService.PACKET_AUDIO -> {
                try {
                    audioTrack?.write(payload, 0, payload.size, AudioTrack.WRITE_NON_BLOCKING)
                } catch (_: Exception) {}
            }
        }
    }

    private fun decodeVideoFrame(data: ByteArray, ptsUs: Long, flags: Int) {
        val decoder = videoDecoder ?: return
        try {
            val inIdx = decoder.dequeueInputBuffer(0)
            if (inIdx >= 0) {
                val inBuf = decoder.getInputBuffer(inIdx)
                inBuf?.clear()
                inBuf?.put(data)
                decoder.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
            } else {
                droppedFramesCounter.incrementAndGet()
                requestKeyframe()
            }

            val info = MediaCodec.BufferInfo()
            var outIdx = decoder.dequeueOutputBuffer(info, 0)
            while (outIdx >= 0) {
                decoder.releaseOutputBuffer(outIdx, true)
                decodedFramesCounter.incrementAndGet()
                outIdx = decoder.dequeueOutputBuffer(info, 0)
            }
        } catch (_: Exception) {
            requestKeyframe()
        }
    }

    private fun requestKeyframe() {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeReqTime < 400) return
        lastKeyframeReqTime = now
        val addr = senderAddress ?: return
        val socket = udpSocket ?: return
        controlExecutor.execute {
            try {
                val req = byteArrayOf(ScreenCaptureService.PACKET_KEYFRAME_REQ)
                socket.send(DatagramPacket(req, req.size, addr, senderPort))
            } catch (_: Exception) {}
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        try { telemetryScheduler?.shutdownNow() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        try { videoDecoder?.stop(); videoDecoder?.release() } catch (_: Exception) {}
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
    }
}
