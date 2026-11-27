package com.lunaexplorer.app.playback

import androidx.media3.common.util.Log

// Media3 logs malformed subtitle lines verbatim and has a single process-wide log level.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object VaultMediaDiagnostics {
    private var readers = 0
    private var previous = Log.LOG_LEVEL_ALL

    @Synchronized private fun enter() {
        if (readers++ == 0) {
            previous = Log.getLogLevel()
            Log.setLogLevel(Log.LOG_LEVEL_OFF)
        }
    }

    @Synchronized private fun leave() {
        if (--readers == 0) Log.setLogLevel(previous)
    }

    suspend fun <T> protect(privateMedia: Boolean, read: suspend () -> T): T {
        if (!privateMedia) return read()
        enter()
        return try { read() } finally { leave() }
    }
}
