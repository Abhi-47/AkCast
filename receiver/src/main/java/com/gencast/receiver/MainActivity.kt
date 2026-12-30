package com.gencast.receiver

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Ultra-lightweight (<15 MB RAM, pure Android framework) native 1080p Wi-Fi Screen Cast receiver.
 *
 * Uses the projector's dedicated hardware H.264 decoder (OMX.hisi.video.decoder.avc on Hi3751V350)
 * outputting zero-copy directly to a fullscreen SurfaceView, plus low-latency 48 kHz AudioTrack.
 *
 * Wire protocol (TCP :9100, TCP_NODELAY):
 *   Header (13 B): [type:1][len:4 BE][ptsUs:8 BE]
 *     1 = H.264 SPS/PPS config (csd-0)
 *     2 = H.264 IDR keyframe
 *     3 = H.264 P-frame
 *     4 = PCM16LE 48 kHz stereo audio
 *     5 = Metadata UTF-8: "<width>x<height>|<fps>|<sampleRate>|<channels>"
 *     6 = Heartbeat
 *   Receiver -> Sender: single byte 'K' (0x4B) to request an immediate IDR keyframe.
 *
 * Discovery beacon (UDP :9101 every 1.5 s):
 *   "GCST|<model>|<ip>|9100"
 */
class MainActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val STREAM_PORT = 9100
        const val DISCOVERY_PORT = 9101
        private const val TYPE_CONFIG = 1
        private const val TYPE_IDR = 2
        private const val TYPE_PFRAME = 3
        private const val TYPE_AUDIO = 4
        private const val TYPE_META = 5
        private const val TYPE_PING = 6

        fun getLocalIpv4(): String = runCatching {
            val nis = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val cands = mutableListOf<Pair<Int, String>>()
            for (ni in nis) {
                if (!ni.isUp || ni.isLoopback) continue
                val prio = when {
                    ni.name.startsWith("wlan") -> 0
                    ni.name.startsWith("eth") -> 1
                    else -> 3
                }
                for (a in ni.inetAddresses) {
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        a.hostAddress?.let { cands.add(prio to it) }
                    }
                }
            }
            cands.minByOrNull { it.first }?.second ?: "0.0.0.0"
        }.getOrDefault("0.0.0.0")
    }

    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var standbyOverlay: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var ipText: TextView
    private lateinit var hudText: TextView

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var surfaceReady = false

    private var decoder: MediaCodec? = null
    private var decoderLock = Any()
    private var drainThread: Thread? = null
    @Volatile private var drainActive = false
    @Volatile private var codecWidth = 1920
    @Volatile private var codecHeight = 1080
    @Volatile private var latestConfig: ByteArray? = null

    private var audioTrack: AudioTrack? = null
    private var audioSampleRate = 48_000
    private val bytesWindow = AtomicLong(0L)
    private val framesWindow = AtomicLong(0L)
    @Volatile private var isStreaming = false
    @Volatile private var currentFps = 0
    @Volatile private var currentMbps = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        setContentView(buildUi())
        surfaceView.holder.addCallback(this)

        running.set(true)
        Thread({ runBeaconLoop() }, "GenCastBeacon").apply { isDaemon = true; start() }
        Thread({ runTcpServer() }, "GenCastTcpSrv").apply { isDaemon = true; start() }
        Thread({ runHudLoop() }, "GenCastHud").apply { isDaemon = true; start() }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        ipText.text = "${getLocalIpv4()}:$STREAM_PORT"
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { activeClient?.close() }
        runCatching { serverSocket?.close() }
        releaseDecoder()
        releaseAudio()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }

    private fun buildUi(): FrameLayout {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this)
        rootLayout.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        // Minimal sleek Alpine Midnight standby overlay
        standbyOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#13203A"), Color.parseColor("#080D17"))
            )
            setPadding(dp(40), dp(40), dp(40), dp(40))
        }

        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        brandRow.addView(TextView(this).apply {
            text = "Gen"
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
        })
        brandRow.addView(TextView(this).apply {
            text = "Cast"
            setTextColor(Color.parseColor("#38BDF8"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
        })
        standbyOverlay.addView(brandRow)

        standbyOverlay.addView(TextView(this).apply {
            text = "Native 1080p Wi-Fi Screen Receiver"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(6), 0, dp(26))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(34), dp(22), dp(34), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 19, 28, 46))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.argb(90, 56, 189, 248))
            }
        }
        statusText = TextView(this).apply {
            text = "Ready — open GenCast on your phone to cast"
            setTextColor(Color.parseColor("#34D399"))
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        ipText = TextView(this).apply {
            text = "${getLocalIpv4()}:$STREAM_PORT"
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setPadding(0, dp(8), 0, dp(6))
        }
        val modelText = TextView(this).apply {
            text = "${Build.MANUFACTURER} ${Build.MODEL} • HW H.264 Ready"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        card.addView(statusText)
        card.addView(ipText)
        card.addView(modelText)
        standbyOverlay.addView(card)

        rootLayout.addView(
            standbyOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Tiny subtle top-right HUD pill while streaming
        hudText = TextView(this).apply {
            text = ""
            setTextColor(Color.argb(210, 226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.argb(120, 7, 11, 19))
                cornerRadius = dp(999).toFloat()
            }
        }
        rootLayout.addView(
            hudText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(14); marginEnd = dp(16) }
        )

        return rootLayout
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        releaseDecoder()
    }

    private fun runBeaconLoop() {
        val model = "${Build.MANUFACTURER} ${Build.MODEL}".trim().replace("|", " ").take(32)
        runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                while (running.get()) {
                    val ip = getLocalIpv4()
                    if (ip != "0.0.0.0") {
                        val payload = "GCST|$model|$ip|$STREAM_PORT".toByteArray(StandardCharsets.UTF_8)
                        val targets = LinkedHashSet<String>()
                        targets.add("255.255.255.255")
                        runCatching {
                            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                                if (!ni.isUp || ni.isLoopback) continue
                                for (ia in ni.interfaceAddresses) {
                                    ia.broadcast?.hostAddress?.let { targets.add(it) }
                                }
                            }
                        }
                        for (t in targets) {
                            runCatching {
                                sock.send(DatagramPacket(payload, payload.size, java.net.InetAddress.getByName(t), DISCOVERY_PORT))
                            }
                        }
                    }
                    try { Thread.sleep(1500L) } catch (_: InterruptedException) { break }
                }
            }
        }
    }

    private fun runTcpServer() {
        try {
            val srv = ServerSocket(STREAM_PORT).apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
            }
            serverSocket = srv
            while (running.get()) {
                val client = srv.accept()
                runCatching { activeClient?.close() }
                activeClient = client
                handleClient(client)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { serverSocket?.close() }
            serverSocket = null
        }
    }

    private fun handleClient(sock: Socket) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        isStreaming = true
        bytesWindow.set(0L)
        framesWindow.set(0L)
        latestConfig = null
        runOnUiThread {
            standbyOverlay.visibility = View.GONE
            hudText.visibility = View.VISIBLE
            statusText.text = "Connected — streaming..."
        }
        try {
            sock.tcpNoDelay = true
            sock.receiveBufferSize = 256 * 1024
            sock.soTimeout = 8000
            val inp = DataInputStream(BufferedInputStream(sock.getInputStream(), 64 * 1024))
            val out: OutputStream = sock.getOutputStream()

            // Immediately ask sender for an IDR keyframe so video locks in <0.2s.
            runCatching { out.write('K'.code); out.flush() }

            var payloadBuf = ByteArray(128 * 1024)
            var waitedForIdr = true

            while (running.get() && activeClient === sock) {
                val type = inp.readUnsignedByte()
                val len = inp.readInt()
                val ptsUs = inp.readLong()
                if (len < 0 || len > 4 * 1024 * 1024) break

                if (len > payloadBuf.size) {
                    payloadBuf = ByteArray(len + 16384)
                }
                if (len > 0) inp.readFully(payloadBuf, 0, len)
                bytesWindow.addAndGet(len.toLong())

                when (type) {
                    TYPE_META -> {
                        val meta = String(payloadBuf, 0, len, StandardCharsets.UTF_8)
                        val parts = meta.split("|")
                        val dims = parts.getOrNull(0)?.split("x")
                        val w = dims?.getOrNull(0)?.toIntOrNull()
                        val h = dims?.getOrNull(1)?.toIntOrNull()
                        val sr = parts.getOrNull(2)?.toIntOrNull() ?: 48_000
                        if (w != null && h != null && w >= 128 && h >= 128) {
                            codecWidth = w
                            codecHeight = h
                            updateSurfaceAspect(w, h)
                            waitedForIdr = true
                            releaseDecoder()
                        }
                        if (sr != audioSampleRate) {
                            audioSampleRate = sr
                            releaseAudio()
                        }
                    }
                    TYPE_CONFIG -> {
                        val cfg = payloadBuf.copyOf(len)
                        latestConfig = cfg
                        if (surfaceReady) {
                            initOrResetDecoder(codecWidth, codecHeight, cfg)
                        }
                        waitedForIdr = true
                        runCatching { out.write('K'.code); out.flush() }
                    }
                    TYPE_IDR -> {
                        if (decoder == null && surfaceReady) {
                            initOrResetDecoder(codecWidth, codecHeight, latestConfig)
                        }
                        if (feedDecoder(payloadBuf, len, ptsUs, isKeyFrame = true)) {
                            waitedForIdr = false
                            framesWindow.incrementAndGet()
                        }
                    }
                    TYPE_PFRAME -> {
                        if (!waitedForIdr && decoder != null) {
                            if (feedDecoder(payloadBuf, len, ptsUs, isKeyFrame = false)) {
                                framesWindow.incrementAndGet()
                            }
                        }
                    }
                    TYPE_AUDIO -> {
                        if (len > 0) playAudio(payloadBuf, len)
                    }
                    TYPE_PING -> { /* keepalive */ }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (activeClient === sock) {
                activeClient = null
                isStreaming = false
                releaseDecoder()
                releaseAudio()
                runOnUiThread {
                    standbyOverlay.visibility = View.VISIBLE
                    hudText.visibility = View.GONE
                    statusText.text = "Ready — open GenCast on your phone to cast"
                    ipText.text = "${getLocalIpv4()}:$STREAM_PORT"
                    // Reset SurfaceView back to full size on standby
                    surfaceView.layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER
                    )
                }
            }
            runCatching { sock.close() }
        }
    }

    private fun initOrResetDecoder(w: Int, h: Int, csd0: ByteArray?) {
        releaseDecoder()
        if (!surfaceReady) return
        synchronized(decoderLock) {
            runCatching {
                val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
                    if (csd0 != null && csd0.isNotEmpty()) {
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
                    }
                    runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
                }
                // Prefer HiSilicon's dedicated hardware AVC decoder for silky 1080p zero-copy output.
                val codec = try {
                    MediaCodec.createByCodecName("OMX.hisi.video.decoder.avc")
                } catch (_: Exception) {
                    MediaCodec.createDecoderByType("video/avc")
                }
                codec.configure(format, surfaceView.holder.surface, null, 0)
                codec.start()
                decoder = codec
                drainActive = true
                drainThread = Thread({ runDrainLoop(codec) }, "GenCastDrain").apply {
                    isDaemon = true
                    start()
                }
            }
        }
    }

    private fun feedDecoder(data: ByteArray, len: Int, ptsUs: Long, isKeyFrame: Boolean): Boolean {
        val codec = decoder ?: return false
        return try {
            val inIdx = codec.dequeueInputBuffer(10_000L)
            if (inIdx < 0) return false
            val buf = codec.getInputBuffer(inIdx) ?: return false
            buf.clear()
            if (len > buf.remaining()) return false
            buf.put(data, 0, len)
            val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            codec.queueInputBuffer(inIdx, 0, len, ptsUs, flags)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun runDrainLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        while (drainActive && decoder === codec) {
            try {
                val outIdx = codec.dequeueOutputBuffer(info, 15_000L)
                when {
                    outIdx >= 0 -> codec.releaseOutputBuffer(outIdx, true)
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        val vw = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val vh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        if (vw > 0 && vh > 0) updateSurfaceAspect(vw, vh)
                    }
                }
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun updateSurfaceAspect(videoW: Int, videoH: Int) {
        runOnUiThread {
            val parentW = rootLayout.width.takeIf { it > 0 } ?: 1920
            val parentH = rootLayout.height.takeIf { it > 0 } ?: 1080
            val videoRatio = videoW.toFloat() / videoH.toFloat()
            val parentRatio = parentW.toFloat() / parentH.toFloat()
            val targetW: Int
            val targetH: Int
            if (videoRatio > parentRatio) {
                targetW = parentW
                targetH = (parentW / videoRatio).toInt()
            } else {
                targetH = parentH
                targetW = (parentH * videoRatio).toInt()
            }
            surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        }
    }

    private fun releaseDecoder() {
        drainActive = false
        synchronized(decoderLock) {
            val d = decoder
            decoder = null
            if (d != null) {
                runCatching { d.stop() }
                runCatching { d.release() }
            }
        }
        drainThread = null
    }

    private fun playAudio(pcm: ByteArray, len: Int) {
        var track = audioTrack
        if (track == null) {
            val sr = audioSampleRate.coerceIn(16_000, 48_000)
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return
            val targetBuf = ((48 * sr * 4) / 1000).coerceAtLeast(minBuf)
            track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(targetBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
                    .also { it.play() }
            }.getOrNull() ?: return
            audioTrack = track
        }
        runCatching { track.write(pcm, 0, len, AudioTrack.WRITE_NON_BLOCKING) }
    }

    private fun releaseAudio() {
        val t = audioTrack
        audioTrack = null
        if (t != null) {
            runCatching { t.pause(); t.flush(); t.release() }
        }
    }

    private fun runHudLoop() {
        var lastTs = System.currentTimeMillis()
        while (running.get()) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            val now = System.currentTimeMillis()
            val dtSec = ((now - lastTs).coerceAtLeast(1L)) / 1000f
            lastTs = now
            val b = bytesWindow.getAndSet(0L)
            val f = framesWindow.getAndSet(0L)
            currentMbps = ((b * 8f) / 1_000_000f) / dtSec
            currentFps = (f / dtSec).toInt()
            if (isStreaming) {
                runOnUiThread {
                    hudText.text = "${codecWidth}×${codecHeight} • $currentFps fps • %.1f Mbps".format(currentMbps)
                }
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
