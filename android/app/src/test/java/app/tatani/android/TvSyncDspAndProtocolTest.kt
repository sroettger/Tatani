package app.tatani.android

import app.tatani.android.domain.SrsEngine
import app.tatani.android.tvsync.GeminiAudioLockClient
import app.tatani.android.tvsync.SpeechRhythmCorrelator
import app.tatani.android.tvsync.SubtitleTimelineGrid
import app.tatani.android.tvsync.TvPcmRingBuffer
import app.tatani.android.tvsync.TvSyncEngine
import app.tatani.android.tvsync.TvSyncProtocols
import app.tatani.android.tvsync.TvVoiceActivityDetector
import app.tatani.android.tvsync.VadFrameOutput
import app.tatani.android.watch.RawTimedCue
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class TvSyncDspAndProtocolTest {

    @Test
    fun `TVAU packet parser and encoder roundtrip 16000 Hz and 14700 Hz little-endian PCM packets`() {
        val pcm16k = ShortArray(320) { i -> ((i * 97) - 15_000).toShort() }
        val encoded16k = TvSyncProtocols.encodeTvauPacket(
            sequence = 0x89ABCDEF0L and 0xFFFFFFFFL,
            sampleRate = 16_000,
            samples = pcm16k,
        )
        assertEquals(12 + 320 * 2, encoded16k.size)

        val parsed16k = TvSyncProtocols.parseTvauPacket(encoded16k, encoded16k.size)
        assertNotNull(parsed16k)
        assertEquals(0x9ABCDEF0L, parsed16k!!.sequence)
        assertEquals(16_000, parsed16k.sampleRate)
        assertEquals(320, parsed16k.sampleCount)
        assertArrayEquals(pcm16k, parsed16k.samples)

        // 44.1 kHz HDMI source -> 14700 Hz / 294 samples per 20 ms packet
        val pcm14k7 = ShortArray(294) { i -> (sin(i * 0.2) * 12_000).toInt().toShort() }
        val encoded14k7 = TvSyncProtocols.encodeTvauPacket(
            sequence = 42L,
            sampleRate = 14_700,
            samples = pcm14k7,
        )
        val parsed14k7 = TvSyncProtocols.parseTvauPacket(encoded14k7, encoded14k7.size)
        assertNotNull(parsed14k7)
        assertEquals(42L, parsed14k7!!.sequence)
        assertEquals(14_700, parsed14k7.sampleRate)
        assertEquals(294, parsed14k7.sampleCount)
        assertArrayEquals(pcm14k7, parsed14k7.samples)

        // Reject invalid magic header or truncated payload
        val corrupted = encoded16k.copyOf()
        corrupted[0] = 'X'.code.toByte()
        assertNull(TvSyncProtocols.parseTvauPacket(corrupted, corrupted.size))
        assertNull(TvSyncProtocols.parseTvauPacket(encoded16k, 100))
    }

    @Test
    fun `encodeMono16BitWav writes valid 44-byte RIFF WAVE header with cosine edge fade`() {
        val samples = ShortArray(1600) { 10_000 }
        val wav = TvSyncProtocols.encodeMono16BitWav(samples, sampleRate = 16_000, fadeEdgeMs = 15)
        assertEquals(44 + 1600 * 2, wav.size)

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { buf.get(it) }
        assertEquals("RIFF", String(riff, StandardCharsets.US_ASCII))
        assertEquals(36 + 1600 * 2, buf.int)
        val wave = ByteArray(4).also { buf.get(it) }
        assertEquals("WAVE", String(wave, StandardCharsets.US_ASCII))
        val fmt = ByteArray(4).also { buf.get(it) }
        assertEquals("fmt ", String(fmt, StandardCharsets.US_ASCII))
        assertEquals(16, buf.int) // fmt chunk size
        assertEquals(1, buf.short.toInt()) // PCM
        assertEquals(1, buf.short.toInt()) // Mono
        assertEquals(16_000, buf.int) // SampleRate
        assertEquals(32_000, buf.int) // ByteRate
        assertEquals(2, buf.short.toInt()) // BlockAlign
        assertEquals(16, buf.short.toInt()) // BitsPerSample
        val dataTag = ByteArray(4).also { buf.get(it) }
        assertEquals("data", String(dataTag, StandardCharsets.US_ASCII))
        assertEquals(1600 * 2, buf.int)

        // First sample faded to 0, center sample untouched at 10000, last sample faded near 0
        val firstSample = buf.getShort(44)
        val centerSample = buf.getShort(44 + 800 * 2)
        val lastSample = buf.getShort(44 + 1599 * 2)
        assertEquals(0, firstSample.toInt())
        assertEquals(10_000, centerSample.toInt())
        assertTrue(abs(lastSample.toInt()) < 500)
    }

    @Test
    fun `formatOverlayShowCommand clamps style parameters and truncates UTF-8 Kanji safely below 3750 bytes`() {
        val hugeKanjiLine = "覚悟を決めて前に進め！".repeat(250) // > 7,500 UTF-8 bytes
        val payload = TvSyncProtocols.formatOverlayShowCommand(
            sizePx = 140, // clamps to 96
            yOffset = -10, // clamps to 0
            bgAlpha = 999, // clamps to 235
            text = hugeKanjiLine,
        )
        assertTrue("Datagram must stay <= 3750 bytes", payload.size <= TvSyncProtocols.MAX_OVERLAY_DATAGRAM_BYTES)

        val decoded = String(payload, StandardCharsets.UTF_8)
        assertTrue(decoded.startsWith("SHOW 96 0 235\n"))
        assertFalse("Must never contain UTF-8 replacement char U+FFFD from split multi-byte Kanji", decoded.contains('\uFFFD'))
    }

    @Test
    fun `TvPcmRingBuffer wraps cleanly across 60s boundary and slices exact cue clips`() {
        val ring = TvPcmRingBuffer(maxSeconds = 4) // 4s = 64,000 samples @ 16 kHz for fast wraparound test
        val sr = 16_000

        // Feed 6 seconds in 1-second chunks labeled 1000, 2000, 3000, 4000, 5000, 6000
        for (sec in 1..6) {
            val chunk = ShortArray(sr) { (sec * 1000).toShort() }
            ring.append(chunk, sr)
        }
        assertEquals(4_000L, ring.availableDurationMs())

        // Recent 2 seconds should contain sec 5 (5000) followed by sec 6 (6000)
        val recent2s = ring.extractRecentSeconds(2.0)
        assertNotNull(recent2s)
        assertEquals(2 * sr, recent2s!!.first.size)
        assertEquals(5000, recent2s.first[100].toInt())
        assertEquals(6000, recent2s.first[sr + 100].toInt())

        // Suppose newestAudioPlaybackMs = 60_000 ms (60.0s), so buffer holds [56.0s .. 60.0s]:
        //56..57s -> 3000, 57..58s -> 4000, 58..59s -> 5000, 59..60s -> 6000.
        // Extract cue [57_000 .. 58_000] with 0ms padding -> should be all 4000!
        val cueSlice = ring.extractCueClip(
            newestAudioPlaybackMs = 60_000L,
            silentTailMsInBuffer = 0L,
            cueStartMs = 57_000L,
            cueEndMs = 58_000L,
            prePadMs = 0L,
            postPadMs = 0L,
        )
        assertNotNull(cueSlice)
        assertEquals(sr, cueSlice!!.first.size)
        assertTrue(cueSlice.first.all { it.toInt() == 4000 })
    }

    @Test
    fun `TvVoiceActivityDetector ignores quiet anime dramatic pauses and only auto-pauses on sustained post-HDCP digital zero`() {
        val vad = TvVoiceActivityDetector(historyCapacityBins = 600)
        val sr = 16_000
        val frames = ArrayList<VadFrameOutput>()

        // 1. Feed 1.0s of active syllabic speech-band signal (modulated 950 Hz + 1850 Hz formants)
        for (bin in 0 until 10) {
            val packet = ShortArray(sr / 10) { i ->
                val env = if ((bin % 2 == 0) || (i % 640 < 380)) 1.0 else 0.18
                val t = (bin * 1600 + i).toDouble() / sr
                val wave = 0.65 * sin(2.0 * PI * 950.0 * t) + 0.35 * sin(2.0 * PI * 1850.0 * t)
                (env * wave * 7500.0).toInt().toShort()
            }
            vad.acceptPcm(packet, sr) { frames += it }
        }
        assertEquals(10, frames.size)
        assertFalse(frames.last().isAutoPaused)
        assertTrue("Active speech-band modulation should yield high speech probability", frames.last().speechProbability > 0.45f)
        assertEquals(10, vad.activeBinCount())

        // 2. Feed 2.0s (20 bins) of quiet dramatic anime room-tone (RMS ~ 22, previously < 35 false-paused!)
        val quietDramaticPause = ShortArray(sr / 10) { i ->
            (sin(2.0 * PI * 420.0 * i / sr) * 31.0).toInt().toShort()
        }
        repeat(20) {
            vad.acceptPcm(quietDramaticPause, sr) { frames += it }
        }
        assertFalse("Quiet dramatic room-tone must NEVER false-pause or drift the clock", frames.last().isAutoPaused)
        assertEquals(30, vad.activeBinCount())

        // 3. Feed 1.6s (16 bins) of literal digital post-HDCP stream mute (rawRms == 0 < 4.5)
        val silentFrame = ShortArray(sr / 10) { 0 }
        repeat(16) {
            vad.acceptPcm(silentFrame, sr) { frames += it }
        }
        assertTrue("15+ digital-zero 100ms bins (1.5s) must trigger post-HDCP auto-pause", frames.last().isAutoPaused)
        val binsWhilePaused = vad.activeBinCount()

        // 4. Feed active audio -> auto-resumes immediately, and backfillSilentBins preserves phase
        val resumeFrame = ShortArray(sr / 10) { i ->
            (sin(2.0 * PI * 1100.0 * i / sr) * 4000.0).toInt().toShort()
        }
        vad.acceptPcm(resumeFrame, sr) { frames += it }
        assertFalse("Audio rawRms >= 16 must auto-resume immediately", frames.last().isAutoPaused)
        vad.backfillSilentBins(2)
        assertEquals(binsWhilePaused + 1 + 2, vad.activeBinCount())
    }

    @Test
    fun `SubtitleTimelineGrid and SpeechRhythmCorrelator lock accurately onto dialogue burst in 24-minute episode`() {
        // Build a synthetic 24-minute (1,440s) anime episode timeline with realistic non-periodic dialogue cadence
        val cues = ArrayList<RawTimedCue>()
        var cursorMs = 5_000L
        var idx = 0
        while (cursorMs < 1_420_000L) {
            val durMs = 900L + ((idx * 733L + (idx * idx * 191L)) % 3_100L)
            val gapMs = 400L + ((idx * 1_129L + (idx * 37L)) % 4_200L)
            cues += RawTimedCue(startMs = cursorMs, endMs = cursorMs + durMs, text = "セリフ番号$idx")
            cursorMs += durMs + gapMs
            idx++
        }
        // Add a non-speech music cue that SubtitleTimelineGrid must ignore
        cues += RawTimedCue(startMs = 2_000L, endMs = 4_500L, text = "♪ オープニングテーマ ♪")

        val grid = SubtitleTimelineGrid.fromCues(cues.sortedBy { it.startMs })
        assertEquals("Pure music cue must be filtered out of speech reference grid", 0.0f, grid.bins[30], 0.001f)

        // Simulate 24 seconds (240 bins) of live VAD ending at t = 618.4s (bin 6184)
        val trueEndBin = 6184
        val winLen = 240
        val startBin = trueEndBin - winLen
        val simulatedVad = FloatArray(winLen) { i ->
            val ref = grid.bins[startBin + i]
            // Add realistic imperfect VAD jitter / background music floor
            (ref * 0.78f + 0.08f + ((i % 5) * 0.015f)).coerceIn(0f, 1f)
        }

        val match = SpeechRhythmCorrelator.globalSearch(grid, simulatedVad)
        assertNotNull(match)
        assertTrue("Global NCC should exceed lock threshold (r=${match!!.pearsonR}, margin=${match.margin})", SpeechRhythmCorrelator.meetsGlobalLockThreshold(match))
        assertTrue(
            "Global lock timestamp (${match.endPlaybackMs}ms) must land within 200ms of true 618,400ms",
            abs(match.endPlaybackMs - (trueEndBin * 100L)) <= 200L,
        )

        // Local search when wall clock drifted by -700ms (expected = 617,700ms vs true = 618,400ms)
        val local = SpeechRhythmCorrelator.localSearch(
            grid = grid,
            vadWindow = simulatedVad,
            expectedEndPlaybackMs = 617_700L,
            radiusMs = 6_000L,
        )
        assertNotNull(local)
        assertTrue("Local drift error (${local!!.errorMs}ms) should identify +700ms correction", local.errorMs in 500L..900L)
    }

    @Test
    fun `GeminiAudioLockClient fetches live models, ranks modern Flash first, and recovers automatically from retired 404 model`() = runTest {
        var capturedBody = ""
        val calledUrls = ArrayList<String>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                calledUrls += url
                when {
                    req.method == "GET" && url.contains("/v1beta/models") -> {
                        val catalogJson = """
                            {
                              "models": [
                                {
                                  "name": "models/text-embedding-004",
                                  "displayName": "Text Embedding",
                                  "supportedGenerationMethods": ["embedContent"]
                                },
                                {
                                  "name": "models/gemini-2.5-flash",
                                  "displayName": "Gemini 2.5 Flash (Deprecated)",
                                  "supportedGenerationMethods": ["generateContent"]
                                },
                                {
                                  "name": "models/gemini-3.1-pro-preview",
                                  "displayName": "Gemini 3.1 Pro",
                                  "supportedGenerationMethods": ["generateContent"]
                                },
                                {
                                  "name": "models/gemini-3.5-flash",
                                  "displayName": "Gemini 3.5 Flash",
                                  "supportedGenerationMethods": ["generateContent"]
                                },
                                {
                                  "name": "models/gemini-3.8-flash",
                                  "displayName": "Gemini 3.8 Flash",
                                  "supportedGenerationMethods": ["generateContent"]
                                },
                                {
                                  "name": "models/gemini-3.5-flash-tts",
                                  "displayName": "Gemini TTS",
                                  "supportedGenerationMethods": ["generateContent"]
                                }
                              ]
                            }
                        """.trimIndent()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(catalogJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    url.contains("gemini-2.5-flash:generateContent") -> {
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("Not Found")
                            .body("""{"error":{"code":404,"message":"Model retired"}}""".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> {
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        capturedBody = buf.readUtf8()
                        val geminiReply = """
                            {
                              "candidates": [
                                {
                                  "content": {
                                    "parts": [
                                      {
                                        "text": "{\"cue_index\": 2, \"timestamp_at_clip_end_sec\": 84.6, \"confidence\": 0.93}"
                                      }
                                    ]
                                  }
                                }
                              ]
                            }
                        """.trimIndent()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(geminiReply.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
            }
            .build()

        val client = GeminiAudioLockClient(mockHttp)
        val discovered = client.fetchAvailableModels("test-gemini-key").getOrThrow()
        assertEquals(listOf("gemini-3.8-flash", "gemini-3.5-flash", "gemini-3.1-pro-preview"), discovered.map { it.id })

        val cues = listOf(
            RawTimedCue(10_000L, 13_000L, "Target translation line one"),
            RawTimedCue(40_000L, 44_000L, "Line two"),
            RawTimedCue(81_200L, 85_000L, "I won't back down now!"),
        )
        val wav = TvSyncProtocols.encodeMono16BitWav(ShortArray(1600), 16_000)

        var resolvedFallbackModel = ""
        val res = client.matchAudioClipToTimeline(
            apiKey = "test-gemini-key",
            modelId = "gemini-2.5-flash", // retired -> returns 404 -> auto-discovers gemini-3.8-flash!
            wavBytes = wav,
            cues = cues,
            clipDurationSec = 10.0,
            onResolvedModel = { resolvedFallbackModel = it },
        )
        assertTrue(res.isSuccess)
        val lock = res.getOrThrow()
        assertEquals("gemini-3.8-flash", resolvedFallbackModel)
        assertEquals(2, lock.cueIndex)
        assertEquals(84.6, lock.timestampAtClipEndSec, 0.001)
        assertEquals(0.93, lock.confidence, 0.001)
        assertTrue(capturedBody.contains("audio/wav"))
        assertTrue(capturedBody.contains("[2 | 81.2-85.0] I won't back down now!"))
        assertTrue(calledUrls.any { it.contains("gemini-3.8-flash:generateContent") })
    }

    @Test
    fun `computeEffectiveCueDisplayEndMs holds short subtitles comfortably and bridges small gaps without overlapping next cue`() {
        // 1. Short 0.6s exclamation ("待て！") followed by a 6s pause -> stays visible for >= 2.8s instead of flashing 0.6s
        val shortEnd = TvSyncEngine.computeEffectiveCueDisplayEndMs(
            startMs = 10_000L,
            rawEndMs = 10_600L,
            textLength = 3,
            nextCueStartMs = 17_000L,
            extraHoldMs = 2_200L,
        )
        assertEquals(12_800L, shortEnd)

        // 2. Back-to-back dialogue lines with a 350ms breath gap -> clamps cleanly to nextCueStartMs - 1 (no CLEAR blink!)
        val bridgedEnd = TvSyncEngine.computeEffectiveCueDisplayEndMs(
            startMs = 20_000L,
            rawEndMs = 21_500L,
            textLength = 14,
            nextCueStartMs = 21_850L,
            extraHoldMs = 2_200L,
        )
        assertEquals(21_849L, bridgedEnd)
    }

    @Test
    fun `pickContextualSentence prioritizes mined EpisodeContext carrying local TV audioClipPath`() {
        val plain = SrsEngine.EpisodeContext(
            jp = "普通の例文です。",
            en = "Plain example sentence.",
            animeTitle = "Frieren",
            episodeNumber = 1,
        )
        val minedWithAudio = SrsEngine.EpisodeContext(
            jp = "覚悟を決めたんだよ。",
            en = "I've made up my mind.",
            animeTitle = "Frieren",
            episodeNumber = 4,
            audioClipPath = "/data/user/0/com.tsuro.tatani/files/tv_clips/clip_123.wav",
        )
        val picked = SrsEngine.pickContextualSentence(listOf(plain, minedWithAudio), 0)
        assertEquals(minedWithAudio, picked)
    }

    @Test
    fun `SubtitleCueParser strips Netflix BiDi directional formatting characters from auto-fetched English SRT tracks`() {
        val netflixEnglishSrt = """
            1
            00:00:01,876 --> 00:00:05,422
            ${'\u202A'}ORIGINAL STORY BY${'\u202C'}
            ${'\u202A'}KANEHITO YAMADA / TSUKASA ABE${'\u202C'}
        """.trimIndent()

        val parsed = app.tatani.android.watch.SubtitleCueParser.parseTimedSubtitleCues(netflixEnglishSrt)
        assertEquals(1, parsed.size)
        assertFalse(parsed.first().text.contains('\u202A'))
        assertTrue(parsed.first().text.contains("ORIGINAL STORY BY"))
    }

    @Test
    fun `SubtitleTrackAligner piecewise-aligns English SRT with different intro and eyecatch commercial offsets onto Japanese timestamps`() {
        val jpCues = ArrayList<RawTimedCue>()
        val enCues = ArrayList<RawTimedCue>()

        // Part A (00:10 .. 11:30): English Netflix release runs +4,200ms later due to Netflix bumper + 180ms subber lead
        var tMs = 10_000L
        var idx = 0
        while (tMs < 690_000L) {
            val dur = 1_100L + ((idx * 617L + idx * idx * 83L) % 2_600L)
            val gap = 450L + ((idx * 941L + 29L) % 3_200L)
            jpCues += RawTimedCue(tMs, tMs + dur, "前半セリフ$idx")
            enCues += RawTimedCue(tMs + 4_200L - 180L, tMs + dur + 4_200L - 120L, "Part A line $idx")
            tMs += dur + gap
            idx++
        }

        // Mid-episode eyecatch / commercial break silent gap at ~11:35 (690s .. 708s)
        tMs = 708_000L

        // Part B (11:48 .. 23:30): Japanese TV rip had a longer commercial gap, so English is now only +1,600ms shifted!
        while (tMs < 1_410_000L) {
            val dur = 1_050L + ((idx * 571L + idx * idx * 107L) % 2_700L)
            val gap = 480L + ((idx * 887L + 53L) % 3_400L)
            jpCues += RawTimedCue(tMs, tMs + dur, "後半セリフ$idx")
            enCues += RawTimedCue(tMs + 1_600L + 150L, tMs + dur + 1_600L + 110L, "Part B line $idx")
            tMs += dur + gap
            idx++
        }

        val aligned = app.tatani.android.tvsync.SubtitleTrackAligner.alignSecondaryToPrimary(jpCues, enCues)
        assertEquals(enCues.size, aligned.size)

        val maxStartErrorMs = jpCues.indices.maxOf { i -> abs(aligned[i].startMs - jpCues[i].startMs) }
        assertTrue(
            "Piecewise cross-correlation + local boundary snap must align both Part A and Part B within 150ms (got ${maxStartErrorMs}ms)",
            maxStartErrorMs <= 150L,
        )
    }

    @Test
    fun `TvSyncEngine evaluatePeriodicGlobalVoiceResync snaps automatically when user skips intro or seeks ahead`() {
        val highConfidenceSkipMatch = app.tatani.android.tvsync.GlobalNccMatch(
            bestStartBin = 1170,
            endPlaybackMs = 142_000L, // User skipped 90s OP from 52s -> 142s
            pearsonR = 0.61f,
            runnerUpR = 0.34f,
            margin = 0.27f,
            windowSeconds = 25.0f,
        )
        val decision = TvSyncEngine.evaluatePeriodicGlobalVoiceResync(
            globalMatch = highConfidenceSkipMatch,
            currentPlaybackMs = 52_000L,
            expectedPositionR = 0.05f,
            prevCandidateEndMs = -1L,
            elapsedSincePrevCandidateMs = 0L,
        )
        assertEquals(TvSyncEngine.PeriodicResyncDecision.SNAP_NOW, decision)

        // When current playback is already within <= 6s (handled smoothly by 2s localSearch), global resync stays quiet
        val nearbyMatch = highConfidenceSkipMatch.copy(endPlaybackMs = 55_000L)
        val keepDecision = TvSyncEngine.evaluatePeriodicGlobalVoiceResync(
            globalMatch = nearbyMatch,
            currentPlaybackMs = 52_000L,
            expectedPositionR = 0.55f,
            prevCandidateEndMs = -1L,
            elapsedSincePrevCandidateMs = 0L,
        )
        assertEquals(TvSyncEngine.PeriodicResyncDecision.KEEP_CURRENT, keepDecision)
    }

    @Test
    fun `Smart EN TV overlay hides mature lines, shows pure English on unknown lines, and holds across short known replies without premature CLEAR`() {
        val primaryCues = listOf(
            // Cue 0: 04.0s .. 06.0s — all mature -> hidden on TV!
            app.tatani.android.watch.ScoredCue(
                cueIndex = 0,
                startMs = 4_000L,
                endMs = 6_000L,
                text = "そろそろ行こう。",
                translationEn = "",
                tokens = emptyList(),
                unknownCount = 0,
                fragileCount = 0,
                matureCount = 2,
            ),
            // Cue 1: 10.0s .. 11.4s — contains 1 unknown word (覚悟) -> shows pure English on TV!
            app.tatani.android.watch.ScoredCue(
                cueIndex = 1,
                startMs = 10_000L,
                endMs = 11_400L,
                text = "もう覚悟は決まっている。",
                translationEn = "",
                tokens = emptyList(),
                unknownCount = 1,
                fragileCount = 0,
                matureCount = 1,
            ),
            // Cue 2: 11.6s .. 12.1s — short known reply "うん" 200ms later! Must NOT clear Cue 1 early!
            app.tatani.android.watch.ScoredCue(
                cueIndex = 2,
                startMs = 11_600L,
                endMs = 12_100L,
                text = "うん。",
                translationEn = "",
                tokens = emptyList(),
                unknownCount = 0,
                fragileCount = 0,
                matureCount = 1,
            ),
            // Cue 3: 16.0s .. 18.0s — next unknown word line -> Cue 1 clamps right before 16.0s
            app.tatani.android.watch.ScoredCue(
                cueIndex = 3,
                startMs = 16_000L,
                endMs = 18_000L,
                text = "裏切りは許さない。",
                translationEn = "",
                tokens = emptyList(),
                unknownCount = 1,
                fragileCount = 0,
                matureCount = 1,
            ),
        )
        val alignedEnglish = listOf(
            RawTimedCue(4_000L, 6_000L, "Let's get going soon."),
            RawTimedCue(10_050L, 11_450L, "My mind is already made up."),
            RawTimedCue(11_600L, 12_100L, "Yeah."),
            RawTimedCue(16_000L, 18_000L, "I won't forgive betrayal."),
        )

        // 1. Known line at 5.0s -> TV stays completely blank for pure listening
        assertNull(
            TvSyncEngine.resolveTvOverlayText(
                mode = app.tatani.android.tvsync.TvOverlayTrackMode.PRIMARY_AUTO_HIDE,
                primaryCues = primaryCues,
                alignedSecondaryCues = alignedEnglish,
                displayMs = 5_000L,
                extraHoldMs = 3_000L,
            )
        )

        // 2. Unknown line at 10.5s -> TV shows ONLY clean English (not Japanese Kanji!)
        assertEquals(
            "My mind is already made up.",
            TvSyncEngine.resolveTvOverlayText(
                mode = app.tatani.android.tvsync.TvOverlayTrackMode.PRIMARY_AUTO_HIDE,
                primaryCues = primaryCues,
                alignedSecondaryCues = alignedEnglish,
                displayMs = 10_500L,
                extraHoldMs = 3_000L,
            )
        )

        // 3. At 12.0s & 14.0s (during/after the hidden known reply "うん" at 11.6s) -> STILL held comfortably on TV!
        assertEquals(
            "My mind is already made up.",
            TvSyncEngine.resolveTvOverlayText(
                mode = app.tatani.android.tvsync.TvOverlayTrackMode.PRIMARY_AUTO_HIDE,
                primaryCues = primaryCues,
                alignedSecondaryCues = alignedEnglish,
                displayMs = 12_000L,
                extraHoldMs = 3_000L,
            )
        )
        assertEquals(
            "My mind is already made up.",
            TvSyncEngine.resolveTvOverlayText(
                mode = app.tatani.android.tvsync.TvOverlayTrackMode.PRIMARY_AUTO_HIDE,
                primaryCues = primaryCues,
                alignedSecondaryCues = alignedEnglish,
                displayMs = 14_000L,
                extraHoldMs = 3_000L,
            )
        )

        // 4. At 16.2s -> transitions cleanly to the next unknown line's English translation
        assertEquals(
            "I won't forgive betrayal.",
            TvSyncEngine.resolveTvOverlayText(
                mode = app.tatani.android.tvsync.TvOverlayTrackMode.PRIMARY_AUTO_HIDE,
                primaryCues = primaryCues,
                alignedSecondaryCues = alignedEnglish,
                displayMs = 16_200L,
                extraHoldMs = 3_000L,
            )
        )
    }
}
