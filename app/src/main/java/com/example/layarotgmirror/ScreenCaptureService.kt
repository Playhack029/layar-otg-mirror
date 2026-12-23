package com.example.layarotgmirror

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.example.layarotgmirror.action.START"
        const val ACTION_STOP = "com.example.layarotgmirror.action.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_IP = "target_ip"
        const val EXTRA_TARGET_PORT = "target_port"
        const val EXTRA_MAX_LONG = "max_long"
        const val EXTRA_MAX_SHORT = "max_short"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"

        private const val CHANNEL_ID = "layar_otg_mirror_channel"
        private const val NOTIF_ID = 1001
    }

    // Owned strictly by workerThread once started; released in workerThread's finally block
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    @Volatile
    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null

    private var workerThread: Thread? = null
    private val isStreaming = AtomicBoolean(false)
    private val restartEncoderRequested = AtomicBoolean(false)

    private var targetIp = ""
    private var targetPort = StreamProtocol.DEFAULT_PORT
    private var maxLong = 1280
    private var maxShort = 720
    private var targetFps = 30
    private var targetBitrate = 4_000_000
    private var lastOrientation = Configuration.ORIENTATION_UNDEFINED

    private var lastConfigBytes: ByteArray? = null
    private var currentWidth = 0
    private var currentHeight = 0
    @Volatile
    private var finalStatusMessage = "Status: Siap digunakan"
    @Volatile
    private var finalStatusIsError = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            requestStop("Sesi tangkap layar dihentikan sistem.", isError = false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                requestStop("Status: Siap digunakan", isError = false)
                return START_NOT_STICKY
            }

            ACTION_START -> {
                // Prevent overlapping sessions if ACTION_START fires twice
                if (isStreaming.get()) {
                    return START_NOT_STICKY
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
                targetIp = intent.getStringExtra(EXTRA_TARGET_IP).orEmpty()
                targetPort = intent.getIntExtra(EXTRA_TARGET_PORT, StreamProtocol.DEFAULT_PORT)
                maxLong = intent.getIntExtra(EXTRA_MAX_LONG, 1280)
                maxShort = intent.getIntExtra(EXTRA_MAX_SHORT, 720)
                targetFps = intent.getIntExtra(EXTRA_FPS, 30)
                targetBitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000)

                // MUST enter foreground with MEDIA_PROJECTION type before getMediaProjection() on Android 14+
                startForegroundCompat("Menghubungkan ke $targetIp:$targetPort…")

                if (resultCode != Activity.RESULT_OK || resultData == null || targetIp.isEmpty()) {
                    finishWithoutWorker("Parameter tangkap layar tidak lengkap.", isError = true)
                    return START_NOT_STICKY
                }

                val projManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = try {
                    projManager.getMediaProjection(resultCode, resultData)
                } catch (e: Exception) {
                    finishWithoutWorker("Gagal memulai MediaProjection: ${e.message}", isError = true)
                    return START_NOT_STICKY
                }

                if (projection == null) {
                    finishWithoutWorker("MediaProjection tidak tersedia.", isError = true)
                    return START_NOT_STICKY
                }

                finalStatusMessage = "Status: Siap digunakan"
                finalStatusIsError = false
                mediaProjection = projection
                projection.registerCallback(projectionCallback, null)

                isStreaming.set(true)
                restartEncoderRequested.set(false)
                lastOrientation = resources.configuration.orientation
                MirrorState.update(
                    isRunning = true,
                    statusText = "Menghubungkan ke $targetIp:$targetPort…",
                    statsText = "Menyiapkan encoder H.264…"
                )

                workerThread = Thread({ runStreamLoop() }, "LayarOTGSender").apply {
                    isDaemon = true
                    start()
                }
                return START_NOT_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isStreaming.get() && newConfig.orientation != lastOrientation) {
            lastOrientation = newConfig.orientation
            restartEncoderRequested.set(true)
        }
    }

    override fun onDestroy() {
        if (isStreaming.get()) {
            requestStop("Status: Siap digunakan", isError = false)
        } else if (mediaProjection != null) {
            releaseProjectionOnly()
        }
        super.onDestroy()
    }

    private fun runStreamLoop() {
        try {
            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.sendBufferSize = 256 * 1024
            s.connect(InetSocketAddress(targetIp, targetPort), 6000)

            if (!isStreaming.get()) return

            outStream = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 64 * 1024))
            startEncoderAndDisplay()

            val info = MediaCodec.BufferInfo()
            var bytesSentWindow = 0L
            var framesWindow = 0
            var lastStatsMs = System.currentTimeMillis()
            var configSentForCurrentEncoder = false
            var lastPingMs = System.currentTimeMillis()

            updateNotification("Mengirim ${currentWidth}×${currentHeight} ke $targetIp")
            MirrorState.update(
                isRunning = true,
                statusText = "Terhubung ke $targetIp:$targetPort",
                statsText = "${currentWidth}×${currentHeight} • Memulai video…"
            )

            while (isStreaming.get()) {
                if (restartEncoderRequested.getAndSet(false)) {
                    releaseEncoderOnly()
                    startEncoderAndDisplay()
                    configSentForCurrentEncoder = false
                    updateNotification("Mengirim ${currentWidth}×${currentHeight} ke $targetIp")
                }

                val codec = encoder ?: break
                val outputIndex = try {
                    codec.dequeueOutputBuffer(info, 25_000L)
                } catch (e: IllegalStateException) {
                    if (!isStreaming.get()) break
                    throw e
                }

                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        val csd = combineCsdFromFormat(fmt)
                        if (csd != null && csd.isNotEmpty()) {
                            val sameAsLast = lastConfigBytes?.contentEquals(csd) == true
                            if (!configSentForCurrentEncoder || !sameAsLast) {
                                lastConfigBytes = csd
                                sendConfig(currentWidth, currentHeight, csd)
                                configSentForCurrentEncoder = true
                            }
                        }
                    }

                    outputIndex >= 0 -> {
                        val buf = codec.getOutputBuffer(outputIndex)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(data)

                            val isCodecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isCodecConfig) {
                                val sameAsLast = lastConfigBytes?.contentEquals(data) == true
                                if (!configSentForCurrentEncoder || !sameAsLast) {
                                    lastConfigBytes = data
                                    sendConfig(currentWidth, currentHeight, data)
                                    configSentForCurrentEncoder = true
                                }
                            } else {
                                if (!configSentForCurrentEncoder) {
                                    lastConfigBytes?.let { csd ->
                                        sendConfig(currentWidth, currentHeight, csd)
                                        configSentForCurrentEncoder = true
                                    }
                                }
                                val flags = if (isKeyFrame) StreamProtocol.FLAG_KEYFRAME else StreamProtocol.FLAG_NONE
                                outStream?.let { out ->
                                    StreamProtocol.writePacket(
                                        out,
                                        StreamProtocol.TYPE_VIDEO,
                                        flags,
                                        info.presentationTimeUs,
                                        data
                                    )
                                }
                                bytesSentWindow += data.size
                                framesWindow += 1
                            }
                        }
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastPingMs >= 2000L) {
                    lastPingMs = now
                    outStream?.let { out ->
                        StreamProtocol.writePacket(
                            out,
                            StreamProtocol.TYPE_PING,
                            StreamProtocol.FLAG_NONE,
                            0L,
                            ByteArray(0)
                        )
                    }
                }

                if (now - lastStatsMs >= 1000L) {
                    val elapsedSec = (now - lastStatsMs) / 1000.0
                    val mbps = (bytesSentWindow * 8.0) / 1_000_000.0 / elapsedSec
                    val fpsActual = framesWindow / elapsedSec
                    MirrorState.update(
                        isRunning = true,
                        statusText = "Terhubung ke $targetIp:$targetPort",
                        statsText = String.format(
                            Locale.US,
                            "%dx%d • %.0f fps • %.2f Mbps",
                            currentWidth, currentHeight, fpsActual, mbps
                        )
                    )
                    bytesSentWindow = 0L
                    framesWindow = 0
                    lastStatsMs = now
                }
            }
        } catch (e: Exception) {
            if (isStreaming.get()) {
                finalStatusMessage = "Koneksi gagal / terputus: ${e.message ?: "Koneksi terputus"}"
                finalStatusIsError = true
            }
        } finally {
            // Single-owner teardown prevents MediaCodec native crashes & NetworkOnMainThreadException
            isStreaming.set(false)
            workerThread = null
            releaseEncoderAndDisplay()
            try { outStream?.close() } catch (_: Exception) {}
            outStream = null
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            releaseProjectionOnly()

            val msg = finalStatusMessage
            val isErr = finalStatusIsError
            MirrorState.update(
                isRunning = false,
                statusText = msg,
                statsText = if (isErr) "Periksa kabel OTG / tethering USB dan alamat IP" else "Belum ada aliran video aktif",
                isError = isErr
            )
            stopForegroundCompatRemove()
            stopSelf()
        }
    }

    private fun startEncoderAndDisplay() {
        val (rawW, rawH, dpi) = getScreenSpec()
        val (w, h) = computeAlignedSize(rawW, rawH, maxLong, maxShort)
        currentWidth = w
        currentHeight = h

        val codec = createAndConfigureEncoder(w, h)
        val surface = codec.createInputSurface()
        codec.start()
        try {
            codec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Exception) {}

        encoder = codec
        inputSurface = surface

        val existingVd = virtualDisplay
        if (existingVd != null) {
            existingVd.resize(w, h, dpi)
            existingVd.surface = surface
        } else {
            val proj = mediaProjection ?: throw IllegalStateException("MediaProjection null")
            virtualDisplay = proj.createVirtualDisplay(
                "LayarOTGMirrorDisplay",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
        }
    }

    private fun createAndConfigureEncoder(w: Int, h: Int): MediaCodec {
        val preferred = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                } catch (_: Exception) {}
            }
        }

        val firstCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            firstCodec.configure(preferred, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return firstCodec
        } catch (_: Exception) {
            // Release failed instance cleanly before creating a fresh fallback encoder
            try { firstCodec.release() } catch (_: Exception) {}
        }

        val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val secondCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        secondCodec.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return secondCodec
    }

    private fun combineCsdFromFormat(fmt: MediaFormat): ByteArray? {
        val csd0 = fmt.getByteBuffer("csd-0")
        val csd1 = fmt.getByteBuffer("csd-1")
        if (csd0 == null && csd1 == null) return null
        val b0 = csd0?.let { copyRemaining(it) } ?: ByteArray(0)
        val b1 = csd1?.let { copyRemaining(it) } ?: ByteArray(0)
        return b0 + b1
    }

    private fun copyRemaining(bb: ByteBuffer): ByteArray {
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun sendConfig(width: Int, height: Int, csd: ByteArray) {
        val payload = StreamProtocol.buildConfigPayload(width, height, csd)
        outStream?.let { out ->
            StreamProtocol.writePacket(
                out,
                StreamProtocol.TYPE_CONFIG,
                StreamProtocol.FLAG_NONE,
                0L,
                payload
            )
        }
    }

    private fun getScreenSpec(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), dpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dpi)
        }
    }

    private fun computeAlignedSize(rawW: Int, rawH: Int, boxLong: Int, boxShort: Int): Pair<Int, Int> {
        val isLandscape = rawW >= rawH
        val maxW = if (isLandscape) boxLong else boxShort
        val maxH = if (isLandscape) boxShort else boxLong
        val scale = min(1.0, min(maxW.toDouble() / rawW, maxH.toDouble() / rawH))
        val alignedW = (((rawW * scale).toInt()) / 16 * 16).coerceAtLeast(160)
        val alignedH = (((rawH * scale).toInt()) / 16 * 16).coerceAtLeast(160)
        return alignedW to alignedH
    }

    private fun releaseEncoderOnly() {
        try { virtualDisplay?.surface = null } catch (_: Exception) {}

        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        lastConfigBytes = null
    }

    private fun releaseEncoderAndDisplay() {
        releaseEncoderOnly()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
    }

    private fun releaseProjectionOnly() {
        val proj = mediaProjection
        mediaProjection = null
        if (proj != null) {
            try { proj.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            try { proj.stop() } catch (_: Exception) {}
        }
    }

    private fun requestStop(statusMsg: String, isError: Boolean) {
        finalStatusMessage = statusMsg
        finalStatusIsError = isError
        if (!isStreaming.getAndSet(false)) {
            if (workerThread == null) {
                finishWithoutWorker(statusMsg, isError)
            }
            return
        }
        // Unblock socket connect/write off the main thread; workerThread handles all teardown
        val s = socket
        if (s != null) {
            Thread {
                try { s.close() } catch (_: Exception) {}
            }.start()
        }
    }

    private fun finishWithoutWorker(statusMsg: String, isError: Boolean) {
        releaseProjectionOnly()
        MirrorState.update(
            isRunning = false,
            statusText = statusMsg,
            statsText = if (isError) "Periksa kabel OTG / tethering USB dan alamat IP" else "Belum ada aliran video aktif",
            isError = isError
        )
        stopForegroundCompatRemove()
        stopSelf()
    }

    private fun stopForegroundCompatRemove() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, SenderActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mirror)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
