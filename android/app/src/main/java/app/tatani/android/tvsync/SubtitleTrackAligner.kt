package app.tatani.android.tvsync

import app.tatani.android.watch.RawTimedCue
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Aligns a secondary translation subtitle track (e.g. auto-fetched English Netflix/Crunchyroll `.srt`)
 * into the primary Japanese subtitle track's timestamp coordinate space using piecewise 10 Hz
 * dialogue-envelope cross-correlation (Part A pre-eyecatch + Part B post-eyecatch) followed by
 * sub-second cue boundary snapping.
 */
object SubtitleTrackAligner {
    private const val MAX_SHIFT_BINS = 450 // ±45.0 seconds @ 10 Hz

    /**
     * Returns a timestamp-aligned copy of [secondaryCues] matched to [primaryCues].
     * If either track is too short or correlation confidence is low, returns [secondaryCues] unchanged.
     */
    fun alignSecondaryToPrimary(
        primaryCues: List<RawTimedCue>,
        secondaryCues: List<RawTimedCue>,
    ): List<RawTimedCue> {
        if (primaryCues.size < 12 || secondaryCues.size < 12) return secondaryCues

        val maxEndMs = maxOf(
            primaryCues.maxOf { it.endMs },
            secondaryCues.maxOf { it.endMs },
        ).coerceAtLeast(10_000L)
        val totalBins = ((maxEndMs / 100L) + 500L).toInt().coerceIn(200, 72_000)

        val pGrid = buildDialogueEnvelope10Hz(primaryCues, totalBins)
        val sGrid = buildDialogueEnvelope10Hz(secondaryCues, totalBins)

        val splitMs = findMidEpisodeEyecatchSplitMs(primaryCues, maxEndMs)
        val splitBin = (splitMs / 100L).toInt().coerceIn(100, totalBins - 100)

        // Estimate offset (primaryMs - secondaryMs) independently for Part A and Part B
        val shiftPartAMs = estimateBestShiftMs(
            pGrid = pGrid,
            sGrid = sGrid,
            rangeStartBin = 0,
            rangeEndBin = splitBin,
        )
        val shiftPartBMs = estimateBestShiftMs(
            pGrid = pGrid,
            sGrid = sGrid,
            rangeStartBin = splitBin,
            rangeEndBin = totalBins,
        )

        // Fallback to whole-episode correlation if either half lacked enough dialogue
        val wholeShiftMs = if (shiftPartAMs == null || shiftPartBMs == null) {
            estimateBestShiftMs(pGrid, sGrid, 0, totalBins) ?: 0L
        } else {
            null
        }

        val effShiftA = shiftPartAMs ?: wholeShiftMs ?: 0L
        val effShiftB = shiftPartBMs ?: wholeShiftMs ?: effShiftA

        val out = ArrayList<RawTimedCue>(secondaryCues.size)
        for (sec in secondaryCues) {
            val midMs = (sec.startMs + sec.endMs) / 2L
            val shift = if (midMs < splitMs) effShiftA else effShiftB
            var alignedStart = (sec.startMs + shift).coerceAtLeast(0L)
            var alignedEnd = (sec.endMs + shift).coerceAtLeast(alignedStart + 300L)

            // Fine local snap: if a shifted translation cue sits within ±420 ms of a primary cue,
            // snap start/end gently so Dual subtitles appear & vanish in crisp visual unison.
            val nearPrimary = findNearestPrimaryCue(primaryCues, alignedStart, alignedEnd)
            if (nearPrimary != null) {
                if (abs(nearPrimary.startMs - alignedStart) <= 420L) {
                    alignedStart = nearPrimary.startMs
                }
                if (abs(nearPrimary.endMs - alignedEnd) <= 420L && alignedEnd > alignedStart + 250L) {
                    alignedEnd = maxOf(nearPrimary.endMs, alignedStart + 300L)
                }
            }

            out += RawTimedCue(
                startMs = alignedStart,
                endMs = alignedEnd.coerceAtLeast(alignedStart + 250L),
                text = sec.text,
            )
        }
        return out.sortedBy { it.startMs }
    }

    private fun buildDialogueEnvelope10Hz(cues: List<RawTimedCue>, totalBins: Int): FloatArray {
        val bins = FloatArray(totalBins)
        for (c in cues) {
            if (c.endMs <= c.startMs || SubtitleTimelineGrid.isNonSpeechCue(c.text)) continue
            val sb = (c.startMs / 100L).toInt().coerceIn(0, totalBins - 1)
            val eb = ((c.endMs + 99L) / 100L).toInt().coerceIn(sb + 1, totalBins)
            for (b in sb until eb) {
                bins[b] = 1.0f
            }
            if (sb - 1 >= 0) bins[sb - 1] = maxOf(bins[sb - 1], 0.45f)
            if (eb < totalBins) bins[eb] = maxOf(bins[eb], 0.45f)
        }
        return bins
    }

