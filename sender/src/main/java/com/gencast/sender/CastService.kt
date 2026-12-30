package com.gencast.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
import android.os.Process
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

data class CastStatus(
    val active: Boolean = false,
    val targetIp: String = "",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val mbps: Float = 0f,
    val audioActive: Boolean = false,
    val message: String = "Idle"
)

/**
 * Foreground service that captures the phone screen (MediaProjection + VirtualDisplay) into
 * hardware H.264 (up to native 1920x1080 @ 30/60 fps) + internal phone audio (AudioPlaybackCapture
 * 48 kHz stereo PCM) and streams directly to GenCast TV over TCP :9100 (TCP_NODELAY).
 *
 * Works on ported ROMs without built-in Miracast / Google Cast.
 */
class CastService : Service() {

    companion object {
        const val ACTION_START = "com.gencast.sender.START"
        const val ACTION_STOP = "com.gencast.sender.STOP"
        const val ACTION_KEYFRAME = "com.gencast.sender.KEYFRAME"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_PORT = "port"
        const val EXTRA_MAX_SIDE = "max_side"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE_MBPS = "bitrate_mbps"
        const val EXTRA_AUDIO = "audio"

        private const val CH_ID = "gencast_live"
        private const val NOTIF_ID = 4100

        private const val TYPE_CONFIG = 1
        private const val TYPE_IDR = 2
        private const val TYPE_PFRAME = 3
        private const val TYPE_AUDIO = 4
        private const val TYPE_META = 5
        private const val TYPE_PING = 6

        @Volatile var status: CastStatus = CastStatus()
        var statusListener: ((CastStatus) -> Unit)? = null

        fun emitStatus(s: CastStatus) {
            status = s
            statusListener?.invoke(s)
        }
    }

