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
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoReceiver(
    private val surface: Surface,
    private val listenPort: Int = ScreenCaptureService.DEFAULT_UDP_PORT,
    private val onResolutionChanged: (Int, Int) -> Unit,
    private val onStatsUpdated: ((fps: Int, pingMs: Long, bitrateMbps: Float, audioMode: String, battPct: Int, tempTenths: Int) -> Unit)? = null
) {
    private data class AudioPacket(val isOpus: Boolean, val ptsUs: Long, val data: ByteArray)

    private val isRunning = AtomicBoolean(false)
    private val controlExecutor = Executors.newSingleThreadExecutor()
    private var telemetryScheduler: ScheduledExecutorService? = null
    private val decoderLock = Any()
    private val audioDecoderLock = Any()

    private var udpSocket: DatagramSocket? = null
    private var videoDecoder: MediaCodec? = null
    private var audioDecoder: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private val audioQueue = ArrayBlockingQueue<AudioPacket>(6)

    @Volatile private var senderAddress: InetAddress? = null
    @Volatile private var senderPort: Int = listenPort
    @Volatile private var isMuted: Boolean = false

    private var currentMime = MediaFormat.MIMETYPE_VIDEO_HEVC
    private var currentWidth = 1400
    private var currentHeight = 1000
    private var currentFps = 120
    private var decoderConfiguredWithCsd = false

    private var activeFrameId = -1
    private var activeFrameType: Byte = ScreenCaptureService.PACKET_VIDEO
    private var activeChunks: Array<ByteArray?>? = null
    private var activeTotalChunks = 0
    private var activePtsUs = 0L
    private var receivedChunkCount = 0
    private var activeFecParity: ByteArray? = null
    private var activeFecLenXor = 0
    private var activeFrameCompleted = false
    private var lastKeyframeReqTime = 0L

    private val decodedFramesCounter = AtomicInteger(0)
    private val droppedFramesCounter = AtomicInteger(0)
    @Volatile private var lastPingMs = 0L
    @Volatile private var currentBitrateBps = 14_000_000
    @Volatile private var activeAudioMode = "PCM"
    @Volatile private var senderBatteryPct = 0
    @Volatile private var senderTempTenths = 0

    fun start() {
        if (isRunning.getAndSet(true)) return
        initAudioTrack()
        startAudioPlaybackThread()
        initDecoder(currentMime, currentWidth, currentHeight, currentFps, null)

        telemetryScheduler = Executors.newSingleThreadScheduledExecutor().also { sched ->
            sched.scheduleAtFixedRate({
                val fps = decodedFramesCounter.getAndSet(0) * 2
                val dropped = droppedFramesCounter.getAndSet(0)
                sendHeartbeat(dropped)
                if (fps == 0 && senderAddress != null) {
                    requestKeyframe()
                }
                onStatsUpdated?.invoke(
                    fps,
                    lastPingMs,
                    currentBitrateBps / 1_000_000f,
                    activeAudioMode,
                    senderBatteryPct,
                    senderTempTenths
                )
            }, 500, 500, TimeUnit.MILLISECONDS)
        }

        Thread({
            try {
                val socket = DatagramSocket(listenPort).apply {
                    receiveBufferSize = 2 * 1024 * 1024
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
                        val bb = ByteBuffer.wrap(buf, 1, packet.length - 1)
                        val sentTs = bb.long
                        currentBitrateBps = bb.int
                        if (packet.length >= 16) {
                            senderBatteryPct = bb.get().toInt() and 0xFF
                            senderTempTenths = bb.short.toInt() and 0xFFFF
                        }
                        lastPingMs = ((System.nanoTime() - sentTs) / 1_000_000L).coerceAtLeast(1L)
                    } else if (packet.length >= 17) {
                        handlePacket(buf, packet.length)
                    }
                }
            } catch (_: Exception) {
            }
        }, "WM-VideoReceive").start()
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        try {
            audioTrack?.setVolume(if (muted) 0f else 1f)
            if (muted) audioQueue.clear()
        } catch (_: Exception) {}
    }

    fun triggerReconnectBurst() {
        val addr = senderAddress ?: return
        val socket = udpSocket ?: return
        controlExecutor.execute {
            val req = byteArrayOf(ScreenCaptureService.PACKET_KEYFRAME_REQ)
            repeat(3) { idx ->
                try {
                    socket.send(DatagramPacket(req, req.size, addr, senderPort))
                    if (idx < 2) Thread.sleep(70)
                } catch (_: Exception) {}
            }
        }
    }

    private fun initOpusAudioDecoder(): MediaCodec? {
        synchronized(audioDecoderLock) {
            if (audioDecoder != null) return audioDecoder
            if (!isRunning.get()) return null
            var codec: MediaCodec? = null
            return try {
                val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("OpusHead".toByteArray(Charsets.US_ASCII))
                    put(1.toByte())
                    put(2.toByte())
                    putShort(312.toShort())
                    putInt(48000)
                    putShort(0.toShort())
                    put(0.toByte())
                }.array()
                val preSkipNs = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(6_500_000L).array()
                val seekPreRollNs = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(80_000_000L).array()

                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(opusHead))
                    setByteBuffer("csd-1", ByteBuffer.wrap(preSkipNs))
                    setByteBuffer("csd-2", ByteBuffer.wrap(seekPreRollNs))
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                codec.configure(format, null, null, 0)
                codec.start()
                audioDecoder = codec
                codec
            } catch (_: Exception) {
                try { codec?.release() } catch (_: Exception) {}
                null
            }
        }
    }

    private fun startAudioPlaybackThread() {
        Thread({
            val outInfo = MediaCodec.BufferInfo()
            while (isRunning.get()) {
                try {
                    val pkt = audioQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    if (isMuted) continue
                    if (pkt.isOpus) {
                        val decoder = initOpusAudioDecoder() ?: continue
                        synchronized(audioDecoderLock) {
                            if (!isRunning.get()) return@synchronized
                            val inIdx = decoder.dequeueInputBuffer(2_000)
                            if (inIdx >= 0) {
                                val inBuf = decoder.getInputBuffer(inIdx)
                                inBuf?.clear()
                                inBuf?.put(pkt.data)
                                decoder.queueInputBuffer(inIdx, 0, pkt.data.size, pkt.ptsUs, 0)
                            }
                            var outIdx = decoder.dequeueOutputBuffer(outInfo, 2_000)
                            while (outIdx >= 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)
                                if (outBuf != null && outInfo.size > 0 && !isMuted) {
                                    outBuf.position(outInfo.offset)
                                    outBuf.limit(outInfo.offset + outInfo.size)
                                    val pcm = ByteArray(outInfo.size)
                                    outBuf.get(pcm)
                                    audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
                                }
                                decoder.releaseOutputBuffer(outIdx, false)
                                outIdx = decoder.dequeueOutputBuffer(outInfo, 0)
                            }
                        }
                    } else {
                        audioTrack?.write(pkt.data, 0, pkt.data.size, AudioTrack.WRITE_NON_BLOCKING)
                    }
                } catch (_: Exception) {}
            }
        }, "WM-AudioPlay").start()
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

    fun sendTouch(action: Int, pointerId: Int, normX: Float, normY: Float) {
        val addr = senderAddress ?: return
        val socket = udpSocket ?: return
        val payload = ByteBuffer.allocate(11).apply {
            put(ScreenCaptureService.PACKET_TOUCH)
            put(action.toByte())
            put(pointerId.toByte())
            putFloat(normX)
            putFloat(normY)
        }.array()
        controlExecutor.execute {
            try {
                socket.send(DatagramPacket(payload, payload.size, addr, senderPort))
            } catch (_: Exception) {}
        }
    }

    private fun initDecoder(mime: String, width: Int, height: Int, fps: Int, csdBytes: ByteArray?) {
        synchronized(decoderLock) {
            if (!isRunning.get() || !surface.isValid) return
            try {
                videoDecoder?.stop()
                videoDecoder?.release()
            } catch (_: Exception) {}

            try {
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(fps, 120))
                    }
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
                currentFps = fps
                onResolutionChanged(width, height)
            } catch (e: Exception) {
                e.printStackTrace()
            }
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

            audioTrack = builder.build().apply {
                setVolume(if (isMuted) 0f else 1f)
                play()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun enqueueAudio(pkt: AudioPacket) {
        if (isMuted) return
        if (!audioQueue.offer(pkt)) {
            audioQueue.poll()
            audioQueue.offer(pkt)
        }
    }

    private fun beginNewFrame(frameId: Int, frameType: Byte, totalChunks: Int, ptsUs: Long) {
        if (activeFrameId != -1 && !activeFrameCompleted) {
            droppedFramesCounter.incrementAndGet()
            requestKeyframe()
        }
        activeFrameId = frameId
        activeFrameType = frameType
        activeChunks = arrayOfNulls(totalChunks)
        activeTotalChunks = totalChunks
        activePtsUs = ptsUs
        receivedChunkCount = 0
        activeFecParity = null
        activeFecLenXor = 0
        activeFrameCompleted = false
    }

    private fun tryCompleteActiveFrame() {
        if (activeFrameCompleted) return
        val chunks = activeChunks ?: return
        val total = activeTotalChunks
        if (total <= 0) return

        // XOR FEC recovery when exactly 1 packet is missing and parity packet is available
        if (receivedChunkCount == total - 1 && activeFecParity != null && activeFrameType == ScreenCaptureService.PACKET_VIDEO) {
            val parity = activeFecParity!!
            var missingIdx = -1
            var receivedLenXor = 0
            for (i in 0 until total) {
                val c = chunks[i]
                if (c == null) {
                    missingIdx = i
                } else {
                    receivedLenXor = receivedLenXor xor c.size
                }
            }
            val missingLen = activeFecLenXor xor receivedLenXor
            if (missingIdx >= 0 && missingLen in 1..parity.size) {
                val recovered = parity.copyOf(missingLen)
                for (i in 0 until total) {
                    val c = chunks[i] ?: continue
                    val limit = minOf(c.size, missingLen)
                    for (j in 0 until limit) {
                        recovered[j] = (recovered[j].toInt() xor c[j].toInt()).toByte()
                    }
                }
                chunks[missingIdx] = recovered
                receivedChunkCount++
            }
        }

        if (receivedChunkCount == total) {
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
            activeFrameCompleted = true
            activeChunks = null
            activeFecParity = null
            val flags = if (activeFrameType == ScreenCaptureService.PACKET_CODEC_CSD) {
                MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            } else {
                0
            }
            decodeVideoFrame(fullFrame, activePtsUs, flags)
        }
    }

    private fun handlePacket(raw: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(raw, 0, length)
        val type = bb.get()
        val frameId = bb.int
        val chunkIdxOrXor = bb.short.toInt() and 0xFFFF
        val totalChunks = bb.short.toInt() and 0xFFFF
        val ptsUs = bb.long

        val payloadLen = length - 17
        if (payloadLen <= 0) return
        val payload = ByteArray(payloadLen)
        bb.get(payload)

        when (type) {
            ScreenCaptureService.PACKET_CONFIG -> {
                if (payload.size >= 17) {
                    val cfg = ByteBuffer.wrap(payload)
                    val isHevc = cfg.get() == 1.toByte()
                    val w = cfg.int
                    val h = cfg.int
                    currentBitrateBps = cfg.int
                    val fps = cfg.int.coerceIn(60, 144)
                    val csdLen = payload.size - 17
                    val csd = if (csdLen > 0) ByteArray(csdLen).also { cfg.get(it) } else null
                    val targetMime = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                    if (targetMime != currentMime || w != currentWidth || h != currentHeight || fps != currentFps || (!decoderConfiguredWithCsd && csd != null)) {
                        initDecoder(targetMime, w, h, fps, csd)
                    }
                }
            }

            ScreenCaptureService.PACKET_VIDEO, ScreenCaptureService.PACKET_CODEC_CSD -> {
                if (totalChunks <= 0 || chunkIdxOrXor >= totalChunks) return

                if (frameId != activeFrameId) {
                    if (frameId < activeFrameId && (activeFrameId - frameId) < 1000) {
                        return
                    }
                    beginNewFrame(frameId, type, totalChunks, ptsUs)
                }

                if (activeFrameCompleted) return
                val chunks = activeChunks ?: return
                if (chunks[chunkIdxOrXor] == null) {
                    chunks[chunkIdxOrXor] = payload
                    receivedChunkCount++
                }
                tryCompleteActiveFrame()
            }

            ScreenCaptureService.PACKET_VIDEO_FEC -> {
                if (totalChunks <= 1) return

                if (frameId != activeFrameId) {
                    if (frameId < activeFrameId && (activeFrameId - frameId) < 1000) {
                        return
                    }
                    beginNewFrame(frameId, ScreenCaptureService.PACKET_VIDEO, totalChunks, ptsUs)
                }

                if (activeFrameCompleted) return
                activeFecParity = payload
                activeFecLenXor = chunkIdxOrXor
                tryCompleteActiveFrame()
            }

            ScreenCaptureService.PACKET_AUDIO_OPUS -> {
                activeAudioMode = "Opus"
                enqueueAudio(AudioPacket(true, ptsUs, payload))
            }

            ScreenCaptureService.PACKET_AUDIO -> {
                activeAudioMode = "PCM"
                enqueueAudio(AudioPacket(false, ptsUs, payload))
            }
        }
    }

    private fun drainDecoderOutput(decoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var outIdx = decoder.dequeueOutputBuffer(info, 0)
        while (outIdx >= 0) {
            decoder.releaseOutputBuffer(outIdx, true)
            decodedFramesCounter.incrementAndGet()
            outIdx = decoder.dequeueOutputBuffer(info, 0)
        }
    }

    private fun decodeVideoFrame(data: ByteArray, ptsUs: Long, flags: Int) {
        synchronized(decoderLock) {
            val decoder = videoDecoder ?: return
            if (!isRunning.get()) return
            try {
                drainDecoderOutput(decoder)

                val inIdx = decoder.dequeueInputBuffer(2000)
                if (inIdx >= 0) {
                    val inBuf = decoder.getInputBuffer(inIdx)
                    inBuf?.clear()
                    inBuf?.put(data)
                    decoder.queueInputBuffer(inIdx, 0, data.size, ptsUs, flags)
                } else {
                    droppedFramesCounter.incrementAndGet()
                    requestKeyframe()
                }

                drainDecoderOutput(decoder)
            } catch (_: Exception) {
                requestKeyframe()
            }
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
        synchronized(decoderLock) {
            try { videoDecoder?.stop(); videoDecoder?.release() } catch (_: Exception) {}
            videoDecoder = null
        }
        synchronized(audioDecoderLock) {
            try { audioDecoder?.stop(); audioDecoder?.release() } catch (_: Exception) {}
            audioDecoder = null
        }
        try { audioQueue.clear(); audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
    }
}