    /**
     * Locates the widest inter-dialogue gap between 35% and 68% of the episode (typical anime eyecatch).
     */
    private fun findMidEpisodeEyecatchSplitMs(cues: List<RawTimedCue>, maxEndMs: Long): Long {
        val lowBound = (maxEndMs * 35L) / 100L
        val highBound = (maxEndMs * 68L) / 100L
        var bestSplit = maxEndMs / 2L
        var largestGap = -1L

        for (i in 0 until cues.lastIndex) {
            val gapStart = cues[i].endMs
            val gapEnd = cues[i + 1].startMs
            val mid = (gapStart + gapEnd) / 2L
            if (mid in lowBound..highBound) {
                val gap = gapEnd - gapStart
                if (gap > largestGap) {
                    largestGap = gap
                    bestSplit = mid
                }
            }
        }
        return bestSplit
    }

    /**
     * Finds `shiftBins` (`primaryBin - secondaryBin`) maximizing Pearson `r` between `pGrid` and
     * `sGrid` over `[rangeStartBin, rangeEndBin)`. Returns `null` if insufficient dialogue energy,
     * or `0L` if zero-shift is already essentially optimal.
     */
    private fun estimateBestShiftMs(
        pGrid: FloatArray,
        sGrid: FloatArray,
        rangeStartBin: Int,
        rangeEndBin: Int,
    ): Long? {
        val span = rangeEndBin - rangeStartBin
        if (span < 300) return null // require >= 30s segment

        fun corrAtShift(shiftBins: Int): Float {
            // Compare pGrid[t] with sGrid[t - shiftBins] (so positive shift means primary occurs LATER than secondary)
            val tLow = maxOf(rangeStartBin, rangeStartBin + shiftBins).coerceAtLeast(0)
            val tHigh = minOf(rangeEndBin, rangeEndBin + shiftBins).coerceAtMost(minOf(pGrid.size, sGrid.size + shiftBins))
            var count = 0
            var sumP = 0.0
            var sumS = 0.0
            var sqP = 0.0
            var sqS = 0.0
            var dot = 0.0

            var t = tLow
            while (t < tHigh) {
                val sIdx = t - shiftBins
                if (sIdx in sGrid.indices) {
                    val pv = pGrid[t].toDouble()
                    val sv = sGrid[sIdx].toDouble()
                    sumP += pv
                    sumS += sv
                    sqP += pv * pv
                    sqS += sv * sv
                    dot += pv * sv
                    count++
                }
                t++
            }
            if (count < 200) return -1f
            val varP = sqP - (sumP * sumP) / count
            val varS = sqS - (sumS * sumS) / count
            if (varP <= 1.0 || varS <= 1.0) return -1f
            val cov = dot - (sumP * sumS) / count
            return (cov / sqrt(varP * varS)).toFloat()
        }

        val zeroR = corrAtShift(0)
        var bestShift = 0
        var bestR = zeroR

        // Coarse step-2 search across ±45s
        var sh = -MAX_SHIFT_BINS
        while (sh <= MAX_SHIFT_BINS) {
            val r = corrAtShift(sh)
            if (r > bestR) {
                bestR = r
                bestShift = sh
            }
            sh += 2
        }

        // Fine step-1 refinement around peak
        for (cand in (bestShift - 3)..(bestShift + 3)) {
            if (cand in -MAX_SHIFT_BINS..MAX_SHIFT_BINS) {
                val r = corrAtShift(cand)
                if (r > bestR) {
                    bestR = r
                    bestShift = cand
                }
            }
        }

        if (bestR < 0f) return null
        if (bestShift == 0) return 0L
        // Only apply a non-zero shift when correlation is clearly confident and meaningfully beats 0ms
        return if (bestR >= 0.24f && (bestR - zeroR.coerceAtLeast(0f)) >= 0.035f) {
            bestShift * 100L
        } else {
            0L
        }
    }

    private fun findNearestPrimaryCue(
        primaryCues: List<RawTimedCue>,
        startMs: Long,
        endMs: Long,
    ): RawTimedCue? {
        var low = 0
        var high = primaryCues.lastIndex
        var ans = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (primaryCues[mid].startMs <= startMs + 450L) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        if (ans < 0) return null
        var best: RawTimedCue? = null
        var bestDist = Long.MAX_VALUE
        for (i in (ans - 1).coerceAtLeast(0)..(ans + 1).coerceAtMost(primaryCues.lastIndex)) {
            val c = primaryCues[i]
            val dist = abs(c.startMs - startMs) + abs(c.endMs - endMs)
            if (dist < bestDist) {
                bestDist = dist
                best = c
            }
        }
        return best
    }
}