    private val running = AtomicBoolean(false)
    private val txLock = Any()
    private val bytesWindow = AtomicLong(0L)
    private val framesWindow = AtomicLong(0L)

    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    private var projection: MediaProjection? = null
    private var projectionCb: MediaProjection.Callback? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var audioRecord: AudioRecord? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var targetIp = ""
    private var targetPort = 9100
    private var maxLongSide = 1920
    private var targetFps = 30
    private var targetBitrateMbps = 8
    private var wantAudio = true
    @Volatile private var curWidth = 1920
    @Volatile private var curHeight = 1080
    @Volatile private var lastRotation = -1
    @Volatile private var configBytes: ByteArray? = null
    @Volatile private var audioRunning = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCasting("Stopped")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_KEYFRAME -> {
                requestSyncFrame()
                return START_STICKY
            }
            ACTION_START -> {
                val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resData == null) {
                    emitStatus(CastStatus(message = "Screen capture permission missing"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                targetIp = intent.getStringExtra(EXTRA_TARGET_IP).orEmpty().trim()
                targetPort = intent.getIntExtra(EXTRA_PORT, 9100)
                maxLongSide = intent.getIntExtra(EXTRA_MAX_SIDE, 1920)
                targetFps = intent.getIntExtra(EXTRA_FPS, 30)
                targetBitrateMbps = intent.getIntExtra(EXTRA_BITRATE_MBPS, 8)
                wantAudio = intent.getBooleanExtra(EXTRA_AUDIO, true)

                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                startCastForeground(includeMic = wantAudio && hasMic)
                startCastingAsync(resCode, resData, hasMic && wantAudio)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopCasting("Stopped")
        super.onDestroy()
    }

    private fun startCastForeground(includeMic: Boolean) {
        val notif = buildNotification("Casting to $targetIp...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = if (includeMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            try {
                startForeground(NOTIF_ID, notif, type)
            } catch (_: Exception) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startCastingAsync(resultCode: Int, resultData: Intent, enableAudio: Boolean) {
        stopCasting("Connecting...")
        running.set(true)
        acquireWifiLock()
        emitStatus(CastStatus(active = false, targetIp = targetIp, message = "Connecting to $targetIp:$targetPort..."))

        Thread({
            try {
                val sock = Socket().apply {
                    tcpNoDelay = true
                    sendBufferSize = 256 * 1024
                    connect(InetSocketAddress(targetIp, targetPort), 5000)
                }
                socket = sock
                outStream = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 64 * 1024))

                // Acquire MediaProjection on main handler / thread safely (mandatory callback on API 34+)
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val proj = mpm.getMediaProjection(resultCode, resultData)
                    ?: throw IllegalStateException("MediaProjection returned null")
                projection = proj
                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (running.get()) {
                            stopCasting("Projection ended by system")
                            stopSelf()
                        }
                    }
                }
                projectionCb = cb
                proj.registerCallback(cb, mainHandler)

                // Listen for phone rotation so landscape movies immediately jump to native 1920x1080!
                registerRotationWatcher()

                // Configure initial encoder + VirtualDisplay matching current orientation
                reconfigureVideoEncoder()

                // Start receiver back-channel reader ('K' -> instant IDR keyframe!)
                Thread({ runControlReader(sock.getInputStream()) }, "GenCastCtrlRx").apply { isDaemon = true; start() }

                // Start optional phone internal audio capture
                if (enableAudio) {
                    startAudioCapture(proj)
                }

                // Start heartbeat & stats reporter
                Thread({ runStatsLoop() }, "GenCastStats").apply { isDaemon = true; start() }
            } catch (e: Exception) {
                stopCasting("Connect failed: ${e.message ?: "error"}")
                stopSelf()
            }
        }, "GenCastStart").apply { isDaemon = true; start() }
    }

    private fun computeOutputSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        val rawW = dm.widthPixels.coerceAtLeast(320)
        val rawH = dm.heightPixels.coerceAtLeast(320)
        val isLandscape = rawW >= rawH
        val targetLong = maxLongSide.coerceIn(720, 1920)
        val outW: Int
        val outH: Int
        if (isLandscape) {
            val scale = (targetLong.toFloat() / rawW.toFloat()).coerceAtMost(1f)
            outW = align16((rawW * scale).roundToInt()).coerceAtMost(targetLong)
            outH = align16((rawH * scale).roundToInt()).coerceAtMost(1080)
        } else {
            val maxPortH = if (targetLong >= 1920) 1080 else 720
            val scale = (maxPortH.toFloat() / rawH.toFloat()).coerceAtMost(1f)
            outH = align16((rawH * scale).roundToInt()).coerceAtMost(maxPortH)
            outW = align16((rawW * scale).roundToInt()).coerceAtLeast(256)
        }
        return outW to outH
    }

    private fun align16(v: Int): Int = ((v + 8) / 16) * 16

    @Synchronized
    private fun reconfigureVideoEncoder() {
        val proj = projection ?: return
        val (w, h) = computeOutputSize()
        curWidth = w
        curHeight = h
        lastRotation = currentRotation()

        // Teardown old encoder/virtualDisplay cleanly
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null

        val dm = resources.displayMetrics
        val bitrate = (targetBitrateMbps * 1_000_000).coerceIn(2_000_000, 16_000_000)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            runCatching { setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) }
            runCatching { setInteger(MediaFormat.KEY_LATENCY, 0) }
            runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
            runCatching { setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1) }
        }

        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = enc.createInputSurface()
        enc.start()
        encoder = enc
        inputSurface = surface

        // Send fresh stream metadata so projector adjusts aspect ratio before IDR arrives!
        val meta = "$w" + "x$h|$targetFps|48000|2"
        sendPacket(TYPE_META, 0L, meta.toByteArray(StandardCharsets.UTF_8))

        virtualDisplay = proj.createVirtualDisplay(
            "GenCastDisplay",
            w,
            h,
            dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        // Drain encoded H.264 NAL units on a high-priority thread
        Thread({ runEncoderDrain(enc) }, "GenCastVidEnc").apply { isDaemon = true; start() }
        emitStatus(
            CastStatus(
                active = true,
                targetIp = targetIp,
                width = w,
                height = h,
                fps = targetFps,
                audioActive = audioRunning,
                message = "Casting ${w}×${h} @ ${targetFps} fps"
            )
        )
    }

    private fun runEncoderDrain(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        while (running.get() && encoder === enc) {
            try {
                val idx = enc.dequeueOutputBuffer(info, 20_000L)
                if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val data = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(data)
                        val type = when {
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 -> {
                                configBytes = data
                                TYPE_CONFIG
                            }
                            (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 -> TYPE_IDR
                            else -> TYPE_PFRAME
                        }
                        if (!sendPacket(type, info.presentationTimeUs, data)) {
                            enc.releaseOutputBuffer(idx, false)
                            if (running.get()) {
                                stopCasting("Disconnected from projector")
                                stopSelf()
                            }
                            break
                        }
                        if (type != TYPE_CONFIG) framesWindow.incrementAndGet()
                    }
                    enc.releaseOutputBuffer(idx, false)
                }
            } catch (_: Exception) {
                break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(proj: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val sr = 48_000
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
            val fmt = AudioFormat.Builder()
                .setSampleRate(sr)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val bufSize = ((32 * sr * 4) / 1000).coerceAtLeast(minBuf).coerceAtLeast(1360 * 2)
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufSize)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }
            rec.startRecording()
            audioRecord = rec
            audioRunning = true
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val pcm = ByteArray(1360)
                while (running.get() && audioRunning) {
                    val n = rec.read(pcm, 0, pcm.size)
                    if (n > 0) {
                        val aligned = n - (n % 4)
                        if (aligned > 0) {
                            sendPacket(TYPE_AUDIO, System.nanoTime() / 1000L, pcm, aligned)
                        }
                    } else if (n < 0) {
                        break
                    }
                }
            }, "GenCastAudCap").apply { isDaemon = true; start() }
        }
    }

    private fun runControlReader(inp: InputStream) {
        try {
            while (running.get()) {
                val b = inp.read()
                if (b == -1) break
                if (b == 'K'.code) {
                    configBytes?.let { sendPacket(TYPE_CONFIG, 0L, it) }
                    requestSyncFrame()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun sendPacket(type: Int, ptsUs: Long, data: ByteArray, length: Int = data.size): Boolean {
        synchronized(txLock) {
            val out = outStream ?: return false
            return try {
                out.writeByte(type)
                out.writeInt(length)
                out.writeLong(ptsUs)
                if (length > 0) out.write(data, 0, length)
                out.flush()
                bytesWindow.addAndGet((13 + length).toLong())
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun requestSyncFrame() {
        runCatching {
            val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            encoder?.setParameters(b)
        }
    }

    private fun registerRotationWatcher() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (!running.get() || displayId != Display.DEFAULT_DISPLAY) return
                val rot = currentRotation()
                if (lastRotation != -1 && rot != lastRotation) {
                    Thread({ runCatching { reconfigureVideoEncoder() } }, "GenCastRotate").start()
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, mainHandler)
    }

    @Suppress("DEPRECATION")
    private fun currentRotation(): Int {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay.rotation
    }

    private fun runStatsLoop() {
        var lastTs = System.currentTimeMillis()
        while (running.get()) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            if (!running.get()) break
            val now = System.currentTimeMillis()
            val dt = ((now - lastTs).coerceAtLeast(1L)) / 1000f
            lastTs = now
            val mbps = ((bytesWindow.getAndSet(0L) * 8f) / 1_000_000f) / dt
            val fps = (framesWindow.getAndSet(0L) / dt).toInt()
            if (mbps < 0.01f) sendPacket(TYPE_PING, 0L, ByteArray(0), 0)
            emitStatus(
                CastStatus(
                    active = true,
                    targetIp = targetIp,
                    width = curWidth,
                    height = curHeight,
                    fps = fps,
                    mbps = mbps,
                    audioActive = audioRunning,
                    message = "Live • ${curWidth}×${curHeight} • $fps fps • %.1f Mbps".format(mbps)
                )
            )
        }
    }

    private fun stopCasting(reason: String) {
        running.set(false)
        audioRunning = false
        displayListener?.let { l ->
            runCatching { (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(l) }
        }
        displayListener = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        val p = projection
        val cb = projectionCb
        projection = null
        projectionCb = null
        if (p != null) {
            if (cb != null) runCatching { p.unregisterCallback(cb) }
            runCatching { p.stop() }
        }
        synchronized(txLock) {
            runCatching { outStream?.close() }
            runCatching { socket?.close() }
            outStream = null
            socket = null
        }
        releaseWifiLock()
        emitStatus(CastStatus(active = false, targetIp = targetIp, message = reason))
    }

    private fun acquireWifiLock() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "GenCast::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_ID, "GenCast Live", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, CastService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("GenCast Screen Casting")
            .setContentText(text)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .setOngoing(true)
            .build()
    }
}
