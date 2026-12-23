package app.tatani.android.tvsync

import android.content.Context
import android.os.SystemClock
import app.tatani.android.data.remote.SessionStore
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.ScoredCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

enum class TvSyncPhase {
    IDLE,
    SEARCHING,
    LOCKED,
    PAUSED,
    ERROR,
}

enum class TvOverlayTrackMode(val code: String, val shortLabel: String) {
    PRIMARY("PRIMARY", "TV: Japanese"),
    PRIMARY_AUTO_HIDE("PRIMARY_AUTO_HIDE", "TV: Auto-Hide JP"),
    TRANSLATION("TRANSLATION", "TV: Translation"),
    DUAL("DUAL", "TV: Dual (JP+Trans)"),
    OFF("OFF", "TV: Off (Phone Only)");

    companion object {
        fun fromCode(raw: String?): TvOverlayTrackMode =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) } ?: PRIMARY
    }
}

data class TvSyncUiState(
    val active: Boolean = false,
    val episodeId: String? = null,
    val animeId: String? = null,
    val episodeTitle: String = "",
    val phase: TvSyncPhase = TvSyncPhase.IDLE,
    val playbackTimeMs: Long = 0L,
    val userOffsetMs: Long = 0L,
    val activePrimaryCueIndex: Int = -1,
    val currentTvText: String? = null,
    val rawRms: Float = 0f,
    val speechProb: Float = 0f,
    val bufferedSpeechSec: Float = 0f,
    val pearsonR: Float = 0f,
    val margin: Float = 0f,
    val packetsReceived: Long = 0L,
    val overlayTrackMode: TvOverlayTrackMode = TvOverlayTrackMode.PRIMARY,
    val translationTrackLang: String = "en",
    val secondaryCueCount: Int = 0,
    val aiLockBusy: Boolean = false,
    val statusNote: String? = null,
    val errorMessage: String? = null,
) {
    val effectiveDisplayMs: Long
        get() = (playbackTimeMs + userOffsetMs).coerceAtLeast(0L)
}

/**
 * Foreground-service-backed real-time TV Audio-to-Subtitle Sync Engine:
 * - Streams 16 kHz / 14.7 kHz mono PCM from `<tv_ip>:8892` into a 60 s PCM ring buffer + 10 Hz VAD.
 * - Locks cross-language playback timestamp via prefix-sum global/local Pearson NCC + optional
 *   `gemini-2.5-flash` 10 s WAV instant lock.
 * - Drives `<tv_ip>:8895` X11 subtitle overlay at 20 Hz (`50 ms` tick, diff-only UDP sends) and
 *   exposes live state + 1-tap DVR flashcard WAV mining to Tatani's UI.
 */
