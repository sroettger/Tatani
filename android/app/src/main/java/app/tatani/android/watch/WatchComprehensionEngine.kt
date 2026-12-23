package app.tatani.android.watch

import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.CueTokenDto
import app.tatani.android.domain.SrsEngine
import kotlin.math.ceil

enum class WordFamiliarity {
    MATURE,
    FRAGILE,
    UNKNOWN,
}

enum class LineDisplayMode {
    AUTO_HIDDEN,
    TARGETED_REVEAL,
    FORCED_REVEAL,
    ALWAYS_SHOW,
}

enum class LookaheadPhase {
    UPCOMING,
    SPEAKING,
}

data class CueWordToken(
    val startOffset: Int,
    val length: Int,
    val surface: String,
    val word: String,
    val furigana: String?,
    val shortGloss: String,
    val fullMeaning: String,
    val familiarity: WordFamiliarity,
    val card: WordCardEntity,
)

sealed interface AnnotatedCueSegment {
    data class PlainText(val text: String) : AnnotatedCueSegment
    data class WordSpan(
        val token: CueWordToken,
        val showInlineAnnotation: Boolean,
        val isLookaheadHighlight: Boolean,
    ) : AnnotatedCueSegment
}

data class RawCueWithTokens(
    val cueIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translationEn: String = "",
    val tokens: List<CueTokenDto> = emptyList(),
)

data class ScoredCue(
    val cueIndex: Int,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translationEn: String,
    val tokens: List<CueWordToken>,
    val unknownCount: Int,
    val fragileCount: Int,
    val matureCount: Int,
) {
    val hasBlockingWords: Boolean
        get() = unknownCount > 0 || fragileCount > 0
}

data class LookaheadAlert(
    val word: String,
    val reading: String?,
    val meaning: String,
    val cueIndex: Int,
    val cueStartMs: Long,
    val cueEndMs: Long,
    val secondsUntilSpoken: Int,
    val phase: LookaheadPhase,
    val card: WordCardEntity,
) {
    val eventKey: String
        get() = "$cueIndex:$word"
}

/**
 * Pure, allocation-light in-memory comprehension scorer, binary-search cue locator,
 * 5–7s "Just Learned" lookahead scanner, and smart line-level rewind calculator.
 */
object WatchComprehensionEngine {
    const val DEFAULT_MATURITY_DAYS = 14
    const val LOOKAHEAD_MIN_MS = 600L
    const val LOOKAHEAD_MAX_MS = 7_000L
    const val LOOKAHEAD_AFTERGLOW_MS = 3_500L
    const val LOOKAHEAD_RECENT_HOURS = 72L
    const val REPLAY_PREROLL_MS = 300L
    private const val NEW_CUE_GRACE_MS = 600L
    private const val RECENT_PREV_CUE_GAP_MS = 4_000L
    private const val WORD_REPEAT_COOLDOWN_MS = 45_000L

    fun classifyCardFamiliarity(
        card: WordCardEntity,
        userLevelRank: Int,
        maturityThresholdDays: Int,
    ): WordFamiliarity {
        val effectiveThreshold = if (maturityThresholdDays <= 0) DEFAULT_MATURITY_DAYS else maturityThresholdDays
        if (card.preference == "skip" || card.knownSource == "prior") {
            return WordFamiliarity.MATURE
        }
        val isBelowLevel = userLevelRank in 1..50 && SrsEngine.jlptRank(card.level) < userLevelRank
        if (SrsEngine.isUnlearnedCandidate(
                hasExistingState = card.hasServerState,
                state = card.state,
                preference = card.preference,
                knownSource = card.knownSource,
                srsDueAtEpochMs = card.srsDueAtEpochMs,
                isBelowUserLevel = isBelowLevel,
            )
        ) {
            return WordFamiliarity.UNKNOWN
        }
        if (!card.hasServerState && isBelowLevel) {
            return WordFamiliarity.MATURE
        }
        if (card.state == "learning") {
            return WordFamiliarity.FRAGILE
        }
        if (card.state == "known") {
            val idx = card.srsLevel.coerceIn(0, SrsEngine.SRS_INTERVALS_DAYS.lastIndex)
            val intervalDays = SrsEngine.SRS_INTERVALS_DAYS[idx]
            return if (intervalDays >= effectiveThreshold) {
                WordFamiliarity.MATURE
            } else {
                WordFamiliarity.FRAGILE
            }
        }
        return WordFamiliarity.FRAGILE
    }

