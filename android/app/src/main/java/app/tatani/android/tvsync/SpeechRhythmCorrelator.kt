package app.tatani.android.tvsync

import app.tatani.android.watch.RawTimedCue
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 10 Hz (`100 ms` per bin) subtitle speech-presence reference grid with soft ±0.2 s boundary ramps
 * and precomputed prefix sums for `< 3 ms` full-episode Pearson cross-correlation.
 */
class SubtitleTimelineGrid private constructor(
    val bins: FloatArray,
    private val prefixSum: DoubleArray,
    private val prefixSqSum: DoubleArray,
) {
    val sizeBins: Int
        get() = bins.size

    val durationMs: Long
        get() = bins.size * 100L

    fun windowSum(startBin: Int, len: Int): Double =
        prefixSum[startBin + len] - prefixSum[startBin]

    fun windowSqSum(startBin: Int, len: Int): Double =
        prefixSqSum[startBin + len] - prefixSqSum[startBin]

    companion object {
        private val PURE_MUSIC_RE = Regex("""^[♪♫♬〜～\s]+$""")
        private val BRACKETED_SFX_RE = Regex("""^[\[\]［］【】()（）].*[\[\]［］【】()（）]$""")
        private val MUSIC_EDGE_RE = Regex("""^[♪♫♬].*[♪♫♬]$""")

        fun isNonSpeechCue(text: String): Boolean {
            val t = text.trim()
            if (t.isEmpty()) return true
            if (PURE_MUSIC_RE.matches(t) || MUSIC_EDGE_RE.matches(t)) return true
            if ((t.startsWith("[") && t.endsWith("]")) || (t.startsWith("［") && t.endsWith("］"))) {
                return true
            }
            if (BRACKETED_SFX_RE.matches(t) && t.length <= 16 &&
                Regex("""(?:音|音楽|拍手|歓声|笑|息|SE|SFX|BGM|sigh|laugh|music|applause)""", RegexOption.IGNORE_CASE).containsMatchIn(t)
            ) {
                return true
            }
            return false
        }

        fun fromCues(cues: List<RawTimedCue>): SubtitleTimelineGrid {
            if (cues.isEmpty()) {
                return SubtitleTimelineGrid(FloatArray(0), DoubleArray(1), DoubleArray(1))
            }
            val maxEndMs = cues.maxOf { it.endMs }.coerceAtLeast(1_000L)
            val totalBins = ((maxEndMs / 100L) + 120L).toInt().coerceIn(16, 72_000) // up to 2 hours
            val grid = FloatArray(totalBins)

            for (cue in cues) {
                if (cue.endMs <= cue.startMs) continue
                if (isNonSpeechCue(cue.text)) continue

                val startBin = (cue.startMs / 100L).toInt().coerceIn(0, totalBins - 1)
                val endBin = ((cue.endMs + 99L) / 100L).toInt().coerceIn(startBin + 1, totalBins)

                for (b in startBin until endBin) {
                    if (grid[b] < 1.0f) grid[b] = 1.0f
                }

                // Soft ±0.2s (2 bins) boundary ramps
                if (startBin - 1 >= 0) grid[startBin - 1] = maxOf(grid[startBin - 1], 0.55f)
                if (startBin - 2 >= 0) grid[startBin - 2] = maxOf(grid[startBin - 2], 0.25f)
                if (endBin < totalBins) grid[endBin] = maxOf(grid[endBin], 0.55f)
                if (endBin + 1 < totalBins) grid[endBin + 1] = maxOf(grid[endBin + 1], 0.25f)
            }

            val pSum = DoubleArray(totalBins + 1)
            val pSq = DoubleArray(totalBins + 1)
            for (i in 0 until totalBins) {
                val v = grid[i].toDouble()
                pSum[i + 1] = pSum[i] + v
                pSq[i + 1] = pSq[i] + v * v
            }
            return SubtitleTimelineGrid(grid, pSum, pSq)
        }
    }
}

