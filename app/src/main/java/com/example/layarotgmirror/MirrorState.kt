package com.example.layarotgmirror

import android.os.Handler
import android.os.Looper

object MirrorState {
    data class Snapshot(
        val isRunning: Boolean = false,
        val statusText: String = "Status: Siap digunakan",
        val statsText: String = "Belum ada aliran video aktif",
        val isError: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: ((Snapshot) -> Unit)? = null

    @Volatile
    var current: Snapshot = Snapshot()
        private set

    fun setListener(cb: ((Snapshot) -> Unit)?) {
        listener = cb
        cb?.let { callback ->
            val snap = current
            mainHandler.post { callback(snap) }
        }
    }

    fun update(isRunning: Boolean, statusText: String, statsText: String, isError: Boolean = false) {
        val snap = Snapshot(isRunning, statusText, statsText, isError)
        current = snap
        val cb = listener
        if (cb != null) {
            mainHandler.post { cb(snap) }
        }
    }
}