    fun compactGloss(rawMeaning: String): String {
        if (rawMeaning.isBlank()) return ""
        val withoutParens = rawMeaning
            .replace(Regex("""\s*\([^)]*\)"""), "")
            .trim()
        val firstSense = withoutParens
            .split(';', '/', '；', '、')
            .firstOrNull { it.isNotBlank() }
            ?.split(',')
            ?.firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
            .ifEmpty { rawMeaning.trim() }

        val shortened = if (firstSense.length > 16 && firstSense.startsWith("to ", ignoreCase = true)) {
            firstSense.substring(3).trim()
        } else {
            firstSense
        }
        return if (shortened.length <= 22) shortened else shortened.take(20).trimEnd() + "…"
    }

    fun scoreTimeline(
        rawCues: List<RawCueWithTokens>,
        cardsByWord: Map<String, WordCardEntity>,
        userLevel: String?,
        maturityThresholdDays: Int,
        lang: String = "ja",
    ): List<ScoredCue> {
        if (rawCues.isEmpty()) return emptyList()
        val userRank = SrsEngine.jlptRank(userLevel)

        val needFallbackAlign = rawCues.all { it.tokens.isEmpty() } && cardsByWord.isNotEmpty()
        val effectiveRawCues = if (needFallbackAlign) {
            val aligned = SubtitleCueParser.alignCuesAgainstDeck(
                cues = rawCues.map { RawTimedCue(it.startMs, it.endMs, it.text) },
                deckCards = cardsByWord.values,
                lang = lang,
            )
            rawCues.mapIndexed { idx, rc ->
                rc.copy(tokens = aligned.getOrNull(idx)?.k.orEmpty())
            }
        } else {
            rawCues
        }

        return effectiveRawCues.map { rc ->
            val resolvedTokens = ArrayList<CueWordToken>(rc.tokens.size)
            var unknown = 0
            var fragile = 0
            var mature = 0
            var lastEnd = 0

            val sortedDtos = rc.tokens.sortedBy { it.o }
            for (dto in sortedDtos) {
                if (dto.l <= 0 || dto.o < lastEnd || dto.o + dto.l > rc.text.length) continue
                val card = cardsByWord[dto.w] ?: continue
                val surface = rc.text.substring(dto.o, dto.o + dto.l)
                val familiarity = classifyCardFamiliarity(card, userRank, maturityThresholdDays)
                when (familiarity) {
                    WordFamiliarity.UNKNOWN -> unknown++
                    WordFamiliarity.FRAGILE -> fragile++
                    WordFamiliarity.MATURE -> mature++
                }
                val furigana = (dto.r ?: card.reading)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it != surface }
                resolvedTokens += CueWordToken(
                    startOffset = dto.o,
                    length = dto.l,
                    surface = surface,
                    word = card.word,
                    furigana = furigana,
                    shortGloss = compactGloss(card.meaning),
                    fullMeaning = card.meaning,
                    familiarity = familiarity,
                    card = card,
                )
                lastEnd = dto.o + dto.l
            }

            ScoredCue(
                cueIndex = rc.cueIndex,
                startMs = rc.startMs,
                endMs = rc.endMs,
                text = rc.text,
                translationEn = rc.translationEn,
                tokens = resolvedTokens,
                unknownCount = unknown,
                fragileCount = fragile,
                matureCount = mature,
            )
        }
    }

    fun resolveDisplayMode(
        cue: ScoredCue,
        maturityThresholdDays: Int,
        isForceRevealed: Boolean,
        isPeekActive: Boolean,
    ): LineDisplayMode = when {
        isForceRevealed || isPeekActive -> LineDisplayMode.FORCED_REVEAL
        maturityThresholdDays <= 0 -> LineDisplayMode.ALWAYS_SHOW
        cue.hasBlockingWords -> LineDisplayMode.TARGETED_REVEAL
        else -> LineDisplayMode.AUTO_HIDDEN
    }

    fun buildAnnotatedSegments(
        cue: ScoredCue,
        displayMode: LineDisplayMode,
        lookaheadWord: String? = null,
    ): List<AnnotatedCueSegment> {
        if (cue.tokens.isEmpty()) {
            return listOf(AnnotatedCueSegment.PlainText(cue.text))
        }
        val out = ArrayList<AnnotatedCueSegment>(cue.tokens.size * 2 + 1)
        var cursor = 0
        for (tok in cue.tokens) {
            if (tok.startOffset > cursor) {
                out += AnnotatedCueSegment.PlainText(cue.text.substring(cursor, tok.startOffset))
            }
            val annotate = when (displayMode) {
                LineDisplayMode.AUTO_HIDDEN -> false
                LineDisplayMode.TARGETED_REVEAL,
                LineDisplayMode.ALWAYS_SHOW -> tok.familiarity != WordFamiliarity.MATURE
                LineDisplayMode.FORCED_REVEAL -> tok.familiarity != WordFamiliarity.MATURE
            }
            out += AnnotatedCueSegment.WordSpan(
                token = tok,
                showInlineAnnotation = annotate,
                isLookaheadHighlight = lookaheadWord != null && tok.word == lookaheadWord,
            )
            cursor = tok.startOffset + tok.length
        }
        if (cursor < cue.text.length) {
            out += AnnotatedCueSegment.PlainText(cue.text.substring(cursor))
        }
        return out
    }

    /**
     * Binary search for the cue active at [timeMs] (`startMs <= timeMs <= endMs`), or `-1` in a gap.
     */
    fun findActiveCueIndex(cues: List<ScoredCue>, timeMs: Long): Int {
        if (cues.isEmpty()) return -1
        val lastStarted = findLastCueStartingAtOrBefore(cues, timeMs)
        if (lastStarted < 0) return -1
        return if (timeMs <= cues[lastStarted].endMs) lastStarted else -1
    }

    /**
     * Stage-display cue finder with comfortable reading hold (`>= 2.4s + 55ms/char` minimum duration
     * and `+[extraHoldMs]` post-speech linger, clamped to `nextCue.startMs - 1L`) so short spoken words
     * stay readable and tappable on the Watch Companion stage without vanishing instantly.
     */
    fun findActiveDisplayCueIndex(
        cues: List<ScoredCue>,
        timeMs: Long,
        extraHoldMs: Long = 1_500L,
    ): Int {
        if (cues.isEmpty()) return -1
        val lastStarted = findLastCueStartingAtOrBefore(cues, timeMs)
        if (lastStarted < 0) return -1
        val cue = cues[lastStarted]
        val nextStart = cues.getOrNull(lastStarted + 1)?.startMs
        val effectiveEnd = app.tatani.android.tvsync.TvSyncEngine.computeEffectiveCueDisplayEndMs(
            startMs = cue.startMs,
            rawEndMs = cue.endMs,
            textLength = cue.text.length,
            nextCueStartMs = nextStart,
            extraHoldMs = extraHoldMs,
        )
        return if (timeMs <= effectiveEnd) lastStarted else -1
    }

    /**
     * Returns the currently active cue index, or if in a silent gap, the most recently spoken cue.
     */
    fun findMostRecentOrActiveCueIndex(cues: List<ScoredCue>, timeMs: Long): Int =
        findLastCueStartingAtOrBefore(cues, timeMs)

    private fun findLastCueStartingAtOrBefore(cues: List<ScoredCue>, timeMs: Long): Int {
        var low = 0
        var high = cues.lastIndex
        var ans = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMs <= timeMs) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }

    /**
     * Smart target selector for **`↺ Replay Line`** and **`⏮ Prev Line`**:
     * - If we are in a silent gap after a line, replays that line.
     * - If a brand-new line started `< 600ms` ago right after a recent previous line, replays the
     *   line that just finished so reaction-time latency never misses the intended line.
     */
    fun selectReplayTargetCueIndex(
        cues: List<ScoredCue>,
        timeMs: Long,
        stepBackCount: Int = 0,
    ): Int {
        if (cues.isEmpty()) return -1
        val idx = findLastCueStartingAtOrBefore(cues, timeMs)
        if (idx < 0) return 0

        val cur = cues[idx]
        val baseIdx = if (
            idx > 0 &&
            timeMs - cur.startMs in 0L until NEW_CUE_GRACE_MS &&
            timeMs - cues[idx - 1].endMs <= RECENT_PREV_CUE_GAP_MS
        ) {
            idx - 1
        } else {
            idx
        }
        return (baseIdx - stepBackCount.coerceAtLeast(0)).coerceIn(0, cues.lastIndex)
    }

    fun computeReplaySeekRawVideoMs(
        cueStartMs: Long,
        subtitleOffsetMs: Long,
        preRollMs: Long = REPLAY_PREROLL_MS,
    ): Long = ((cueStartMs - preRollMs) - subtitleOffsetMs).coerceAtLeast(0L)

    fun isJustLearnedCandidate(
        card: WordCardEntity,
        nowEpochMs: Long,
        windowHours: Long = LOOKAHEAD_RECENT_HOURS,
    ): Boolean {
        if (card.preference == "skip" || card.knownSource != "learned") return false
        if (card.state == "learning") return true
        if (card.srsLevel > 2) return false
        val anchorMs = SrsEngine.parseTimestampMillis(card.markedKnownAtIso)
            ?: SrsEngine.parseTimestampMillis(card.lastReviewedAtIso)
            ?: return false
        val elapsed = nowEpochMs - anchorMs
        return elapsed in 0L..(windowHours * 3_600_000L)
    }

    /**
     * Scans for "Just Learned" vocabulary either currently being spoken (including a 3.5s afterglow
     * for 1-tap `Caught` / `Missed` grading) or coming up within the next 5–7 seconds.
     */
    fun scanLookaheadAlert(
        cues: List<ScoredCue>,
        timeMs: Long,
        justLearnedWords: Set<String>,
        dismissedEventKeys: Set<String> = emptySet(),
    ): LookaheadAlert? {
        if (cues.isEmpty() || justLearnedWords.isEmpty()) return null

        val recentStartIdx = findLastCueStartingAtOrBefore(cues, timeMs + LOOKAHEAD_MAX_MS)
        if (recentStartIdx < 0) return null

        // Walk back slightly to find the first cue whose afterglow could still cover `timeMs`
        var scanFrom = recentStartIdx
        while (scanFrom > 0 && cues[scanFrom - 1].endMs + LOOKAHEAD_AFTERGLOW_MS >= timeMs - WORD_REPEAT_COOLDOWN_MS) {
            scanFrom--
        }

        val lastSpokenAtByWord = HashMap<String, Long>()

        // Pass 1: Prioritize any "Just Learned" word currently being spoken or in its 3.5s afterglow
        for (i in scanFrom..recentStartIdx) {
            val cue = cues[i]
            for (tok in cue.tokens) {
                if (tok.word !in justLearnedWords) continue
                val key = "${cue.cueIndex}:${tok.word}"
                val prevSpoken = lastSpokenAtByWord[tok.word]
                val onCooldown = prevSpoken != null && (cue.startMs - prevSpoken) in 1L until WORD_REPEAT_COOLDOWN_MS
                if (!onCooldown) {
                    lastSpokenAtByWord[tok.word] = cue.startMs
                }

                if (timeMs in cue.startMs..(cue.endMs + LOOKAHEAD_AFTERGLOW_MS) &&
                    key !in dismissedEventKeys &&
                    !onCooldown
                ) {
                    return LookaheadAlert(
                        word = tok.word,
                        reading = tok.card.reading,
                        meaning = tok.fullMeaning,
                        cueIndex = cue.cueIndex,
                        cueStartMs = cue.startMs,
                        cueEndMs = cue.endMs,
                        secondsUntilSpoken = 0,
                        phase = LookaheadPhase.SPEAKING,
                        card = tok.card,
                    )
                }
            }
        }

        // Pass 2: Look 0.6s .. 7.0s ahead of `timeMs` for the next upcoming "Just Learned" word
        for (i in scanFrom..recentStartIdx) {
            val cue = cues[i]
            val deltaMs = cue.startMs - timeMs
            if (deltaMs < LOOKAHEAD_MIN_MS) continue
            if (deltaMs > LOOKAHEAD_MAX_MS) break

            for (tok in cue.tokens) {
                if (tok.word !in justLearnedWords) continue
                val key = "${cue.cueIndex}:${tok.word}"
                if (key in dismissedEventKeys) continue
                val prevSpoken = lastSpokenAtByWord[tok.word]
                if (prevSpoken != null && prevSpoken < cue.startMs &&
                    (cue.startMs - prevSpoken) < WORD_REPEAT_COOLDOWN_MS
                ) {
                    continue
                }
                val secs = ceil(deltaMs / 1000.0).toInt().coerceAtLeast(1)
                return LookaheadAlert(
                    word = tok.word,
                    reading = tok.card.reading,
                    meaning = tok.fullMeaning,
                    cueIndex = cue.cueIndex,
                    cueStartMs = cue.startMs,
                    cueEndMs = cue.endMs,
                    secondsUntilSpoken = secs,
                    phase = LookaheadPhase.UPCOMING,
                    card = tok.card,
                )
            }
        }

        return null
    }
}