data class GlobalNccMatch(
    val bestStartBin: Int,
    val endPlaybackMs: Long,
    val pearsonR: Float,
    val runnerUpR: Float,
    val margin: Float,
    val windowSeconds: Float,
)

data class LocalNccMatch(
    val bestEndPlaybackMs: Long,
    val errorMs: Long,
    val pearsonR: Float,
    val expectedPositionR: Float,
    val vadMean: Float,
)

/**
 * Cross-language Speech-Rhythm Normalized Cross-Correlation (Pearson `r`) engine:
 * - Global search (`SEARCHING`): Coarse step-2 + step-1 refinement with runner-up margin >= 8 s away.
 * - Local drift tracking (`LOCKED`): ±6 s fine scan for 0.35x exponential drift smoothing and seek detection.
 */
object SpeechRhythmCorrelator {
    const val MIN_SEARCH_BINS = 120 // 12.0 s
    const val MAX_SEARCH_BINS = 450 // 45.0 s
    const val RUNNER_UP_EXCLUSION_BINS = 80 // 8.0 s

    private data class CenteredQuery(
        val centered: FloatArray,
        val norm: Double,
        val mean: Float,
    )

    private fun prepareQuery(vadWindow: FloatArray): CenteredQuery? {
        val n = vadWindow.size
        if (n < 20) return null
        var sum = 0.0
        for (v in vadWindow) sum += v
        val mean = sum / n
        // Require minimal speech activity variation so flat silence/noise never produces spurious r
        if (mean < 0.05) return null

        val centered = FloatArray(n)
        var sq = 0.0
        for (i in 0 until n) {
            val d = vadWindow[i] - mean
            centered[i] = d.toFloat()
            sq += d * d
        }
        val norm = sqrt(sq)
        if (norm < 1e-3) return null
        return CenteredQuery(centered, norm, mean.toFloat())
    }

