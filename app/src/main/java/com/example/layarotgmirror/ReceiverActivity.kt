package com.example.layarotgmirror

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var rootReceiver: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var layoutWaiting: View
    private lateinit var layoutHud: LinearLayout
    private lateinit var tvIpAddresses: TextView
    private lateinit var etReceiverPort: EditText
    private lateinit var tvHudStats: TextView

    private val prefs by lazy { getSharedPreferences("layar_otg_prefs", Context.MODE_PRIVATE) }

    private val running = AtomicBoolean(false)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var activeClient: Socket? = null
    private var serverThread: Thread? = null
    @Volatile
    private var listenPort: Int = StreamProtocol.DEFAULT_PORT

    // Guards encoder/decoder lifecycle & input buffer feeding separately from renderThread blocking
    private val lifecycleLock = Any()
    private val inputLock = Any()
    @Volatile
    private var decoder: MediaCodec? = null
    private var renderThread: Thread? = null
    private val decoderActive = AtomicBoolean(false)

    @Volatile
    private var surfaceReady = false
    @Volatile
    private var pendingConfig: StreamProtocol.ConfigData? = null
    @Volatile
    private var currentVideoW = 0
    @Volatile
    private var currentVideoH = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_receiver)
        hideSystemBars()

        rootReceiver = findViewById(R.id.rootReceiver)
        surfaceView = findViewById(R.id.surfaceView)
        layoutWaiting = findViewById(R.id.layoutWaiting)
        layoutHud = findViewById(R.id.layoutHud)
        tvIpAddresses = findViewById(R.id.tvIpAddresses)
        etReceiverPort = findViewById(R.id.etReceiverPort)
        tvHudStats = findViewById(R.id.tvHudStats)

        listenPort = prefs.getInt("receiver_port", StreamProtocol.DEFAULT_PORT)
            .takeIf { it in 1024..65535 } ?: StreamProtocol.DEFAULT_PORT
        etReceiverPort.setText(listenPort.toString())

        surfaceView.holder.addCallback(this)

        rootReceiver.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (currentVideoW > 0 && currentVideoH > 0) {
                applyAspectRatio(currentVideoW, currentVideoH)
            }
        }

        // Tap screen during playback to show/hide HUD bar
        surfaceView.setOnClickListener {
            if (layoutWaiting.visibility == View.GONE) {
                layoutHud.visibility =
                    if (layoutHud.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        findViewById<Button>(R.id.btnApplyPort).setOnClickListener {
            applyPortChange()
        }
        findViewById<Button>(R.id.btnRefreshIp).setOnClickListener {
            refreshIpDisplay()
        }
        findViewById<Button>(R.id.btnExitWaiting).setOnClickListener {
            finish()
        }
        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            disconnectCurrentClient()
        }

        refreshIpDisplay()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        startServer()
    }

    override fun onStop() {
        stopServer()
        super.onStop()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        pendingConfig?.let { cfg ->
            Thread({ configureDecoder(cfg) }, "LayarOTGSurfaceConfig").apply {
                isDaemon = true
                start()
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        releaseDecoder()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun applyPortChange() {
        val parsed = etReceiverPort.text.toString().trim().toIntOrNull()
        if (parsed == null || parsed !in 1024..65535) {
            Toast.makeText(this, "Port harus di antara 1024 dan 65535.", Toast.LENGTH_SHORT).show()
            return
        }
        if (parsed == listenPort && running.get()) {
            refreshIpDisplay()
            Toast.makeText(this, "Server sudah aktif di port $listenPort.", Toast.LENGTH_SHORT).show()
            return
        }
        listenPort = parsed
        prefs.edit().putInt("receiver_port", parsed).apply()
        stopServer()
        startServer()
        Toast.makeText(this, "Server dipindah ke port $parsed.", Toast.LENGTH_SHORT).show()
    }

    private fun refreshIpDisplay() {
        val candidates = NetworkUtils.getLocalIpv4Candidates()
        if (candidates.isEmpty()) {
            tvIpAddresses.text =
                "Belum ada jaringan lokal aktif.\nAktifkan USB Tethering atau Wi-Fi/Hotspot,\nlalu tekan Segarkan IP."
        } else {
            tvIpAddresses.text = candidates.joinToString("\n") {
                "${it.address}   (${it.label})"
            }
        }
    }

    private fun startServer() {
        if (running.getAndSet(true)) return
        val portToBind = listenPort
        serverThread = Thread({
            var localServer: ServerSocket? = null
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(portToBind))
                localServer = ss
                serverSocket = ss

                while (running.get()) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            layoutWaiting.visibility = View.VISIBLE
                            layoutHud.visibility = View.GONE
                            refreshIpDisplay()
                        }
                    }

                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    activeClient = client
                    handleClient(client)
                }
            } catch (e: Exception) {
                if (running.get()) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            tvIpAddresses.text =
                                "Gagal membuka server port $portToBind: ${e.message}"
                        }
                    }
                }
            } finally {
                try { localServer?.close() } catch (_: Exception) {}
                if (serverSocket === localServer) {
                    serverSocket = null
                }
                releaseDecoder()
            }
        }, "LayarOTGReceiverServer").apply {
            isDaemon = true
            start()
        }
    }

    private fun handleClient(client: Socket) {
        var bytesWindow = 0L
        var framesWindow = 0
        var lastStatsMs = System.currentTimeMillis()
        val remoteIp = client.inetAddress?.hostAddress ?: "Pengirim"

        try {
            client.tcpNoDelay = true
            client.receiveBufferSize = 256 * 1024
            val input = DataInputStream(BufferedInputStream(client.getInputStream(), 64 * 1024))

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    layoutWaiting.visibility = View.GONE
                    layoutHud.visibility = View.VISIBLE
                    tvHudStats.text = "Terhubung dari $remoteIp • Menunggu frame…"
                }
            }

            while (running.get() && !client.isClosed) {
                val packet = StreamProtocol.readPacket(input) ?: break
                when (packet.type) {
                    StreamProtocol.TYPE_CONFIG -> {
                        val cfg = StreamProtocol.parseConfigPayload(packet.payload) ?: continue
                        pendingConfig = cfg
                        currentVideoW = cfg.width
                        currentVideoH = cfg.height
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                applyAspectRatio(cfg.width, cfg.height)
                            }
                        }
                        if (surfaceReady) {
                            configureDecoder(cfg)
                        }
                    }

                    StreamProtocol.TYPE_VIDEO -> {
                        feedDecoder(packet.payload, packet.timestampUs)
                        bytesWindow += packet.payload.size
                        framesWindow += 1
                    }

                    StreamProtocol.TYPE_PING -> {
                        // Keep-alive packet
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastStatsMs >= 1000L) {
                    val elapsedSec = (now - lastStatsMs) / 1000.0
                    val mbps = (bytesWindow * 8.0) / 1_000_000.0 / elapsedSec
                    val fps = framesWindow / elapsedSec
                    val w = currentVideoW
                    val h = currentVideoH
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            tvHudStats.text = String.format(
                                Locale.US,
                                "%s • %dx%d • %.0f fps • %.2f Mbps  (ketuk layar untuk sembunyikan)",
                                remoteIp, w, h, fps, mbps
                            )
                        }
                    }
                    bytesWindow = 0L
                    framesWindow = 0
                    lastStatsMs = now
                }
            }
        } catch (_: Exception) {
            // Client disconnected or read interrupted
        } finally {
            try { client.close() } catch (_: Exception) {}
            if (activeClient === client) {
                activeClient = null
            }
            pendingConfig = null
            currentVideoW = 0
            currentVideoH = 0
            releaseDecoder()
        }
    }

    private fun configureDecoder(cfg: StreamProtocol.ConfigData) {
        synchronized(lifecycleLock) {
            releaseDecoderLocked()
            if (!surfaceReady) return
            val surface = surfaceView.holder.surface
            if (surface == null || !surface.isValid) return

            try {
                val format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC,
                    cfg.width,
                    cfg.height
                ).apply {
                    if (cfg.csd.isNotEmpty()) {
                        val (sps, pps) = splitSpsPps(cfg.csd)
                        if (sps != null && pps != null) {
                            setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                            setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                        } else {
                            setByteBuffer("csd-0", ByteBuffer.wrap(cfg.csd))
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        } catch (_: Exception) {}
                    }
                }

                val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec.configure(format, surface, null, 0)
                codec.start()

                synchronized(inputLock) {
                    decoder = codec
                    decoderActive.set(true)
                }

                renderThread = Thread({ drainDecoderLoop(codec) }, "LayarOTGDecoderRender").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        tvHudStats.text = "Gagal memulai decoder: ${e.message}"
                    }
                }
            }
        }
    }

    // Splits Annex-B H.264 CSD bytes into separate SPS (csd-0) and PPS (csd-1) for strict decoders
    private fun splitSpsPps(csd: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = mutableListOf<Pair<Int, Int>>() // (offset, startCodeLen)
        var i = 0
        while (i + 3 < csd.size) {
            if (csd[i] == 0.toByte() && csd[i + 1] == 0.toByte()) {
                if (i + 3 < csd.size && csd[i + 2] == 0.toByte() && csd[i + 3] == 1.toByte()) {
                    starts.add(i to 4)
                    i += 4
                    continue
                } else if (csd[i + 2] == 1.toByte()) {
                    starts.add(i to 3)
                    i += 3
                    continue
                }
            }
            i++
        }
        if (starts.size < 2) return null to null

        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val (pos, scLen) = starts[idx]
            val end = if (idx + 1 < starts.size) starts[idx + 1].first else csd.size
            val nalStart = pos + scLen
            if (nalStart >= end) continue
            val nalType = csd[nalStart].toInt() and 0x1F
            val chunk = csd.copyOfRange(pos, end)
            when (nalType) {
                7 -> sps = chunk
                8 -> pps = chunk
            }
        }
        return sps to pps
    }

    private fun feedDecoder(data: ByteArray, timestampUs: Long) {
        synchronized(inputLock) {
            val codec = decoder ?: return
            if (!decoderActive.get()) return
            try {
                val inIndex = codec.dequeueInputBuffer(20_000L)
                if (inIndex >= 0) {
                    val inBuf = codec.getInputBuffer(inIndex) ?: return
                    inBuf.clear()
                    if (data.size <= inBuf.remaining()) {
                        inBuf.put(data)
                        codec.queueInputBuffer(inIndex, 0, data.size, timestampUs, 0)
                    } else {
                        codec.queueInputBuffer(inIndex, 0, 0, timestampUs, 0)
                    }
                }
            } catch (_: Exception) {
                // Decoder stopped or reconfigured
            }
        }
    }

    private fun drainDecoderLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (decoderActive.get() && running.get() && decoder === codec) {
            val outIndex = try {
                codec.dequeueOutputBuffer(info, 25_000L)
            } catch (_: Exception) {
                break
            }
            if (outIndex >= 0) {
                try {
                    codec.releaseOutputBuffer(outIndex, true)
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    private fun releaseDecoder() {
        synchronized(lifecycleLock) {
            releaseDecoderLocked()
        }
    }

    private fun releaseDecoderLocked() {
        decoderActive.set(false)
        val t = renderThread
        renderThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        val codec = synchronized(inputLock) {
            val c = decoder
            decoder = null
            c
        }
        if (codec != null) {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
        }
    }

    private fun applyAspectRatio(videoW: Int, videoH: Int) {
        val containerW = rootReceiver.width
        val containerH = rootReceiver.height
        if (containerW <= 0 || containerH <= 0 || videoW <= 0 || videoH <= 0) return

        val containerRatio = containerW.toFloat() / containerH
        val videoRatio = videoW.toFloat() / videoH

        val lp = surfaceView.layoutParams
        if (videoRatio > containerRatio) {
            lp.width = containerW
            lp.height = (containerW / videoRatio).toInt()
        } else {
            lp.height = containerH
            lp.width = (containerH * videoRatio).toInt()
        }
        surfaceView.layoutParams = lp
    }

    private fun disconnectCurrentClient() {
        val oldClient = activeClient
        activeClient = null
        if (oldClient != null) {
            Thread {
                try { oldClient.close() } catch (_: Exception) {}
            }.start()
        }
    }

    private fun stopServer() {
        if (!running.getAndSet(false)) return
        // Capture local refs BEFORE spawning close thread so a rapid restart never loses new refs
        val oldClient = activeClient
        val oldServer = serverSocket
        activeClient = null
        serverSocket = null

        Thread {
            try { oldClient?.close() } catch (_: Exception) {}
            try { oldServer?.close() } catch (_: Exception) {}
        }.start()

        val oldThread = serverThread
        serverThread = null
        if (oldThread != null && oldThread !== Thread.currentThread()) {
            try { oldThread.join(200L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseDecoder()
    }
}
