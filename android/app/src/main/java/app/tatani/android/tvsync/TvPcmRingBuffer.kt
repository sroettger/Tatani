package app.tatani.android.tvsync

/**
 * Thread-safe rolling 60-second mono 16-bit PCM ring buffer (`~1.92 MB` at 16 kHz).
 * Powers:
 * 1. Optional 10-second WAV instant cross-language lock via dynamically discovered Gemini Flash models,
 * 2. On-phone dialogue line replay (`🔊`) without pausing or rewinding the TV, and
 * 3. 1-tap DVR audio snippet mining for flashcards (`[cue.startMs - 250ms .. cue.endMs + 350ms]`)
 *    for any line spoken within the last 60 seconds!
 */
class TvPcmRingBuffer(
    private val maxSeconds: Int = 60,
) {
    private var sampleRate: Int = 16_000
    private var ring: ShortArray = ShortArray(sampleRate * maxSeconds)
    private var writePos: Int = 0
    private var validCount: Int = 0

    @Synchronized
    fun currentSampleRate(): Int = sampleRate

    @Synchronized
    fun availableDurationMs(): Long =
        if (sampleRate <= 0) 0L else (validCount.toLong() * 1000L) / sampleRate

    @Synchronized
    fun clear() {
        writePos = 0
        validCount = 0
    }

    @Synchronized
    fun append(samples: ShortArray, incomingSampleRate: Int) {
        if (samples.isEmpty() || incomingSampleRate !in 8_000..48_000) return
        if (incomingSampleRate != sampleRate) {
            sampleRate = incomingSampleRate
            ring = ShortArray(sampleRate * maxSeconds)
            writePos = 0
            validCount = 0
        }

        val cap = ring.size
        var srcIdx = if (samples.size > cap) samples.size - cap else 0
        val toCopy = samples.size - srcIdx

        while (srcIdx < samples.size) {
            val chunk = minOf(samples.size - srcIdx, cap - writePos)
            System.arraycopy(samples, srcIdx, ring, writePos, chunk)
            writePos = (writePos + chunk) % cap
            srcIdx += chunk
        }
        validCount = minOf(cap, validCount + toCopy)
    }

    /**
     * Copies the most recent [seconds] of buffered mono PCM samples (`(samples, sampleRate)`).
     */
    @Synchronized
    fun extractRecentSeconds(seconds: Double): Pair<ShortArray, Int>? {
        if (validCount <= 0 || seconds <= 0.0) return null
        val requested = (seconds * sampleRate).toInt().coerceIn(1, validCount)
        return copyBackFromTailLocked(samplesBackStart = requested, sampleLen = requested) to sampleRate
    }

    /**
     * Extracts the exact PCM slice for a subtitle cue `[cueStartMs - prePadMs .. cueEndMs + postPadMs]`
     * relative to the current synced `currentHeadStreamMs` (where `currentHeadStreamMs` represents the
     * episode timestamp corresponding to the newest non-paused audio sample in the buffer, plus any
     * post-pause silent samples that may have arrived).
     */
    @Synchronized
    fun extractCueClip(
        newestAudioPlaybackMs: Long,
        silentTailMsInBuffer: Long,
        cueStartMs: Long,
        cueEndMs: Long,
        prePadMs: Long = 250L,
        postPadMs: Long = 350L,
    ): Pair<ShortArray, Int>? {
        if (validCount <= 0 || cueEndMs <= cueStartMs) return null
        val clipStartMs = (cueStartMs - prePadMs).coerceAtLeast(0L)
        val clipEndMs = (cueEndMs + postPadMs).coerceAtMost(newestAudioPlaybackMs)
        if (clipEndMs - clipStartMs < 350L) return null

        // Total buffer head corresponds to `newestAudioPlaybackMs + silentTailMsInBuffer`
        val headEquivalentMs = newestAudioPlaybackMs + silentTailMsInBuffer.coerceAtLeast(0L)
        val msAgoStart = headEquivalentMs - clipStartMs
        val msAgoEnd = (headEquivalentMs - clipEndMs).coerceAtLeast(0L)
        if (msAgoStart <= msAgoEnd) return null

        val samplesBackStart = ((msAgoStart * sampleRate) / 1000L).toInt()
        val samplesBackEnd = ((msAgoEnd * sampleRate) / 1000L).toInt()
        if (samplesBackEnd >= validCount) return null

        val clampedStartBack = samplesBackStart.coerceAtMost(validCount)
        val len = clampedStartBack - samplesBackEnd
        if (len < sampleRate / 3) return null // require >= 0.33s of audio

        return copyBackFromTailLocked(samplesBackStart = clampedStartBack, sampleLen = len) to sampleRate
    }

    private fun copyBackFromTailLocked(samplesBackStart: Int, sampleLen: Int): ShortArray {
        val cap = ring.size
        val out = ShortArray(sampleLen)
        var readPos = (writePos - samplesBackStart) % cap
        if (readPos < 0) readPos += cap

        var written = 0
        while (written < sampleLen) {
            val chunk = minOf(sampleLen - written, cap - readPos)
            System.arraycopy(ring, readPos, out, written, chunk)
            readPos = (readPos + chunk) % cap
            written += chunk
        }
        return out
    }
}