    private fun pearsonAt(
        grid: SubtitleTimelineGrid,
        startBin: Int,
        query: CenteredQuery,
    ): Float {
        val len = query.centered.size
        if (startBin < 0 || startBin + len > grid.sizeBins) return -1f

        val sumY = grid.windowSum(startBin, len)
        val sqY = grid.windowSqSum(startBin, len)
        val varYTimesN = sqY - (sumY * sumY) / len
        if (varYTimesN <= 1e-5) return 0f

        val refBins = grid.bins
        val q = query.centered
        // Note: sum((q_i) * (y_i - meanY)) == sum(q_i * y_i) because sum(q_i) == 0!
        var dot = 0.0
        for (i in 0 until len) {
            dot += q[i] * refBins[startBin + i]
        }
        val denom = query.norm * sqrt(varYTimesN)
        if (denom <= 1e-6) return 0f
        return (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun globalSearch(
        grid: SubtitleTimelineGrid,
        vadWindow: FloatArray,
    ): GlobalNccMatch? {
        val len = vadWindow.size
        if (len < MIN_SEARCH_BINS || grid.sizeBins <= len) return null
        val query = prepareQuery(vadWindow) ?: return null
        val maxStart = grid.sizeBins - len

        val coarseCount = (maxStart / 2) + 1
        val coarseBins = IntArray(coarseCount)
        val coarseScores = FloatArray(coarseCount)
        var bestCoarseIdx = 0
        var idx = 0
        var s = 0
        while (s <= maxStart) {
            val r = pearsonAt(grid, s, query)
            coarseBins[idx] = s
            coarseScores[idx] = r
            if (r > coarseScores[bestCoarseIdx]) {
                bestCoarseIdx = idx
            }
            idx++
            s += 2
        }

        // Refine ±3 bins at step 1 around the primary coarse peak
        val primaryCenter = coarseBins[bestCoarseIdx]
        var bestBin = primaryCenter
        var bestR = coarseScores[bestCoarseIdx]
        for (cand in (primaryCenter - 3).coerceAtLeast(0)..(primaryCenter + 3).coerceAtMost(maxStart)) {
            val r = pearsonAt(grid, cand, query)
            if (r > bestR) {
                bestR = r
                bestBin = cand
            }
        }

        // Find best runner-up at least 8.0 s (80 bins) away from bestBin
        var bestRunnerCoarseIdx = -1
        var runnerCoarseR = -1f
        for (i in 0 until idx) {
            val bin = coarseBins[i]
            if (abs(bin - bestBin) >= RUNNER_UP_EXCLUSION_BINS && coarseScores[i] > runnerCoarseR) {
                runnerCoarseR = coarseScores[i]
                bestRunnerCoarseIdx = i
            }
        }

        var runnerUpR = 0f
        if (bestRunnerCoarseIdx >= 0) {
            val rc = coarseBins[bestRunnerCoarseIdx]
            runnerUpR = runnerCoarseR
            for (cand in (rc - 2).coerceAtLeast(0)..(rc + 2).coerceAtMost(maxStart)) {
                if (abs(cand - bestBin) >= RUNNER_UP_EXCLUSION_BINS) {
                    val r = pearsonAt(grid, cand, query)
                    if (r > runnerUpR) runnerUpR = r
                }
            }
            runnerUpR = runnerUpR.coerceAtLeast(0f)
        }

        return GlobalNccMatch(
            bestStartBin = bestBin,
            endPlaybackMs = (bestBin + len) * 100L,
            pearsonR = bestR,
            runnerUpR = runnerUpR,
            margin = (bestR - runnerUpR).coerceAtLeast(0f),
            windowSeconds = len / 10.0f,
        )
    }

    fun meetsGlobalLockThreshold(match: GlobalNccMatch): Boolean {
        val sec = match.windowSeconds
        return when {
            sec < 12.0f -> false
            sec < 22.0f -> match.pearsonR >= 0.48f && match.margin >= 0.08f
            sec < 35.0f -> match.pearsonR >= 0.42f && match.margin >= 0.065f
            else -> match.pearsonR >= 0.37f && match.margin >= 0.055f
        }
    }

    fun localSearch(
        grid: SubtitleTimelineGrid,
        vadWindow: FloatArray,
        expectedEndPlaybackMs: Long,
        radiusMs: Long = 6_000L,
    ): LocalNccMatch? {
        val len = vadWindow.size
        if (len < 80 || grid.sizeBins <= len) return null

        var sum = 0.0
        for (v in vadWindow) sum += v
        val vadMean = (sum / len).toFloat()

        val query = prepareQuery(vadWindow)
            ?: return LocalNccMatch(
                bestEndPlaybackMs = expectedEndPlaybackMs,
                errorMs = 0L,
                pearsonR = 0f,
                expectedPositionR = 0f,
                vadMean = vadMean,
            )

        val maxStart = grid.sizeBins - len
        val expectedEndBin = (expectedEndPlaybackMs / 100L).toInt()
        val expectedStartBin = (expectedEndBin - len).coerceIn(0, maxStart)
        val radiusBins = (radiusMs / 100L).toInt().coerceAtLeast(10)

        val scanLow = (expectedStartBin - radiusBins).coerceAtLeast(0)
        val scanHigh = (expectedStartBin + radiusBins).coerceAtMost(maxStart)

        val expectedR = pearsonAt(grid, expectedStartBin, query)
        var bestBin = expectedStartBin
        var bestR = expectedR

        for (bin in scanLow..scanHigh) {
            val r = pearsonAt(grid, bin, query)
            if (r > bestR) {
                bestR = r
                bestBin = bin
            }
        }

        val bestEndMs = (bestBin + len) * 100L
        return LocalNccMatch(
            bestEndPlaybackMs = bestEndMs,
            errorMs = bestEndMs - expectedEndPlaybackMs,
            pearsonR = bestR,
            expectedPositionR = expectedR,
            vadMean = vadMean,
        )
    }
}
