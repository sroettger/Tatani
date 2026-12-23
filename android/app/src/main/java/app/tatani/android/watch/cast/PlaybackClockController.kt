package app.tatani.android.watch.cast

enum class ClockSourceMode {
    CAST_LIVE,
    LOCAL_MANUAL,
}

data class PlaybackClockSnapshot(
    val mode: ClockSourceMode = ClockSourceMode.LOCAL_MANUAL,
    val isPlaying: Boolean = false,
    val anchorRawVideoMs: Long = 0L,
    val anchorElapsedMs: Long = 0L,
    val playbackRate: Double = 1.0,
    val durationMs: Long? = null,
    val subtitleOffsetMs: Long = 0L,
    val autoDrmFallback: Boolean = false,
) {
    fun computeRawVideoMs(nowElapsedMs: Long): Long {
        val raw = if (!isPlaying) {
            anchorRawVideoMs
        } else {
            val deltaElapsed = (nowElapsedMs - anchorElapsedMs).coerceAtLeast(0L)
            anchorRawVideoMs + (deltaElapsed * playbackRate).toLong()
        }
        val clampedLow = raw.coerceAtLeast(0L)
        return if (durationMs != null && durationMs > 0L) {
            clampedLow.coerceAtMost(durationMs)
        } else {
            clampedLow
        }
    }

    fun computeEffectiveCueMs(nowElapsedMs: Long): Long =
        (computeRawVideoMs(nowElapsedMs) + subtitleOffsetMs).coerceAtLeast(0L)
}

/**
 * Pure state calculator driving 60 fps subtitle timing interpolation from either live Chromecast
 * `MEDIA_STATUS` snapshots or the manual local-clock fallback (used when watching offline or when
 * a DRM Cast app hides `currentTime`).
 */
object PlaybackClockTransitions {
    fun applyCastUpdate(
        prev: PlaybackClockSnapshot,
        cast: CastSessionState,
        nowElapsedMs: Long,
        forceManualMode: Boolean,
    ): PlaybackClockSnapshot {
        if (forceManualMode || !cast.isConnected) {
            return if (prev.mode == ClockSourceMode.CAST_LIVE) {
                val frozenPos = prev.computeRawVideoMs(nowElapsedMs)
                prev.copy(
                    mode = ClockSourceMode.LOCAL_MANUAL,
                    isPlaying = false,
                    anchorRawVideoMs = frozenPos,
                    anchorElapsedMs = nowElapsedMs,
                    autoDrmFallback = false,
                )
            } else {
                prev
            }
        }

        if (cast.drmTimeHidden) {
            val carryPos = prev.computeRawVideoMs(nowElapsedMs)
            return prev.copy(
                mode = ClockSourceMode.LOCAL_MANUAL,
                isPlaying = if (prev.autoDrmFallback) prev.isPlaying else cast.playerState == "PLAYING",
                anchorRawVideoMs = carryPos,
                anchorElapsedMs = nowElapsedMs,
                autoDrmFallback = true,
            )
        }

        if (cast.mediaSessionId == null) {
            return prev
        }

        val rawMs = (cast.currentTimeSec * 1000.0).toLong().coerceAtLeast(0L)
        val anchorTime = if (cast.updatedAtElapsedMs > 0L) cast.updatedAtElapsedMs else nowElapsedMs
        val durMs = cast.durationSec?.takeIf { it > 0.0 }?.let { (it * 1000.0).toLong() } ?: prev.durationMs

        return prev.copy(
            mode = ClockSourceMode.CAST_LIVE,
            isPlaying = cast.playerState == "PLAYING",
            anchorRawVideoMs = rawMs,
            anchorElapsedMs = anchorTime,
            playbackRate = cast.playbackRate.takeIf { it > 0.0 } ?: 1.0,
            durationMs = durMs,
            autoDrmFallback = false,
        )
    }

    fun setManualPlaying(
        prev: PlaybackClockSnapshot,
        playing: Boolean,
        nowElapsedMs: Long,
    ): PlaybackClockSnapshot {
        val curRaw = prev.computeRawVideoMs(nowElapsedMs)
        return prev.copy(
            mode = ClockSourceMode.LOCAL_MANUAL,
            isPlaying = playing,
            anchorRawVideoMs = curRaw,
            anchorElapsedMs = nowElapsedMs,
        )
    }

    fun seekRawVideoMs(
        prev: PlaybackClockSnapshot,
        targetRawVideoMs: Long,
        nowElapsedMs: Long,
        resumePlay: Boolean? = null,
    ): PlaybackClockSnapshot {
        val clamped = targetRawVideoMs.coerceAtLeast(0L).let {
            val dur = prev.durationMs
            if (dur != null && dur > 0L) it.coerceAtMost(dur) else it
        }
        return prev.copy(
            anchorRawVideoMs = clamped,
            anchorElapsedMs = nowElapsedMs,
            isPlaying = resumePlay ?: prev.isPlaying,
        )
    }

    fun withSubtitleOffset(
        prev: PlaybackClockSnapshot,
        newOffsetMs: Long,
    ): PlaybackClockSnapshot = prev.copy(
        subtitleOffsetMs = newOffsetMs.coerceIn(-600_000L, 600_000L),
    )

    /**
     * Computes the exact `subtitleOffsetMs` needed so that the current video playback position
     * aligns immediately with [targetCueStartMs] ("Sync to This Line").
     */
    fun computeOffsetToAlignCue(
        prev: PlaybackClockSnapshot,
        targetCueStartMs: Long,
        nowElapsedMs: Long,
    ): Long {
        val rawNow = prev.computeRawVideoMs(nowElapsedMs)
        return (targetCueStartMs - rawNow).coerceIn(-600_000L, 600_000L)
    }
}