class TvSyncEngine(
    context: Context,
    private val sessionStore: SessionStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val appContext = context.applicationContext
    private val audioClient = TvAudioUdpClient()
    private val overlayClient = TvOverlayUdpClient()
    private val geminiLockClient = GeminiAudioLockClient()
    val pcmRingBuffer = TvPcmRingBuffer(maxSeconds = 60)
    private val vad = TvVoiceActivityDetector(historyCapacityBins = 600)

    private val _state = MutableStateFlow(
        TvSyncUiState(
            overlayTrackMode = TvOverlayTrackMode.fromCode(sessionStore.tvOverlayTrackMode.value),
            translationTrackLang = sessionStore.tvTranslationLang.value,
        )
    )
    val state: StateFlow<TvSyncUiState> = _state.asStateFlow()

    private val engineLock = Any()
    private var primaryScoredCues: List<ScoredCue> = emptyList()
    private var primaryRawCues: List<RawTimedCue> = emptyList()
    private var secondaryRawCues: List<RawTimedCue> = emptyList()
    private var referenceGrid: SubtitleTimelineGrid = SubtitleTimelineGrid.fromCues(emptyList())

    private var lockedAnchorPlaybackMs: Long = 0L
    private var lockedAnchorElapsedMs: Long = 0L
    private var phaseBeforePause: TvSyncPhase = TvSyncPhase.SEARCHING
    private var pausedSinceElapsedMs: Long = 0L
    private var totalAccruedPlayingMs: Long = 0L
    private var lastPlayingTickElapsedMs: Long = 0L

    private var vadFramesSinceGlobalSearch = 0
    private var vadFramesSinceLocalDriftCheck = 0
    private var lowCorrelationSpeechStreak = 0
    private var autoAiAttemptedForCurrentSearch = false
    private var speechBinsInCurrentSearch = 0

    private var overlayLoopJob: Job? = null
    private var aiLockJob: Job? = null

    init {
        scope.launch {
            sessionStore.tvOverlayTrackMode.collect { code ->
                val mode = TvOverlayTrackMode.fromCode(code)
                _state.update { it.copy(overlayTrackMode = mode) }
            }
        }
        scope.launch {
            sessionStore.tvTranslationLang.collect { lang ->
                _state.update { it.copy(translationTrackLang = lang) }
            }
        }
    }

    fun startOrUpdateSession(
        episodeId: String,
        animeId: String?,
        episodeTitle: String,
        scoredCues: List<ScoredCue>,
        secondaryCues: List<RawTimedCue> = emptyList(),
        startForegroundService: Boolean = true,
    ) {
        val current = _state.value
        val sameEpisodeRunning = current.active && current.episodeId == episodeId
        if (sameEpisodeRunning) {
            updateLoadedCues(scoredCues, secondaryCues)
            return
        }

        stopSyncInternal(stopService = false)

        val scopeKey = animeId?.takeIf { it.isNotBlank() } ?: episodeId
        val savedOffset = sessionStore.getTvSyncOffsetMs(scopeKey)
        val tvIp = sessionStore.tvSyncIp.value

        val initialMode = TvOverlayTrackMode.fromCode(sessionStore.tvOverlayTrackMode.value)
        synchronized(engineLock) {
            primaryScoredCues = scoredCues
            primaryRawCues = scoredCues.map { RawTimedCue(it.startMs, it.endMs, it.text) }
            secondaryRawCues = secondaryCues
            referenceGrid = SubtitleTimelineGrid.fromCues(selectReferenceCuesLocked(initialMode))

            pcmRingBuffer.clear()
            vad.resetAll()
            lockedAnchorPlaybackMs = 0L
            lockedAnchorElapsedMs = SystemClock.elapsedRealtime()
            phaseBeforePause = TvSyncPhase.SEARCHING
            pausedSinceElapsedMs = 0L
            totalAccruedPlayingMs = 0L
            lastPlayingTickElapsedMs = SystemClock.elapsedRealtime()
            vadFramesSinceGlobalSearch = 0
            vadFramesSinceLocalDriftCheck = 0
            lowCorrelationSpeechStreak = 0
            autoAiAttemptedForCurrentSearch = false
            speechBinsInCurrentSearch = 0
        }

        _state.value = TvSyncUiState(
            active = true,
            episodeId = episodeId,
            animeId = animeId,
            episodeTitle = episodeTitle,
            phase = TvSyncPhase.SEARCHING,
            playbackTimeMs = 0L,
            userOffsetMs = savedOffset,
            overlayTrackMode = initialMode,
            translationTrackLang = sessionStore.tvTranslationLang.value,
            secondaryCueCount = secondaryCues.size,
            statusNote = "Listening to TV audio…",
        )

        if (startForegroundService) {
            TvSyncForegroundService.start(appContext)
        }

        overlayClient.forceClear(tvIp)
        startAudioAndOverlayLoops(tvIp)
    }

    fun updateLoadedCues(
        scoredCues: List<ScoredCue>,
        secondaryCues: List<RawTimedCue>? = null,
    ) {
        val currentMode = _state.value.overlayTrackMode
        synchronized(engineLock) {
            primaryScoredCues = scoredCues
            primaryRawCues = scoredCues.map { RawTimedCue(it.startMs, it.endMs, it.text) }
            if (secondaryCues != null) {
                secondaryRawCues = secondaryCues
            }
            val refSource = selectReferenceCuesLocked(currentMode)
            if (refSource.isNotEmpty()) {
                referenceGrid = SubtitleTimelineGrid.fromCues(refSource)
            }
        }
        _state.update {
            it.copy(secondaryCueCount = secondaryCues?.size ?: it.secondaryCueCount)
        }
    }

    private fun selectReferenceCuesLocked(mode: TvOverlayTrackMode): List<RawTimedCue> {
        if (mode == TvOverlayTrackMode.TRANSLATION && secondaryRawCues.size >= 30) {
            return secondaryRawCues
        }
        return if (primaryRawCues.size >= secondaryRawCues.size) primaryRawCues else secondaryRawCues
    }

    fun stopSync() {
        stopSyncInternal(stopService = true)
    }

    internal fun stopFromServiceDestroy() {
        stopSyncInternal(stopService = false)
    }

    private fun stopSyncInternal(stopService: Boolean) {
        val tvIp = sessionStore.tvSyncIp.value
        aiLockJob?.cancel()
        aiLockJob = null
        overlayLoopJob?.cancel()
        overlayLoopJob = null
        audioClient.stop()
        overlayClient.close(tvIp)

        _state.update {
            it.copy(
                active = false,
                phase = TvSyncPhase.IDLE,
                currentTvText = null,
                rawRms = 0f,
                speechProb = 0f,
                aiLockBusy = false,
                statusNote = null,
            )
        }

        if (stopService) {
            TvSyncForegroundService.stop(appContext)
        }
    }

    fun resync() {
        if (!_state.value.active) return
        synchronized(engineLock) {
            vad.resetCorrelationHistoryOnly()
            phaseBeforePause = TvSyncPhase.SEARCHING
            vadFramesSinceGlobalSearch = 0
            vadFramesSinceLocalDriftCheck = 0
            lowCorrelationSpeechStreak = 0
            autoAiAttemptedForCurrentSearch = false
            speechBinsInCurrentSearch = 0
        }
        overlayClient.forceClear(sessionStore.tvSyncIp.value)
        _state.update {
            it.copy(
                phase = if (it.phase == TvSyncPhase.PAUSED) TvSyncPhase.PAUSED else TvSyncPhase.SEARCHING,
                pearsonR = 0f,
                margin = 0f,
                bufferedSpeechSec = 0f,
                currentTvText = null,
                statusNote = "Re-syncing to TV dialogue…",
                errorMessage = null,
            )
        }
    }

    /**
     * Tapping any subtitle cue in Tatani manually locks the TV X11 overlay and phone timeline
     * straight to [targetCueStartMs] immediately.
     */
    fun manualLockToCueStartMs(targetCueStartMs: Long) {
        if (!_state.value.active) return
        val nowElapsed = SystemClock.elapsedRealtime()
        val offset = _state.value.userOffsetMs
        val targetPlaybackMs = (targetCueStartMs - offset).coerceAtLeast(0L)

        synchronized(engineLock) {
            lockedAnchorPlaybackMs = targetPlaybackMs
            lockedAnchorElapsedMs = nowElapsed
            phaseBeforePause = TvSyncPhase.LOCKED
            lowCorrelationSpeechStreak = 0
            vadFramesSinceLocalDriftCheck = 0
        }

        _state.update {
            it.copy(
                phase = if (it.phase == TvSyncPhase.PAUSED) TvSyncPhase.PAUSED else TvSyncPhase.LOCKED,
                playbackTimeMs = targetPlaybackMs,
                statusNote = "Manually locked to ${formatSec(targetCueStartMs)}",
                errorMessage = null,
            )
        }
    }

    fun nudgeUserOffsetMs(deltaMs: Long) {
        val st = _state.value
        val nextOffset = (st.userOffsetMs + deltaMs).coerceIn(-600_000L, 600_000L)
        val key = st.animeId?.takeIf { it.isNotBlank() } ?: st.episodeId.orEmpty()
        sessionStore.setTvSyncOffsetMs(key, nextOffset)
        _state.update { it.copy(userOffsetMs = nextOffset) }
    }

    fun resetUserOffsetMs() {
        val st = _state.value
        val key = st.animeId?.takeIf { it.isNotBlank() } ?: st.episodeId.orEmpty()
        sessionStore.setTvSyncOffsetMs(key, 0L)
        _state.update { it.copy(userOffsetMs = 0L) }
    }

    fun setOverlayTrackMode(mode: TvOverlayTrackMode) {
        sessionStore.setTvOverlayTrackMode(mode.code)
        synchronized(engineLock) {
            val refSource = selectReferenceCuesLocked(mode)
            if (refSource.isNotEmpty()) {
                referenceGrid = SubtitleTimelineGrid.fromCues(refSource)
            }
        }
        _state.update { it.copy(overlayTrackMode = mode) }
        if (mode == TvOverlayTrackMode.OFF) {
            overlayClient.forceClear(sessionStore.tvSyncIp.value)
        }
    }

    suspend fun fetchAvailableGeminiModels(apiKey: String): Result<List<GeminiModelOption>> =
        geminiLockClient.fetchAvailableModels(apiKey)

    /**
     * Triggers the optional 10-second WAV cross-language AI lock immediately using the selected
     * (or auto-discovered) Gemini model.
     */
    fun triggerAiLockNow() {
        val apiKey = sessionStore.tvGeminiApiKey.value
        if (apiKey.isBlank() || !_state.value.active) return
        if (aiLockJob?.isActive == true) return

        val clipPair = pcmRingBuffer.extractRecentSeconds(10.0)
        if (clipPair == null || clipPair.first.size < clipPair.second * 3) {
            _state.update { it.copy(statusNote = "Listening for a few seconds of TV dialogue…") }
            return
        }

        val currentMode = _state.value.overlayTrackMode
        val cuesSnapshot = synchronized(engineLock) {
            selectReferenceCuesLocked(currentMode)
        }
        if (cuesSnapshot.isEmpty()) return

        val capturedAccruedPlayingMs = synchronized(engineLock) { currentAccruedPlayingMsLocked() }
        val (samples, sr) = clipPair
        val clipSec = samples.size.toDouble() / sr.toDouble()
        val wavBytes = TvSyncProtocols.encodeMono16BitWav(samples, sr, fadeEdgeMs = 5)
        val selectedModel = sessionStore.tvGeminiModel.value

        _state.update { it.copy(aiLockBusy = true, statusNote = "Matching TV dialogue…") }
        aiLockJob = scope.launch {
            val result = geminiLockClient.matchAudioClipToTimeline(
                apiKey = apiKey,
                modelId = selectedModel,
                wavBytes = wavBytes,
                cues = cuesSnapshot,
                clipDurationSec = clipSec,
                onResolvedModel = { resolvedId ->
                    sessionStore.setTvGeminiModel(resolvedId)
                },
            )
            result.onSuccess { match ->
                if (!_state.value.active) return@onSuccess
                if (match.confidence >= 0.60) {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val elapsedPlayingDuringRequestMs = synchronized(engineLock) {
                        (currentAccruedPlayingMsLocked() - capturedAccruedPlayingMs).coerceAtLeast(0L)
                    }
                    val snappedMs = (match.timestampAtClipEndSec * 1000.0).toLong() + elapsedPlayingDuringRequestMs
                    synchronized(engineLock) {
                        lockedAnchorPlaybackMs = snappedMs
                        lockedAnchorElapsedMs = nowElapsed
                        phaseBeforePause = TvSyncPhase.LOCKED
                        lowCorrelationSpeechStreak = 0
                        vadFramesSinceLocalDriftCheck = 0
                    }
                    _state.update {
                        it.copy(
                            aiLockBusy = false,
                            phase = if (it.phase == TvSyncPhase.PAUSED) TvSyncPhase.PAUSED else TvSyncPhase.LOCKED,
                            playbackTimeMs = snappedMs,
                            statusNote = "Synced to TV",
                            errorMessage = null,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            aiLockBusy = false,
                            statusNote = "Listening for clearer dialogue…",
                        )
                    }
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        aiLockBusy = false,
                        statusNote = err.message ?: "Continuing local audio sync…",
                    )
                }
            }
        }
    }

    /**
     * Slices `[cueStartMs - 250ms .. cueEndMs + 350ms]` from the rolling 60-second TV PCM ring buffer
     * and writes a local 16 kHz mono `.wav` clip under `filesDir/tv_clips/` for flashcard review.
     */
    fun captureCueAudioClipToFile(
        word: String,
        episodeId: String,
        cueStartMs: Long,
        cueEndMs: Long,
    ): File? {
        val st = _state.value
        if (!st.active || st.episodeId != episodeId) return null
        if (st.phase != TvSyncPhase.LOCKED && st.phase != TvSyncPhase.PAUSED) return null

        val nowElapsed = SystemClock.elapsedRealtime()
        val (headDisplayMs, silentTailMs) = synchronized(engineLock) {
            val rawPlayback = computeCurrentPlaybackMsLocked(nowElapsed, st.phase)
            val pausedDur = if (st.phase == TvSyncPhase.PAUSED && pausedSinceElapsedMs > 0L) {
                (nowElapsed - pausedSinceElapsedMs).coerceAtLeast(0L)
            } else {
                0L
            }
            (rawPlayback + st.userOffsetMs).coerceAtLeast(0L) to pausedDur
        }

        val extracted = pcmRingBuffer.extractCueClip(
            newestAudioPlaybackMs = headDisplayMs,
            silentTailMsInBuffer = silentTailMs,
            cueStartMs = cueStartMs,
            cueEndMs = cueEndMs,
        ) ?: return null

        return runCatching {
            val dir = File(appContext.filesDir, "tv_clips").apply { mkdirs() }
            val safeHash = ((word.hashCode() * 31) xor episodeId.hashCode() xor cueStartMs.toInt()) and 0x7fffffff
            val outFile = File(dir, "clip_${safeHash}.wav")
            val wav = TvSyncProtocols.encodeMono16BitWav(
                samples = extracted.first,
                sampleRate = extracted.second,
                fadeEdgeMs = 15,
            )
            outFile.writeBytes(wav)
            outFile
        }.getOrNull()
    }

    fun isCueAvailableInAudioBuffer(episodeId: String, cueStartMs: Long, cueEndMs: Long): Boolean {
        val st = _state.value
        if (!st.active || st.episodeId != episodeId) return false
        if (st.phase != TvSyncPhase.LOCKED && st.phase != TvSyncPhase.PAUSED) return false
        val availMs = pcmRingBuffer.availableDurationMs()
        if (availMs < 800L) return false
        val effectiveNow = st.effectiveDisplayMs
        return cueStartMs <= effectiveNow && (effectiveNow - cueStartMs) <= (availMs - 400L) && cueEndMs > cueStartMs
    }

    private fun startAudioAndOverlayLoops(initialTvIp: String) {
        audioClient.start(
            tvIp = initialTvIp,
            onPacket = { samples, sampleRate, pktCount ->
                pcmRingBuffer.append(samples, sampleRate)
                vad.acceptPcm(samples, sampleRate) { frame ->
                    onVad100msFrame(frame, pktCount)
                }
            },
            onError = { msg ->
                _state.update {
                    it.copy(
                        phase = TvSyncPhase.ERROR,
                        errorMessage = msg,
                    )
                }
            },
        )

        // 20 Hz (50 ms) smooth clock & diff-only TV X11 overlay driver
        overlayLoopJob = scope.launch {
            while (isActive && _state.value.active) {
                tick20HzOverlayAndClock()
                delay(50L)
            }
        }
    }

    private fun onVad100msFrame(frame: VadFrameOutput, pktCount: Long) {
        val nowElapsed = SystemClock.elapsedRealtime()
        var triggerGlobalSearchWindow: FloatArray? = null
        var triggerLocalDriftWindow: Pair<FloatArray, Long>? = null
        var triggerAutoAi = false
        var currentGrid = referenceGrid

        synchronized(engineLock) {
            currentGrid = referenceGrid
            val currentPhase = _state.value.phase

            if (frame.isAutoPaused) {
                if (currentPhase != TvSyncPhase.PAUSED) {
                    if (currentPhase == TvSyncPhase.LOCKED) {
                        lockedAnchorPlaybackMs = computeCurrentPlaybackMsLocked(nowElapsed, TvSyncPhase.LOCKED)
                    }
                    phaseBeforePause = if (currentPhase == TvSyncPhase.LOCKED) TvSyncPhase.LOCKED else TvSyncPhase.SEARCHING
                    pausedSinceElapsedMs = nowElapsed
                    _state.update {
                        it.copy(
                            phase = TvSyncPhase.PAUSED,
                            playbackTimeMs = lockedAnchorPlaybackMs,
                            rawRms = frame.rawRms,
                            speechProb = 0f,
                            packetsReceived = pktCount,
                            statusNote = "TV Paused (silence detected)",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(rawRms = frame.rawRms, packetsReceived = pktCount)
                    }
                }
                return
            }

            // Active audio frame: accrue playing clock & auto-resume if previously paused
            totalAccruedPlayingMs += 100L
            lastPlayingTickElapsedMs = nowElapsed

            val effectivePhase = if (currentPhase == TvSyncPhase.PAUSED) {
                lockedAnchorElapsedMs = nowElapsed
                pausedSinceElapsedMs = 0L
                phaseBeforePause
            } else if (currentPhase == TvSyncPhase.ERROR) {
                phaseBeforePause
            } else {
                currentPhase
            }

            val bufferedSec = frame.activeVadHistorySize / 10.0f
            _state.update {
                it.copy(
                    phase = effectivePhase,
                    rawRms = frame.rawRms,
                    speechProb = frame.speechProbability,
                    bufferedSpeechSec = bufferedSec,
                    packetsReceived = pktCount,
                    errorMessage = null,
                )
            }

            if (effectivePhase == TvSyncPhase.SEARCHING) {
                if (frame.speechProbability >= 0.32f) {
                    speechBinsInCurrentSearch++
                }
                vadFramesSinceGlobalSearch++

                // Optional Gemini 2.5 Flash instant lock after ~8 s of active speech in SEARCHING
                if (!autoAiAttemptedForCurrentSearch &&
                    speechBinsInCurrentSearch >= 80 &&
                    sessionStore.tvGeminiApiKey.value.isNotBlank()
                ) {
                    autoAiAttemptedForCurrentSearch = true
                    triggerAutoAi = true
                }

                // Offline global NCC every 1.0 s (10 bins) once >= 12 s buffered
                if (frame.activeVadHistorySize >= SpeechRhythmCorrelator.MIN_SEARCH_BINS &&
                    vadFramesSinceGlobalSearch >= 10
                ) {
                    vadFramesSinceGlobalSearch = 0
                    triggerGlobalSearchWindow = vad.snapshotRecentVadWindow(SpeechRhythmCorrelator.MAX_SEARCH_BINS)
                }
            } else if (effectivePhase == TvSyncPhase.LOCKED) {
                vadFramesSinceLocalDriftCheck++
                // Local ±6 s NCC drift & seek check every 2.0 s (20 bins)
                if (vadFramesSinceLocalDriftCheck >= 20 && frame.activeVadHistorySize >= 120) {
                    vadFramesSinceLocalDriftCheck = 0
                    val expectedMs = computeCurrentPlaybackMsLocked(nowElapsed, TvSyncPhase.LOCKED)
                    triggerLocalDriftWindow = vad.snapshotRecentVadWindow(350) to expectedMs
                }
            }
        }

        if (triggerAutoAi) {
            triggerAiLockNow()
        }

        val globalWin = triggerGlobalSearchWindow
        if (globalWin != null && currentGrid.sizeBins > globalWin.size) {
            val match = SpeechRhythmCorrelator.globalSearch(currentGrid, globalWin)
            if (match != null) {
                if (SpeechRhythmCorrelator.meetsGlobalLockThreshold(match)) {
                    val lockNow = SystemClock.elapsedRealtime()
                    synchronized(engineLock) {
                        if (_state.value.phase == TvSyncPhase.SEARCHING) {
                            lockedAnchorPlaybackMs = match.endPlaybackMs
                            lockedAnchorElapsedMs = lockNow
                            phaseBeforePause = TvSyncPhase.LOCKED
                            lowCorrelationSpeechStreak = 0
                                _state.update {
                                    it.copy(
                                        phase = TvSyncPhase.LOCKED,
                                        playbackTimeMs = match.endPlaybackMs,
                                        pearsonR = match.pearsonR,
                                        margin = match.margin,
                                        statusNote = "Synced to TV",
                                    )
                                }
                            }
                        }
                    } else {
                        _state.update {
                            it.copy(
                                pearsonR = match.pearsonR,
                                margin = match.margin,
                                statusNote = "Listening to TV dialogue…",
                            )
                        }
                    }
                }
            }

            val localReq = triggerLocalDriftWindow
            if (localReq != null && currentGrid.sizeBins > localReq.first.size) {
                val (win, expectedMs) = localReq
                val local = SpeechRhythmCorrelator.localSearch(
                    grid = currentGrid,
                    vadWindow = win,
                    expectedEndPlaybackMs = expectedMs,
                    radiusMs = 6_000L,
                )
                if (local != null) {
                    val adjNow = SystemClock.elapsedRealtime()
                    synchronized(engineLock) {
                        if (_state.value.phase == TvSyncPhase.LOCKED) {
                            val curPlayback = computeCurrentPlaybackMsLocked(adjNow, TvSyncPhase.LOCKED)
                            val absErr = abs(local.errorMs)

                            // 1. Seek / Intro-Skip Detection (< 0.12 correlation during active speech for ~10 s)
                            if (maxOf(local.pearsonR, local.expectedPositionR) < 0.12f && local.vadMean >= 0.16f) {
                                lowCorrelationSpeechStreak++
                                if (lowCorrelationSpeechStreak >= 5) { // 5 x 2s = 10s
                                    lowCorrelationSpeechStreak = 0
                                    vad.resetCorrelationHistoryOnly()
                                    phaseBeforePause = TvSyncPhase.SEARCHING
                                    autoAiAttemptedForCurrentSearch = false
                                    speechBinsInCurrentSearch = 0
                                    overlayClient.forceClear(sessionStore.tvSyncIp.value)
                                    _state.update {
                                        it.copy(
                                            phase = TvSyncPhase.SEARCHING,
                                            pearsonR = 0f,
                                            currentTvText = null,
                                            statusNote = "Scene jump detected — re-syncing…",
                                        )
                                    }
                                    return
                                }
                            } else if (local.pearsonR >= 0.22f) {
                                lowCorrelationSpeechStreak = 0
                            }

                            // 2. Smooth 0.35x exponential drift correction (<= 1.2s) or local snap (1.2s..6.0s)
                            val correctionMs = when {
                                local.pearsonR >= 0.25f && absErr in 40L..1_200L -> (local.errorMs * 0.35f).toLong()
                                local.pearsonR >= 0.38f && absErr in 1_201L..6_000L -> local.errorMs
                                else -> 0L
                            }
                            if (correctionMs != 0L) {
                                lockedAnchorPlaybackMs = (curPlayback + correctionMs).coerceAtLeast(0L)
                                lockedAnchorElapsedMs = adjNow
                            }
                            _state.update { it.copy(pearsonR = local.pearsonR) }
                        }
                    }
                }
            }
        }

        private fun tick20HzOverlayAndClock() {
            val nowElapsed = SystemClock.elapsedRealtime()
            val st = _state.value
            if (!st.active) return

            val (playbackMs, pCues, sCues) = synchronized(engineLock) {
                Triple(
                    computeCurrentPlaybackMsLocked(nowElapsed, st.phase),
                    primaryScoredCues,
                    secondaryRawCues,
                )
            }

            val holdMs = sessionStore.tvSubtitleHoldMs.value
            val displayMs = (playbackMs + st.userOffsetMs).coerceAtLeast(0L)
            val primaryIdx = findDisplayScoredCueIndex(pCues, displayMs, holdMs)
            val primaryCue = pCues.getOrNull(primaryIdx)

            val shouldRenderOnTv = st.phase == TvSyncPhase.LOCKED || st.phase == TvSyncPhase.PAUSED
            val overlayText: String? = if (!shouldRenderOnTv || st.overlayTrackMode == TvOverlayTrackMode.OFF) {
                null
            } else {
                when (st.overlayTrackMode) {
                    TvOverlayTrackMode.PRIMARY -> primaryCue?.text
                    TvOverlayTrackMode.PRIMARY_AUTO_HIDE -> {
                        if (primaryCue != null && primaryCue.hasBlockingWords) primaryCue.text else null
                    }
                    TvOverlayTrackMode.TRANSLATION -> {
                        val secCue = findDisplayRawCue(sCues, displayMs, holdMs)
                        secCue?.text?.ifBlank { null } ?: primaryCue?.translationEn?.ifBlank { null }
                    }
                    TvOverlayTrackMode.DUAL -> {
                        val jp = primaryCue?.text?.trim().orEmpty()
                        val trans = findDisplayRawCue(sCues, displayMs, holdMs)?.text?.trim()
                            ?.ifEmpty { null }
                            ?: primaryCue?.translationEn?.trim()?.ifEmpty { null }
                        when {
                            jp.isNotEmpty() && !trans.isNullOrEmpty() -> "$jp\n$trans"
                            jp.isNotEmpty() -> jp
                            else -> trans
                        }
                    }
                    TvOverlayTrackMode.OFF -> null
                }
            }

            overlayClient.updateIfChanged(
                tvIp = sessionStore.tvSyncIp.value,
                sizePx = sessionStore.tvOverlayFontSizePx.value,
                yOffset = sessionStore.tvOverlayYOffsetPx.value,
                bgAlpha = sessionStore.tvOverlayBgAlpha.value,
                text = overlayText,
            )

            if (playbackMs != st.playbackTimeMs ||
                primaryIdx != st.activePrimaryCueIndex ||
                overlayText != st.currentTvText
            ) {
                _state.update {
                    it.copy(
                        playbackTimeMs = playbackMs,
                        activePrimaryCueIndex = primaryIdx,
                        currentTvText = overlayText,
                    )
                }
            }
        }

        private fun computeCurrentPlaybackMsLocked(nowElapsed: Long, phase: TvSyncPhase): Long {
            return if (phase == TvSyncPhase.LOCKED) {
                lockedAnchorPlaybackMs + (nowElapsed - lockedAnchorElapsedMs).coerceAtLeast(0L)
            } else {
                lockedAnchorPlaybackMs
            }
        }

        private fun currentAccruedPlayingMsLocked(): Long = totalAccruedPlayingMs

        private fun findDisplayScoredCueIndex(
            cues: List<ScoredCue>,
            timeMs: Long,
            extraHoldMs: Long,
        ): Int {
            if (cues.isEmpty()) return -1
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
            if (ans < 0) return -1
            val cue = cues[ans]
            val nextStart = cues.getOrNull(ans + 1)?.startMs
            val effectiveEnd = computeEffectiveCueDisplayEndMs(
                startMs = cue.startMs,
                rawEndMs = cue.endMs,
                textLength = cue.text.length,
                nextCueStartMs = nextStart,
                extraHoldMs = extraHoldMs,
            )
            return if (timeMs <= effectiveEnd) ans else -1
        }

        private fun findDisplayRawCue(
            cues: List<RawTimedCue>,
            timeMs: Long,
            extraHoldMs: Long,
        ): RawTimedCue? {
            if (cues.isEmpty()) return null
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
            if (ans < 0) return null
            val cue = cues[ans]
            val nextStart = cues.getOrNull(ans + 1)?.startMs
            val effectiveEnd = computeEffectiveCueDisplayEndMs(
                startMs = cue.startMs,
                rawEndMs = cue.endMs,
                textLength = cue.text.length,
                nextCueStartMs = nextStart,
                extraHoldMs = extraHoldMs,
            )
            return if (timeMs <= effectiveEnd) cue else null
        }

        private fun formatSec(ms: Long): String {
            val s = (ms.coerceAtLeast(0L) / 1000L)
            return String.format(Locale.US, "%02d:%02d", s / 60L, s % 60L)
        }

        companion object {
            /**
             * Extends tight waveform-end subtitle timestamps so lines stay comfortably readable on the TV
             * (`>= 2.4s + 55ms/char` minimum duration and `+extraHoldMs` post-speech linger), while clamping
             * cleanly at `nextCueStartMs - 1` so consecutive lines transition without any `CLEAR` blink.
             */
            fun computeEffectiveCueDisplayEndMs(
                startMs: Long,
                rawEndMs: Long,
                textLength: Int,
                nextCueStartMs: Long?,
                extraHoldMs: Long,
            ): Long {
                val minDurationMs = (2_400L + textLength.coerceAtLeast(0) * 55L).coerceAtMost(6_500L)
                val desiredEndMs = maxOf(
                    rawEndMs + extraHoldMs.coerceAtLeast(0L),
                    startMs + minDurationMs,
                )
                return if (nextCueStartMs != null) {
                    if (nextCueStartMs <= rawEndMs) {
                        rawEndMs
                    } else {
                        minOf(desiredEndMs, nextCueStartMs - 1L)
                    }
                } else {
                    desiredEndMs
                }
            }
        }
    }
