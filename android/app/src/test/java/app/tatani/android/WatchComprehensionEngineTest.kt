package app.tatani.android

import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.CueTokenDto
import app.tatani.android.data.remote.SessionStore
import app.tatani.android.data.remote.SupabaseClient
import app.tatani.android.watch.AnnotatedCueSegment
import app.tatani.android.watch.LineDisplayMode
import app.tatani.android.watch.LookaheadPhase
import app.tatani.android.watch.RawCueWithTokens
import app.tatani.android.watch.SubtitleCueParser
import app.tatani.android.watch.WatchComprehensionEngine
import app.tatani.android.watch.WordFamiliarity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class WatchComprehensionEngineTest {

    private fun card(
        word: String,
        reading: String? = null,
        meaning: String = "meaning",
        level: String? = "N3",
        hasServerState: Boolean = true,
        state: String = "unknown",
        knownSource: String? = null,
        srsLevel: Int = 0,
        srsDueAtEpochMs: Long? = null,
        markedKnownAtIso: String? = null,
    ) = WordCardEntity(
        word = word,
        learningLanguage = "ja",
        reading = reading,
        meaning = meaning,
        level = level,
        hasServerState = hasServerState,
        state = state,
        knownSource = knownSource,
        srsLevel = srsLevel,
        srsDueAtEpochMs = srsDueAtEpochMs,
        markedKnownAtIso = markedKnownAtIso,
    )

    @Test
    fun `SubtitleCueParser parses SRT and ASS offline and aligns conjugated Japanese verbs without false compound hits`() {
        val srt = """
            1
            00:01:00,200 --> 00:01:03,400
            <ruby>約束<rt>やくそく</rt></ruby>を守ったのに、まだ諦めないのか？

            2
            00:01:05,000 --> 00:01:07,500
            守護神の覚悟を見ろ
        """.trimIndent()

        val rawCues = SubtitleCueParser.parseTimedSubtitleCues(srt)
        assertEquals(2, rawCues.size)
        assertEquals(60_200L, rawCues[0].startMs)
        assertEquals(63_400L, rawCues[0].endMs)
        assertEquals("約束を守ったのに、まだ諦めないのか？", rawCues[0].text)

        val deck = listOf(
            card("約束", reading = "やくそく", meaning = "promise"),
            card("守る", reading = "まもる", meaning = "to protect; to keep"),
            card("諦める", reading = "あきらめる", meaning = "to give up; to abandon"),
            card("覚悟", reading = "かくご", meaning = "resignation; resolve"),
        )

        val aligned = SubtitleCueParser.alignCuesAgainstDeck(rawCues, deck, lang = "ja")
        val line1Words = aligned[0].k.map { it.w to aligned[0].t.substring(it.o, it.o + it.l) }
        assertTrue(line1Words.any { it.first == "約束" && it.second == "約束" })
        assertTrue(line1Words.any { it.first == "守る" && it.second.startsWith("守っ") })
        assertTrue(line1Words.any { it.first == "諦める" && it.second.startsWith("諦め") })

        // Line 2 has 守護神 — single-kanji stem 守 from 守る must NOT falsely match inside 守護!
        val line2Words = aligned[1].k.map { it.w }
        assertFalse("守る stem must not match inside kanji compound 守護神", "守る" in line2Words)
        assertTrue("覚悟" in line2Words)
    }

    @Test
    fun `Comprehension gating auto-hides all-mature lines and annotates ONLY unknown or fragile words on revealed lines`() {
        val now = 1_735_000_000_000L
        val cards = mapOf(
            // Mature (30d = srsLevel 4)
            "約束" to card(
                word = "約束",
                reading = "やくそく",
                meaning = "promise",
                state = "known",
                knownSource = "learned",
                srsLevel = 4, // 30d >= 14d
                srsDueAtEpochMs = now + 30L * 86_400_000L,
            ),
            // Prior known -> Mature
            "守る" to card(
                word = "守る",
                reading = "まもる",
                meaning = "to keep",
                state = "known",
                knownSource = "prior",
            ),
            // Fragile (3d = srsLevel 1 < 14d threshold)
            "覚悟" to card(
                word = "覚悟",
                reading = "かくご",
                meaning = "resignation; resolve (mental)",
                state = "known",
                knownSource = "learned",
                srsLevel = 1, // 3d < 14d
                srsDueAtEpochMs = now + 3L * 86_400_000L,
            ),
            // Unknown
            "諦める" to card(
                word = "諦める",
                reading = "あきらめる",
                meaning = "to give up; abandon",
                hasServerState = false,
                state = "unknown",
            ),
        )

        val timeline = WatchComprehensionEngine.scoreTimeline(
            rawCues = listOf(
                RawCueWithTokens(
                    cueIndex = 0,
                    startMs = 1_000L,
                    endMs = 3_000L,
                    text = "約束を守った",
                    tokens = listOf(
                        CueTokenDto(o = 0, l = 2, w = "約束", r = "やくそく"),
                        CueTokenDto(o = 3, l = 2, w = "守る", r = "まもっ"),
                    ),
                ),
                RawCueWithTokens(
                    cueIndex = 1,
                    startMs = 4_000L,
                    endMs = 7_000L,
                    text = "約束の覚悟は諦めない",
                    tokens = listOf(
                        CueTokenDto(o = 0, l = 2, w = "約束", r = "やくそく"),
                        CueTokenDto(o = 3, l = 2, w = "覚悟", r = "かくご"),
                        CueTokenDto(o = 6, l = 3, w = "諦める", r = "あきらめ"),
                    ),
                ),
            ),
            cardsByWord = cards,
            userLevel = "N4",
            maturityThresholdDays = 14,
        )

        // Cue 0: all words >= 14d mature -> AUTO_HIDDEN unless force-revealed or peeked!
        assertFalse(timeline[0].hasBlockingWords)
        assertEquals(
            LineDisplayMode.AUTO_HIDDEN,
            WatchComprehensionEngine.resolveDisplayMode(timeline[0], 14, isForceRevealed = false, isPeekActive = false)
        )
        assertEquals(
            LineDisplayMode.FORCED_REVEAL,
            WatchComprehensionEngine.resolveDisplayMode(timeline[0], 14, isForceRevealed = true, isPeekActive = false)
        )

        // Cue 1: contains Fragile (覚悟, 3d) + Unknown (諦める) + Mature (約束, 30d) -> TARGETED_REVEAL
        assertTrue(timeline[1].hasBlockingWords)
        val mode1 = WatchComprehensionEngine.resolveDisplayMode(timeline[1], 14, isForceRevealed = false, isPeekActive = false)
        assertEquals(LineDisplayMode.TARGETED_REVEAL, mode1)

        val segments = WatchComprehensionEngine.buildAnnotatedSegments(timeline[1], mode1)
        val wordSpans = segments.filterIsInstance<AnnotatedCueSegment.WordSpan>()
        assertEquals(3, wordSpans.size)

        // Mature word 約束 has NO furigana/gloss annotation clutter
        assertEquals("約束", wordSpans[0].token.word)
        assertEquals(WordFamiliarity.MATURE, wordSpans[0].token.familiarity)
        assertFalse(wordSpans[0].showInlineAnnotation)

        // Fragile word 覚悟 IS annotated with furigana + compact gloss
        assertEquals("覚悟", wordSpans[1].token.word)
        assertEquals(WordFamiliarity.FRAGILE, wordSpans[1].token.familiarity)
        assertTrue(wordSpans[1].showInlineAnnotation)
        assertEquals("resignation", wordSpans[1].token.shortGloss)

        // Unknown word 諦める IS annotated
        assertEquals("諦める", wordSpans[2].token.word)
        assertEquals(WordFamiliarity.UNKNOWN, wordSpans[2].token.familiarity)
        assertTrue(wordSpans[2].showInlineAnnotation)
    }

    @Test
    fun `Just Learned lookahead glides in 5-7s before speech and transitions to SPEAKING with repeat cooldown`() {
        val nowMs = 1_735_000_000_000L
        val recentIso = Instant.ofEpochMilli(nowMs - 12L * 3_600_000L).toString() // graduated 12h ago
        val oldIso = Instant.ofEpochMilli(nowMs - 120L * 3_600_000L).toString() // graduated 5d ago

        val recentCard = card(
            word = "覚悟",
            reading = "かくご",
            meaning = "resolve",
            state = "known",
            knownSource = "learned",
            srsLevel = 0,
            srsDueAtEpochMs = nowMs + 86_400_000L,
            markedKnownAtIso = recentIso,
        )
        val consolidatingCard = card(
            word = "標的",
            reading = "ひょうてき",
            meaning = "target",
            state = "learning",
            knownSource = "learned",
            srsLevel = 0,
            srsDueAtEpochMs = nowMs + 4L * 3_600_000L,
        )
        val oldCard = card(
            word = "約束",
            reading = "やくそく",
            meaning = "promise",
            state = "known",
            knownSource = "learned",
            srsLevel = 3,
            srsDueAtEpochMs = nowMs + 14L * 86_400_000L,
            markedKnownAtIso = oldIso,
        )

        assertTrue(WatchComprehensionEngine.isJustLearnedCandidate(recentCard, nowMs))
        assertTrue(WatchComprehensionEngine.isJustLearnedCandidate(consolidatingCard, nowMs))
        assertFalse(WatchComprehensionEngine.isJustLearnedCandidate(oldCard, nowMs))

        val scored = WatchComprehensionEngine.scoreTimeline(
            rawCues = listOf(
                RawCueWithTokens(
                    cueIndex = 0,
                    startMs = 15_000L,
                    endMs = 17_500L,
                    text = "覚悟はいいか",
                    tokens = listOf(CueTokenDto(0, 2, "覚悟", "かくご")),
                ),
                RawCueWithTokens(
                    cueIndex = 1,
                    startMs = 24_000L,
                    endMs = 26_000L,
                    text = "覚悟しろ！",
                    tokens = listOf(CueTokenDto(0, 2, "覚悟", "かくご")),
                ),
            ),
            cardsByWord = mapOf("覚悟" to recentCard),
            userLevel = "N4",
            maturityThresholdDays = 14,
        )

        val justLearned = setOf("覚悟")

        // 10s before cue 0 (t = 5_000ms) -> too early, no banner
        assertNull(WatchComprehensionEngine.scanLookaheadAlert(scored, 5_000L, justLearned))

        // 5.2s before cue 0 (t = 9_800ms) -> UPCOMING ("Coming up in 6s")
        val upcoming = WatchComprehensionEngine.scanLookaheadAlert(scored, 9_800L, justLearned)
        assertNotNull(upcoming)
        assertEquals(LookaheadPhase.UPCOMING, upcoming!!.phase)
        assertEquals("覚悟", upcoming.word)
        assertEquals(6, upcoming.secondsUntilSpoken)

        // While spoken + afterglow (t = 18_500ms) -> SPEAKING (1-tap Caught / Missed ready)
        val speaking = WatchComprehensionEngine.scanLookaheadAlert(scored, 18_500L, justLearned)
        assertNotNull(speaking)
        assertEquals(LookaheadPhase.SPEAKING, speaking!!.phase)

        // Repeat shout 9s later at t = 24_000ms is suppressed by 45s cooldown so it doesn't spam
        val suppressedRepeat = WatchComprehensionEngine.scanLookaheadAlert(
            cues = scored,
            timeMs = 21_500L,
            justLearnedWords = justLearned,
            dismissedEventKeys = setOf("0:覚悟"),
        )
        assertNull(suppressedRepeat)
    }

    @Test
    fun `Smart line-level rewind targets just-finished line during gap or early next-cue grace and computes -300ms offset seek`() {
        val dummyCard = card("約束", "やくそく", "promise", state = "known", knownSource = "prior")
        val cues = WatchComprehensionEngine.scoreTimeline(
            rawCues = listOf(
                RawCueWithTokens(0, 10_000L, 12_500L, "最初のセリフ", tokens = listOf(CueTokenDto(0, 2, "約束"))),
                RawCueWithTokens(1, 13_000L, 16_000L, "次のセリフ", tokens = listOf(CueTokenDto(0, 2, "約束"))),
            ),
            cardsByWord = mapOf("約束" to dummyCard),
            userLevel = "N3",
            maturityThresholdDays = 14,
        )

        // In silent gap at 12_800ms -> replays cue 0
        assertEquals(0, WatchComprehensionEngine.selectReplayTargetCueIndex(cues, 12_800L))

        // 250ms into cue 1 (13_250ms) right after cue 0 ended -> grace period still targets cue 0!
        assertEquals(0, WatchComprehensionEngine.selectReplayTargetCueIndex(cues, 13_250L))

        // 1.5s into cue 1 (14_500ms) -> replays cue 1; stepBackCount = 1 targets cue 0
        assertEquals(1, WatchComprehensionEngine.selectReplayTargetCueIndex(cues, 14_500L, stepBackCount = 0))
        assertEquals(0, WatchComprehensionEngine.selectReplayTargetCueIndex(cues, 14_500L, stepBackCount = 1))

        // Seek target: cue 1 start (13_000ms) - 300ms preroll - (+500ms subtitleOffset) = 12_200ms raw video time
        assertEquals(
            12_200L,
            WatchComprehensionEngine.computeReplaySeekRawVideoMs(cueStartMs = 13_000L, subtitleOffsetMs = 500L),
        )
    }

    @Test
    fun `SupabaseClient extractSseDeltaContent parses OpenAI-compatible Gemini SSE chunks`() {
        val client = SupabaseClient(SessionStore.inMemory(), "https://example.supabase.co", "anon")
        val delta = client.extractSseDeltaContent(
            """{"choices":[{"index":0,"delta":{"content":"• Implied subject: Frieren"}}]}"""
        )
        assertEquals("• Implied subject: Frieren", delta)
        assertNull(client.extractSseDeltaContent("""{"choices":[{"delta":{}}]}"""))
    }
}
