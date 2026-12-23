package app.tatani.android.tvsync

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

data class VadFrameOutput(
    val rawRms: Float,
    val voiceRms: Float,
    val speechProbability: Float,
    val isAutoPaused: Boolean,
    val activeVadHistorySize: Int,
)

/**
 * Real-time 10 Hz (`100 ms`) Voice Activity Detector on the incoming 16 kHz / 14.7 kHz mono PCM stream:
 * - Applies a 2-pole Butterworth bandpass cascade (`300–3400 Hz`) for flat speech-formant response.
 * - Combines voice-band SNR above a slowly adapting noise floor, voice/full-band energy ratio,
 *   20 ms sub-frame syllabic energy modulation (CV), and zero-crossing rate (`0.03..0.42`).
 * - Detects digital post-HDCP silence (`rawRms < 35.0` for >= 0.5 s -> `PAUSED`; `rawRms >= 60.0` -> resume)
 *   and freezes the 600-bin (60 s) VAD correlation ring while paused so correlation lock survives long pauses.
 */
class TvVoiceActivityDetector(
    private val historyCapacityBins: Int = 600, // 60 seconds @ 10 Hz
) {
    private class Biquad {
        var b0 = 1.0
        var b1 = 0.0
        var b2 = 0.0
        var a1 = 0.0
        var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun resetState() {
            z1 = 0.0
            z2 = 0.0
        }

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    private val highPass300 = Biquad()
    private val lowPass3400 = Biquad()

    private var configuredSampleRate = 0
    private var frameTargetSamples = 1600
    private var frameBuffer = ShortArray(1600)
    private var frameFill = 0

    private var noiseFloorRms = 45.0f
    private var prevSmoothedProb = 0.0f
    private var silentBinsStreak = 0
    private var autoPaused = false

    private val vadRing = FloatArray(historyCapacityBins)
    private var vadWritePos = 0
    private var vadCount = 0

    init {
        configureFilterForSampleRate(16_000)
    }

    @Synchronized
    fun resetAll() {
        frameFill = 0
        noiseFloorRms = 45.0f
        prevSmoothedProb = 0.0f
        silentBinsStreak = 0
        autoPaused = false
        vadWritePos = 0
        vadCount = 0
        highPass300.resetState()
        lowPass3400.resetState()
    }

    @Synchronized
    fun resetCorrelationHistoryOnly() {
        vadWritePos = 0
        vadCount = 0
        prevSmoothedProb = 0.0f
    }

    @Synchronized
    fun activeBinCount(): Int = vadCount

    /**
     * Restores [count] zero-speech bins when a short (< 4s) mid-episode digital-zero cut (e.g. eyecatch
     * fade to black) resumes, keeping the VAD ring buffer 1:1 time-aligned with real video playback.
     */
    @Synchronized
    fun backfillSilentBins(count: Int) {
        val clamped = count.coerceIn(0, vadRing.size)
        repeat(clamped) {
            vadRing[vadWritePos] = 0.0f
            vadWritePos = (vadWritePos + 1) % vadRing.size
            if (vadCount < vadRing.size) vadCount++
        }
    }

    /**
     * Returns the latest [maxBins] active (non-paused) 10 Hz speech probability bins in chronological order.
     */
    @Synchronized
    fun snapshotRecentVadWindow(maxBins: Int): FloatArray {
        val len = minOf(maxBins.coerceAtLeast(0), vadCount)
        if (len == 0) return FloatArray(0)
        val out = FloatArray(len)
        var readIdx = (vadWritePos - len) % vadRing.size
        if (readIdx < 0) readIdx += vadRing.size
        var written = 0
        while (written < len) {
            val chunk = minOf(len - written, vadRing.size - readIdx)
            System.arraycopy(vadRing, readIdx, out, written, chunk)
            readIdx = (readIdx + chunk) % vadRing.size
            written += chunk
        }
        return out
    }

    /**
     * Feeds arbitrary-sized PCM chunks (e.g. 20 ms / 320-sample UDP packets) and invokes [onFrame]
     * for each completed 100 ms (`10 Hz`) frame.
     */
    @Synchronized
    fun acceptPcm(
        samples: ShortArray,
        sampleRate: Int,
        onFrame: (VadFrameOutput) -> Unit,
    ) {
        if (samples.isEmpty() || sampleRate !in 8_000..48_000) return
        if (sampleRate != configuredSampleRate) {
            configureFilterForSampleRate(sampleRate)
        }

        var offset = 0
        while (offset < samples.size) {
            val needed = frameTargetSamples - frameFill
            val copyLen = minOf(needed, samples.size - offset)
            System.arraycopy(samples, offset, frameBuffer, frameFill, copyLen)
            frameFill += copyLen
            offset += copyLen

            if (frameFill == frameTargetSamples) {
                val out = processCompleted100msFrameLocked(frameBuffer, frameTargetSamples)
                frameFill = 0
                onFrame(out)
            }
        }
    }

    private fun processCompleted100msFrameLocked(buf: ShortArray, n: Int): VadFrameOutput {
        var fullSqSum = 0.0
        var voiceSqSum = 0.0
        var zeroCrossings = 0
        var prevFilteredSign = 0

        val subFrames = 5 // 5 x 20 ms sub-frames inside 100 ms
        val subLen = (n / subFrames).coerceAtLeast(1)
        val subVoiceRms = FloatArray(subFrames)
        var subSq = 0.0
        var subIdx = 0
        var subSampleCounter = 0

        for (i in 0 until n) {
            val raw = buf[i].toDouble()
            fullSqSum += raw * raw

            val filtered = lowPass3400.process(highPass300.process(raw))
            voiceSqSum += filtered * filtered

            val sign = if (filtered >= 0.0) 1 else -1
            if (i > 0 && sign != prevFilteredSign) {
                zeroCrossings++
            }
            prevFilteredSign = sign

            subSq += filtered * filtered
            subSampleCounter++
            if (subSampleCounter == subLen && subIdx < subFrames) {
                subVoiceRms[subIdx] = sqrt(subSq / subLen).toFloat()
                subIdx++
                subSq = 0.0
                subSampleCounter = 0
            }
        }

        val rawRms = sqrt(fullSqSum / n).toFloat()
        val voiceRms = sqrt(voiceSqSum / n).toFloat()

        // Post-HDCP digital pause & resume detection
        if (autoPaused) {
            if (rawRms >= AUTO_RESUME_RAW_RMS) {
                autoPaused = false
                silentBinsStreak = 0
            } else {
                return VadFrameOutput(
                    rawRms = rawRms,
                    voiceRms = voiceRms,
                    speechProbability = 0f,
                    isAutoPaused = true,
                    activeVadHistorySize = vadCount,
                )
            }
        } else {
            if (rawRms < AUTO_PAUSE_RAW_RMS) {
                silentBinsStreak++
                if (silentBinsStreak >= AUTO_PAUSE_SILENT_BINS) {
                    autoPaused = true
                    return VadFrameOutput(
                        rawRms = rawRms,
                        voiceRms = voiceRms,
                        speechProbability = 0f,
                        isAutoPaused = true,
                        activeVadHistorySize = vadCount,
                    )
                }
            } else {
                silentBinsStreak = 0
            }
        }

        // Slowly adapting asymmetric noise floor (tracks dips quickly, rises very slowly on music pads)
        if (voiceRms < noiseFloorRms) {
            noiseFloorRms = 0.90f * noiseFloorRms + 0.10f * voiceRms.coerceAtLeast(18.0f)
        } else {
            // Cap upward creep during loud dialogue bursts so continuous conversations don't blind SNR
            val cappedTarget = minOf(voiceRms, noiseFloorRms * 2.2f)
            noiseFloorRms = 0.994f * noiseFloorRms + 0.006f * cappedTarget
        }
        noiseFloorRms = noiseFloorRms.coerceIn(18.0f, 1_800.0f)

        // 1. Voice-band SNR (dB) over noise floor
        val snrDb = (20.0 * log10((voiceRms + 1.0) / (noiseFloorRms + 1.0))).toFloat()
        val snrScore = ((snrDb - 3.0f) / 13.5f).coerceIn(0f, 1f)

        // 2. Voice-band / full-band energy ratio
        val bandEnergyRatio = (voiceSqSum / (fullSqSum + 1.0)).toFloat().coerceIn(0f, 1f)
        val ratioScore = ((bandEnergyRatio - 0.15f) / 0.55f).coerceIn(0f, 1f)

        // 3. 20ms sub-frame syllabic modulation Coefficient of Variation (CV)
        var meanSub = 0f
        for (v in subVoiceRms) meanSub += v
        meanSub /= subFrames
        var varSub = 0f
        for (v in subVoiceRms) {
            val d = v - meanSub
            varSub += d * d
        }
        val stdSub = sqrt(varSub / subFrames)
        val cv = stdSub / (meanSub + 1.0f)
        val syllabicScore = (cv / 0.36f).coerceIn(0f, 1f)

        // 4. Plausible speech Zero-Crossing Rate gate (0.03 .. 0.42)
        val zcr = zeroCrossings.toFloat() / (n - 1).coerceAtLeast(1)
        val zcrGate = when {
            zcr in 0.03f..0.42f -> 1.0f
            zcr < 0.012f || zcr > 0.58f -> 0.25f
            zcr < 0.03f -> 0.25f + 0.75f * ((zcr - 0.012f) / 0.018f)
            else -> 0.25f + 0.75f * ((0.58f - zcr) / 0.16f)
        }.coerceIn(0.25f, 1.0f)

        val rawProb = if (voiceRms < 38.0f) {
            0.0f
        } else {
            val weighted = (0.52f * snrScore + 0.26f * ratioScore + 0.22f * syllabicScore) * zcrGate
            weighted.coerceIn(0f, 1f)
        }

        val smoothed = (0.72f * rawProb + 0.28f * prevSmoothedProb).coerceIn(0f, 1f)
        prevSmoothedProb = smoothed

        // Append to 60s 10Hz correlation ring buffer
        vadRing[vadWritePos] = smoothed
        vadWritePos = (vadWritePos + 1) % vadRing.size
        if (vadCount < vadRing.size) vadCount++

        return VadFrameOutput(
            rawRms = rawRms,
            voiceRms = voiceRms,
            speechProbability = smoothed,
            isAutoPaused = false,
            activeVadHistorySize = vadCount,
        )
    }

    private fun configureFilterForSampleRate(sr: Int) {
        configuredSampleRate = sr
        frameTargetSamples = (sr / 10).coerceAtLeast(800)
        if (frameBuffer.size != frameTargetSamples) {
            frameBuffer = ShortArray(frameTargetSamples)
        }
        frameFill = 0

        val q = 0.7071067811865475 // 1 / sqrt(2) Butterworth
        // 2-pole Butterworth High-Pass @ 300 Hz
        run {
            val w0 = 2.0 * PI * 300.0 / sr
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            highPass300.b0 = ((1.0 + cosW0) / 2.0) / a0
            highPass300.b1 = (-(1.0 + cosW0)) / a0
            highPass300.b2 = ((1.0 + cosW0) / 2.0) / a0
            highPass300.a1 = (-2.0 * cosW0) / a0
            highPass300.a2 = (1.0 - alpha) / a0
            highPass300.resetState()
        }
        // 2-pole Butterworth Low-Pass @ 3400 Hz (clamped safely below Nyquist)
        run {
            val fc = 3400.0.coerceAtMost(sr * 0.44)
            val w0 = 2.0 * PI * fc / sr
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            lowPass3400.b0 = ((1.0 - cosW0) / 2.0) / a0
            lowPass3400.b1 = (1.0 - cosW0) / a0
            lowPass3400.b2 = ((1.0 - cosW0) / 2.0) / a0
            lowPass3400.a1 = (-2.0 * cosW0) / a0
            lowPass3400.a2 = (1.0 - alpha) / a0
            lowPass3400.resetState()
        }
    }

    companion object {
        const val AUTO_PAUSE_RAW_RMS = 4.5f
        const val AUTO_RESUME_RAW_RMS = 16.0f
        const val AUTO_PAUSE_SILENT_BINS = 15 // 1.5 seconds of true digital zero @ 10 Hz
    }
}
