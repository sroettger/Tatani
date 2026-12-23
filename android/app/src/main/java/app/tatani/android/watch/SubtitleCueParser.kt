package app.tatani.android.watch

import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.AlignedCueDto
import app.tatani.android.data.remote.CueTokenDto

data class RawTimedCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Pure Kotlin `.srt` / `.vtt` / `.ass` / `.ssa` timed cue parser and offline deck-word aligner.
 * Allows instant (<10 ms) offline subtitle file import on the tablet while matching the server's
 * timed cue structure 1:1.
 */
object SubtitleCueParser {
    private val SRT_VTT_TIME_RE = Regex(
        """^\s*(?:(\d{1,3}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})\s*-->\s*(?:(\d{1,3}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})"""
    )
    private val ASS_TIME_RE = Regex("""^\s*(\d{1,2}):(\d{2}):(\d{2})[.:](\d{1,3})\s*$""")
    private val ASS_VECTOR_RE = Regex("""\{[^}]*\\p[1-9]\d*[^}]*\}[\s\S]*?(?:\{[^}]*\\p0[^}]*\}|$)""", RegexOption.IGNORE_CASE)
    private val ASS_TAG_RE = Regex("""\{[^}]*\}""")
    private val ASS_BREAK_RE = Regex("""\\[Nn]|\\h""")
    private val RUBY_RT_RE = Regex("""<rt\b[^>]*>[\s\S]*?</rt>""", RegexOption.IGNORE_CASE)
    private val RUBY_RP_RE = Regex("""<rp\b[^>]*>[\s\S]*?</rp>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_RE = Regex("""<[^>]+>""")
    private val INLINE_FURIGANA_RE = Regex("""([\u3400-\u4DBF\u4E00-\u9FFF々]+)[（(][\u3040-\u309Fー]+[）)]""")
    private val LEADING_SPEAKER_RE = Regex("""^[（(][^）)]{1,12}[）)]\s+(?=\S)""")
    private val PURE_MUSIC_RE = Regex("""^[♪♫〜～\s]+$""")
    private val STAGE_SFX_RE = Regex("""^[（(\[［【]([^）)\]］】]{1,20})[）)\]］】]$""")
    private val SFX_SUFFIX_RE = Regex("""(?:音楽|拍手|音|息|声|笑)$""")
    private val NON_DIALOGUE_STYLE_RE = Regex(
        """^(?:romaji|karaoke|fx|op[-_\s]*romaji|ed[-_\s]*romaji|op[-_\s]*fx|ed[-_\s]*fx)$""",
        RegexOption.IGNORE_CASE,
    )
    private val NON_DIALOGUE_EFFECT_RE = Regex("""^(?:karaoke|fx|template|code)\b""", RegexOption.IGNORE_CASE)
    private val LATIN_WORD_RE = Regex("""[\p{L}][\p{L}'’-]*""")

    fun cleanSingleDialogueLine(rawLine: String): String {
        var line = rawLine
        line = ASS_VECTOR_RE.replace(line, "")
        line = ASS_TAG_RE.replace(line, "")
        line = ASS_BREAK_RE.replace(line, " ")
        line = RUBY_RT_RE.replace(line, "")
        line = RUBY_RP_RE.replace(line, "")
        line = HTML_TAG_RE.replace(line, "")
        line = decodeHtmlEntities(line)
            .replace(Regex("""[\u200B-\u200F\u202A-\u202E\u2060\u2066-\u2069\uFEFF]"""), "")
        line = INLINE_FURIGANA_RE.replace(line, "$1")
        line = line.replace(Regex("""[ \t]+"""), " ").trim()
        if (line.isEmpty()) return ""

        line = LEADING_SPEAKER_RE.replace(line, "").trim()
        if (line.isEmpty()) return ""
        if (PURE_MUSIC_RE.matches(line)) return ""

        val stage = STAGE_SFX_RE.matchEntire(line)
        if (stage != null && SFX_SUFFIX_RE.containsMatchIn(stage.groupValues[1].trim())) {
            return ""
        }
        return line
    }

    private fun decodeHtmlEntities(s: String): String =
        s.replace("&nbsp;", " ", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .replace("&apos;", "'", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&lrm;", "", ignoreCase = true)
            .replace("&rlm;", "", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)

    private fun parseFractionToMs(frac: String): Long {
        if (frac.isEmpty()) return 0L
        return when (frac.length) {
            1 -> frac.toLong() * 100L
            2 -> frac.toLong() * 10L
            else -> frac.take(3).toLong()
        }
    }

    private fun parseAssTimestampMs(raw: String): Long? {
        val m = ASS_TIME_RE.matchEntire(raw) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: return null
        val min = m.groupValues[2].toLongOrNull() ?: return null
        val sec = m.groupValues[3].toLongOrNull() ?: return null
        val ms = parseFractionToMs(m.groupValues[4])
        return ((h * 3600L + min * 60L + sec) * 1000L) + ms
    }

    private fun parseSrtVttTimingLine(line: String): Pair<Long, Long>? {
        val m = SRT_VTT_TIME_RE.find(line) ?: return null
        val sh = m.groupValues[1].ifEmpty { "0" }.toLongOrNull() ?: return null
        val sm = m.groupValues[2].toLongOrNull() ?: return null
        val ss = m.groupValues[3].toLongOrNull() ?: return null
        val sms = parseFractionToMs(m.groupValues[4])

        val eh = m.groupValues[5].ifEmpty { "0" }.toLongOrNull() ?: return null
        val em = m.groupValues[6].toLongOrNull() ?: return null
        val es = m.groupValues[7].toLongOrNull() ?: return null
        val ems = parseFractionToMs(m.groupValues[8])

        val startMs = ((sh * 3600L + sm * 60L + ss) * 1000L) + sms
        val endMs = ((eh * 3600L + em * 60L + es) * 1000L) + ems
        if (startMs < 0L || endMs < startMs) return null
        return startMs to (if (endMs == startMs) startMs + 400L else endMs)
    }

    fun parseTimedSubtitleCues(raw: String): List<RawTimedCue> {
        val text = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n')
        if (text.isBlank()) return emptyList()

        val extracted = ArrayList<RawTimedCue>(256)
        val isAss = text.lineSequence().any { line ->
            val t = line.trimStart()
            t.startsWith("[Script Info]", ignoreCase = true) || t.startsWith("Dialogue:", ignoreCase = true)
        }

        if (isAss) {
            var inEvents = false
            var totalFields = 10
            var startIdx = 1
            var endIdx = 2
            var styleIdx = 3
            var effectIdx = 8
            var textIdx = 9
            val hasEventsHeader = text.contains("[Events]", ignoreCase = true)

            for (line in text.split('\n')) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    inEvents = trimmed.equals("[Events]", ignoreCase = true)
                    continue
                }
                if ((inEvents || !hasEventsHeader) && trimmed.startsWith("Format:", ignoreCase = true)) {
                    val cols = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
                    if (cols.size >= 4 && "start" in cols && "end" in cols && "text" in cols) {
                        totalFields = cols.size
                        startIdx = cols.indexOf("start")
                        endIdx = cols.indexOf("end")
                        styleIdx = cols.indexOf("style")
                        effectIdx = cols.indexOf("effect")
                        textIdx = cols.indexOf("text")
                    }
                    continue
                }
                if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue

                val parts = trimmed.substringAfter(':').split(',')
                if (parts.size < totalFields || textIdx < 0) continue

                val style = parts.getOrNull(styleIdx)?.trim().orEmpty()
                val effect = parts.getOrNull(effectIdx)?.trim().orEmpty()
                if (style.isNotEmpty() && NON_DIALOGUE_STYLE_RE.matches(style)) continue
                if (effect.isNotEmpty() && NON_DIALOGUE_EFFECT_RE.containsMatchIn(effect)) continue

                val startMs = parseAssTimestampMs(parts[startIdx]) ?: continue
                val endMs = parseAssTimestampMs(parts[endIdx]) ?: continue
                if (endMs < startMs) continue

                val rawText = parts.subList(textIdx, parts.size).joinToString(",")
                val cleaned = cleanSingleDialogueLine(rawText)
                if (cleaned.isEmpty()) continue

                extracted += RawTimedCue(
                    startMs = startMs,
                    endMs = if (endMs == startMs) startMs + 400L else endMs,
                    text = cleaned,
                )
            }
        } else {
            val lines = text.split('\n')
            var i = 0
            while (i < lines.size) {
                val trimmed = lines[i].trim()
                if (trimmed.isEmpty()) {
                    i++
                    continue
                }
                if (trimmed.startsWith("WEBVTT", ignoreCase = true) ||
                    trimmed.startsWith("NOTE", ignoreCase = true) ||
                    trimmed.startsWith("STYLE", ignoreCase = true) ||
                    trimmed.startsWith("REGION", ignoreCase = true)
                ) {
                    i++
                    while (i < lines.size && lines[i].trim().isNotEmpty()) i++
                    continue
                }

                val timing = parseSrtVttTimingLine(trimmed)
                if (timing == null) {
                    i++
                    continue
                }

                i++
                val textParts = ArrayList<String>(2)
                while (i < lines.size && lines[i].trim().isNotEmpty()) {
                    val curTrim = lines[i].trim()
                    if (curTrim.all { it.isDigit() } &&
                        i + 1 < lines.size &&
                        parseSrtVttTimingLine(lines[i + 1]) != null
                    ) {
                        break
                    }
                    if (parseSrtVttTimingLine(lines[i]) != null) break
                    val cleanedLine = cleanSingleDialogueLine(lines[i])
                    if (cleanedLine.isNotEmpty()) {
                        textParts += cleanedLine
                    }
                    i++
                }

                val combined = textParts.joinToString(" ").trim()
                if (combined.isNotEmpty()) {
                    extracted += RawTimedCue(
                        startMs = timing.first,
                        endMs = timing.second,
                        text = combined,
                    )
                }
            }
        }

        if (extracted.isEmpty()) return emptyList()
        extracted.sortWith(compareBy<RawTimedCue> { it.startMs }.thenBy { it.endMs })

        val merged = ArrayList<RawTimedCue>(extracted.size)
        for (cue in extracted) {
            val prev = merged.lastOrNull()
            if (prev == null) {
                merged += cue
                continue
            }
            if (prev.text == cue.text && cue.startMs <= prev.endMs + 150L) {
                merged[merged.lastIndex] = prev.copy(endMs = maxOf(prev.endMs, cue.endMs))
                continue
            }
            if (cue.startMs - prev.startMs <= 200L &&
                cue.startMs < prev.endMs &&
                !prev.text.contains('\n') &&
                !prev.text.contains(cue.text)
            ) {
                merged[merged.lastIndex] = prev.copy(
                    endMs = maxOf(prev.endMs, cue.endMs),
                    text = "${prev.text}\n${cue.text}",
                )
                continue
            }
            merged += cue
        }
        return merged
    }

    private data class JpMatchPattern(
        val prefix: String,
        val word: String,
        val stemReading: String?,
        val isInflectableStem: Boolean,
    )

    /**
     * Aligns timed cues offline against the learner's local [deckCards], matching exact vocabulary
     * as well as conjugated Japanese verb/adjective kanji stems (`諦めなかった` -> `諦める`).
     */
    fun alignCuesAgainstDeck(
        cues: List<RawTimedCue>,
        deckCards: Collection<WordCardEntity>,
        lang: String,
        translationsByText: Map<String, String> = emptyMap(),
    ): List<AlignedCueDto> {
        if (cues.isEmpty()) return emptyList()
        if (lang != "ja") {
            return alignLatinCuesAgainstDeck(cues, deckCards, translationsByText)
        }

        val byFirstChar = HashMap<Char, MutableList<JpMatchPattern>>()
        for (card in deckCards) {
            val w = card.word.trim()
            if (w.isEmpty()) continue
            val first = w[0]
            val hasKanji = w.any { isKanji(it) }
            val exactReading = card.reading?.takeIf { it.isNotBlank() && it != w && hasKanji }
            byFirstChar.getOrPut(first) { mutableListOf() } += JpMatchPattern(
                prefix = w,
                word = w,
                stemReading = exactReading,
                isInflectableStem = false,
            )

            val lastKanjiIdx = w.indexOfLast { isKanji(it) }
            if (lastKanjiIdx >= 0 && lastKanjiIdx < w.lastIndex) {
                val okuriganaLen = w.length - (lastKanjiIdx + 1)
                val kanjiStem = w.substring(0, lastKanjiIdx + 1)
                val stemRead = card.reading?.takeIf { it.length > okuriganaLen }
                    ?.dropLast(okuriganaLen)
                byFirstChar.getOrPut(first) { mutableListOf() } += JpMatchPattern(
                    prefix = kanjiStem,
                    word = w,
                    stemReading = stemRead,
                    isInflectableStem = true,
                )
            }
        }

        for (patterns in byFirstChar.values) {
            patterns.sortWith(
                compareByDescending<JpMatchPattern> { it.prefix.length }
                    .thenBy { it.isInflectableStem }
            )
        }

        return cues.mapIndexed { idx, cue ->
            val text = cue.text
            val spans = ArrayList<CueTokenDto>(6)
            var pos = 0
            while (pos < text.length) {
                val candidates = byFirstChar[text[pos]]
                var matched: CueTokenDto? = null
                if (candidates != null) {
                    for (cand in candidates) {
                        if (!text.startsWith(cand.prefix, pos)) continue
                        if (!cand.isInflectableStem) {
                            matched = CueTokenDto(
                                o = pos,
                                l = cand.prefix.length,
                                w = cand.word,
                                r = cand.stemReading,
                            )
                            break
                        } else {
                            val afterStem = pos + cand.prefix.length
                            // Prevent a single-kanji verb stem (e.g. 守 from 守る) from matching inside
                            // a multi-kanji compound noun (e.g. 守護): an inflected stem must be followed
                            // by at least one hiragana conjugation character.
                            if (afterStem >= text.length || !isHiragana(text[afterStem])) continue
                            var end = afterStem
                            while (end < text.length &&
                                isHiragana(text[end]) &&
                                end - pos < cand.word.length + 2 &&
                                !isBoundaryParticleAt(text, end, afterStem)
                            ) {
                                end++
                            }
                            val tail = text.substring(afterStem, end)
                            val surfaceFurigana = cand.stemReading?.let { it + tail }
                            matched = CueTokenDto(
                                o = pos,
                                l = end - pos,
                                w = cand.word,
                                r = surfaceFurigana,
                            )
                            break
                        }
                    }
                }
                if (matched != null) {
                    spans += matched
                    pos += matched.l.coerceAtLeast(1)
                } else {
                    pos++
                }
            }

            AlignedCueDto(
                i = idx,
                s = cue.startMs,
                e = cue.endMs,
                t = text,
                en = translationsByText[text],
                k = spans,
            )
        }
    }

    private fun alignLatinCuesAgainstDeck(
        cues: List<RawTimedCue>,
        deckCards: Collection<WordCardEntity>,
        translationsByText: Map<String, String>,
    ): List<AlignedCueDto> {
        val byLower = HashMap<String, String>(deckCards.size * 2)
        for (card in deckCards) {
            val w = card.word.trim()
            if (w.isNotEmpty()) {
                byLower[w.lowercase()] = w
            }
        }
        return cues.mapIndexed { idx, cue ->
            val spans = ArrayList<CueTokenDto>(6)
            for (m in LATIN_WORD_RE.findAll(cue.text)) {
                val raw = m.value
                val leadTrim = raw.indexOfFirst { it != '\'' && it != '’' && it != '-' }
                if (leadTrim < 0) continue
                val clean = raw.trim('\'', '’', '-')
                val canonical = byLower[clean.lowercase()] ?: continue
                spans += CueTokenDto(
                    o = m.range.first + leadTrim,
                    l = clean.length,
                    w = canonical,
                )
            }
            AlignedCueDto(
                i = idx,
                s = cue.startMs,
                e = cue.endMs,
                t = cue.text,
                en = translationsByText[cue.text],
                k = spans,
            )
        }
    }

    private fun isBoundaryParticleAt(text: String, idx: Int, stemEnd: Int): Boolean {
        if (idx <= stemEnd) return false
        val ch = text[idx]
        // Stop okurigana absorption before unmistakable sentence/case particles following a conjugation tail
        return ch == 'を' || ch == 'は' || ch == 'が' || ch == 'へ' || ch == 'ね' || ch == 'よ' || ch == 'か'
    }

    private fun isKanji(ch: Char): Boolean =
        ch in '\u4E00'..'\u9FAF' || ch in '\u3400'..'\u4DBF' || ch == '々'

    private fun isHiragana(ch: Char): Boolean =
        ch in '\u3040'..'\u309F'
}
