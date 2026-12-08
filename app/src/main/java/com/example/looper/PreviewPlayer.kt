package com.example.looper

import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Reproductor sencillo para escuchar sesiones antes de guardarlas. */
class PreviewPlayer {
    private var mp: MediaPlayer? = null
    var playingPath by mutableStateOf<String?>(null)
        private set

    fun toggle(path: String) {
        if (playingPath == path) { stop(); return }
        stop()
        try {
            val m = MediaPlayer()
            m.setDataSource(path)
            m.setOnCompletionListener { stop() }
            m.prepare()
            m.start()
            mp = m
            playingPath = path
        } catch (_: Exception) {
            stop()
        }
    }

    fun stop() {
        try { mp?.stop() } catch (_: Exception) {}
        mp?.release()
        mp = null
        playingPath = null
    }
}
