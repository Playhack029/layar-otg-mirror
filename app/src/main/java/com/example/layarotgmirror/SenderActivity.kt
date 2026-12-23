package com.example.layarotgmirror

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class SenderActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var etTargetIp: EditText
    private lateinit var etPort: EditText
    private lateinit var spResolution: Spinner
    private lateinit var spFps: Spinner
    private lateinit var spBitrate: Spinner
    private lateinit var btnToggleShare: Button

    private val prefs by lazy { getSharedPreferences("layar_otg_prefs", Context.MODE_PRIVATE) }

    private val resOptions = listOf(
        "540p (Paling ringan)" to Pair(960, 540),
        "720p (Direkomendasikan)" to Pair(1280, 720),
        "1080p (Tajam)" to Pair(1920, 1080)
    )
    private val fpsOptions = listOf("30 fps" to 30, "60 fps" to 60)
    private val bitrateOptions = listOf(
        "2 Mbps" to 2_000_000,
        "4 Mbps" to 4_000_000,
        "6 Mbps" to 6_000_000,
        "8 Mbps" to 8_000_000
    )

    private var pendingStartConfig: StartConfig? = null

    private data class StartConfig(
        val ip: String,
        val port: Int,
        val maxLong: Int,
        val maxShort: Int,
        val fps: Int,
        val bitrate: Int
    )

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed regardless; service notification visibility only matters on Android 13+
        requestMediaProjection()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val config = pendingStartConfig ?: return@registerForActivityResult
        pendingStartConfig = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startCaptureService(result.resultCode, result.data!!, config)
        } else {
            Toast.makeText(this, "Izin tangkap layar dibatalkan.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sender)

        tvStatus = findViewById(R.id.tvSenderStatus)
        tvStats = findViewById(R.id.tvSenderStats)
        etTargetIp = findViewById(R.id.etTargetIp)
        etPort = findViewById(R.id.etPort)
        spResolution = findViewById(R.id.spResolution)
        spFps = findViewById(R.id.spFps)
        spBitrate = findViewById(R.id.spBitrate)
        btnToggleShare = findViewById(R.id.btnToggleShare)

        spResolution.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            resOptions.map { it.first }
        )
        spFps.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            fpsOptions.map { it.first }
        )
        spBitrate.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            bitrateOptions.map { it.first }
        )

        // Restore saved preferences
        etTargetIp.setText(prefs.getString("last_ip", ""))
        etPort.setText(prefs.getInt("last_port", StreamProtocol.DEFAULT_PORT).toString())
        spResolution.setSelection(prefs.getInt("last_res_idx", 1))
        spFps.setSelection(prefs.getInt("last_fps_idx", 0))
        spBitrate.setSelection(prefs.getInt("last_br_idx", 1))

        btnToggleShare.setOnClickListener {
            if (MirrorState.current.isRunning) {
                stopCaptureService()
            } else {
                prepareAndStart()
            }
        }

        findViewById<Button>(R.id.btnOpenTethering).setOnClickListener {
            openTetheringSettings()
        }
    }

    override fun onStart() {
        super.onStart()
        MirrorState.setListener { snap ->
            renderState(snap)
        }
    }

    override fun onStop() {
        MirrorState.setListener(null)
        super.onStop()
    }

    private fun renderState(snap: MirrorState.Snapshot) {
        tvStatus.text = snap.statusText
        val colorRes = when {
            snap.isError -> R.color.accent_rose
            snap.isRunning -> R.color.accent_emerald
            else -> R.color.accent_cyan
        }
        tvStatus.setTextColor(ContextCompat.getColor(this, colorRes))
        tvStats.text = snap.statsText

        if (snap.isRunning) {
            btnToggleShare.text = getString(R.string.btn_stop_share)
            btnToggleShare.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_rose)
        } else {
            btnToggleShare.text = getString(R.string.btn_start_share)
            btnToggleShare.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_emerald)
        }
    }

    private fun prepareAndStart() {
        val ip = etTargetIp.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "Masukkan alamat IP HP Layar Monitor dulu.", Toast.LENGTH_SHORT).show()
            return
        }
        val port = etPort.text.toString().trim().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "Port harus di antara 1024 dan 65535.", Toast.LENGTH_SHORT).show()
            return
        }

        val (maxLong, maxShort) = resOptions[spResolution.selectedItemPosition].second
        val fps = fpsOptions[spFps.selectedItemPosition].second
        val bitrate = bitrateOptions[spBitrate.selectedItemPosition].second

        prefs.edit()
            .putString("last_ip", ip)
            .putInt("last_port", port)
            .putInt("last_res_idx", spResolution.selectedItemPosition)
            .putInt("last_fps_idx", spFps.selectedItemPosition)
            .putInt("last_br_idx", spBitrate.selectedItemPosition)
            .apply()

        pendingStartConfig = StartConfig(ip, port, maxLong, maxShort, fps, bitrate)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestMediaProjection()
        }
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun startCaptureService(resultCode: Int, resultData: Intent, cfg: StartConfig) {
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, resultData)
            putExtra(ScreenCaptureService.EXTRA_TARGET_IP, cfg.ip)
            putExtra(ScreenCaptureService.EXTRA_TARGET_PORT, cfg.port)
            putExtra(ScreenCaptureService.EXTRA_MAX_LONG, cfg.maxLong)
            putExtra(ScreenCaptureService.EXTRA_MAX_SHORT, cfg.maxShort)
            putExtra(ScreenCaptureService.EXTRA_FPS, cfg.fps)
            putExtra(ScreenCaptureService.EXTRA_BITRATE, cfg.bitrate)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopCaptureService() {
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        startService(intent)
    }

    private fun openTetheringSettings() {
        val intents = listOf(
            Intent().apply {
                component = ComponentName(
                    "com.android.settings",
                    "com.android.settings.TetherSettings"
                )
            },
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (candidate in intents) {
            try {
                startActivity(candidate)
                return
            } catch (_: Exception) {
                // try next
            }
        }
    }
}
