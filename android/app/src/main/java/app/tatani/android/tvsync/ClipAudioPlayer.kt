package app.tatani.android.tvsync

import android.media.MediaPlayer
import java.io.File

/**
 * Plays locally mined 16 kHz `.wav` dialogue clips saved from TV Live Sync on Sprint, Learn,
 * Episode, and Watch Companion flashcards.
 */
class ClipAudioPlayer {
    private val lock = Any()
    private var player: MediaPlayer? = null

    fun playFile(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val file = File(path)
        if (!file.exists() || file.length() <= 44L) return false

        synchronized(lock) {
            stopLocked()
            return runCatching {
                val mp = MediaPlayer()
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { completed ->
                    synchronized(lock) {
                        if (player === completed) {
                            player = null
                        }
                        runCatching { completed.release() }
                    }
                }
                mp.setOnErrorListener { errored, _, _ ->
                    synchronized(lock) {
                        if (player === errored) {
                            player = null
                        }
                        runCatching { errored.release() }
                    }
                    true
                }
                mp.prepare()
                mp.start()
                player = mp
                true
            }.getOrDefault(false)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val existing = player
        player = null
        if (existing != null) {
            runCatching {
                if (existing.isPlaying) existing.stop()
            }
            runCatching { existing.release() }
        }
    }
}
