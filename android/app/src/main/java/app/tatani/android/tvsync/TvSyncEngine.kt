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
    PRIMARY_AUTO_HIDE("PRIMARY_AUTO_HIDE", "Smart EN"),
    TRANSLATION("TRANSLATION", "English"),
    DUAL("DUAL", "JP + EN"),
    PRIMARY("PRIMARY", "Japanese"),
    OFF("OFF", "Off");

    companion object {
        fun fromCode(raw: String?): TvOverlayTrackMode =
            entries.firstOrNull { it.code.equals(raw?.trim(), ignoreCase = true) } ?: PRIMARY_AUTO_HIDE
    }
}

data class TvSyncUiState(
    val active: Boolean = false,
    val episodeId: String? = null,
    val animeId: String? = null,
    val episodeTitle: String = "",
    val phase: TvSyncPhase = TvSyncPhase.IDLE,
    val usingCastClock: Boolean = false,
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
 * Foreground-service-backed real-time TV Subtitle Overlay & Audio Sync Engine:
 * - Supports unified Chromecast master clock (`0 ms` drift when Cast is active) AND autonomous
 *   on-device `:8892` TV Audio Voice-Detection Sync (continuous 2s local drift lock + 5s full-episode
 *   on-device voice re-sync).
 * - Automatically aligns secondary translation tracks (English/German/etc.) into the primary Japanese
 *   timeline via piecewise cross-correlation ([SubtitleTrackAligner]).
 * - Drives `<tv_ip>:8895` X11 subtitle overlay at 20 Hz (`50 ms` tick) with Smart Reading Hold and
 *   exposes 60 s DVR flashcard WAV mining.
 */
class TvSyncEngine(
    context: Context,
    private val sessionStore: SessionStore,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private data class AlignmentCacheKey(
        val primaryCount: Int,
        val primaryLastEndMs: Long,
        val secondaryCount: Int,
        val secondaryLastEndMs: Long,
    )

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
    private var rawSecondaryCues: List<RawTimedCue> = emptyList()
    private var alignedSecondaryCues: List<RawTimedCue> = emptyList()
    private var lastAlignmentKey: AlignmentCacheKey? = null
    private var referenceGrid: SubtitleTimelineGrid = SubtitleTimelineGrid.fromCues(emptyList())

    private var externalCastActive: Boolean = false
    private var externalCastPlaying: Boolean = false

    private var lockedAnchorPlaybackMs: Long = 0L
    private var lockedAnchorElapsedMs: Long = 0L
    private var phaseBeforePause: TvSyncPhase = TvSyncPhase.SEARCHING
    private var pausedSinceElapsedMs: Long = 0L
    private var pausePreRewindAppliedMs: Long = 0L
    private var totalAccruedPlayingMs: Long = 0L
    private var lastPlayingTickElapsedMs: Long = 0L

    private var vadFramesSinceGlobalSearch = 0
    private var vadFramesSinceLocalDriftCheck = 0
    private var vadFramesSincePeriodicGlobalVerify = 0
    private var pendingGlobalRelockTargetMs: Long = -1L
    private var pendingGlobalRelockAtElapsedMs: Long = 0L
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
        initialOffsetMs: Long? = null,
        startForegroundService: Boolean = true,
    ) {
        val current = _state.value
        val sameEpisodeRunning = current.active && current.episodeId == episodeId
        if (sameEpisodeRunning) {
            updateLoadedCues(scoredCues, secondaryCues)
            if (initialOffsetMs != null && initialOffsetMs != current.userOffsetMs) {
                setUserOffsetDirectMs(initialOffsetMs)
            }
            return
        }

        stopSyncInternal(stopService = false)

        val scopeKey = animeId?.takeIf { it.isNotBlank() } ?: episodeId
        val savedOffset = initialOffsetMs ?: sessionStore.getSubtitleOffsetMs(scopeKey)
            .let { if (it != 0L) it else sessionStore.getTvSyncOffsetMs(scopeKey) }
        val tvIp = sessionStore.tvSyncIp.value

        val initialMode = TvOverlayTrackMode.fromCode(sessionStore.tvOverlayTrackMode.value)
            .let { if (it == TvOverlayTrackMode.OFF) TvOverlayTrackMode.PRIMARY else it }

        var alignedSecSize = 0
        synchronized(engineLock) {
            primaryScoredCues = scoredCues
            primaryRawCues = scoredCues.map { RawTimedCue(it.startMs, it.endMs, it.text) }
            rawSecondaryCues = secondaryCues
            lastAlignmentKey = null
            recomputeAlignedSecondaryAndGridLocked(initialMode)
            alignedSecSize = alignedSecondaryCues.size

            externalCastActive = false
            externalCastPlaying = false
            pcmRingBuffer.clear()
            vad.resetAll()
            lockedAnchorPlaybackMs = 0L
            lockedAnchorElapsedMs = SystemClock.elapsedRealtime()
            phaseBeforePause = TvSyncPhase.SEARCHING
            pausedSinceElapsedMs = 0L
            pausePreRewindAppliedMs = 0L
            totalAccruedPlayingMs = 0L
            lastPlayingTickElapsedMs = SystemClock.elapsedRealtime()
            vadFramesSinceGlobalSearch = 0
            vadFramesSinceLocalDriftCheck = 0
            vadFramesSincePeriodicGlobalVerify = 0
            pendingGlobalRelockTargetMs = -1L
            pendingGlobalRelockAtElapsedMs = 0L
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
            usingCastClock = false,
            playbackTimeMs = 0L,
            userOffsetMs = savedOffset,
            overlayTrackMode = initialMode,
            translationTrackLang = sessionStore.tvTranslationLang.value,
            secondaryCueCount = alignedSecSize,
            statusNote = "Listening to TV audio…",
        )

        if (startForegroundService) {
            TvSyncForegroundService.start(appContext)
        }

        overlayClient.forceClear(tvIp)
        startAudioAndOverlayLoops(tvIp)
    }

    /**
     * Feeds Chromecast's authoritative live clock directly into the TV X11 subtitle overlay driver
     * when casting, giving `0 ms` drift and instant `↺ Replay Line` / `Pause` sync on the TV screen!
     * When [isCastAuthoritative] becomes `false`, seamlessly hands timing back to on-device TV Audio VAD.
     */
    fun updateExternalCastClock(
        isCastAuthoritative: Boolean,
        castRawVideoMs: Long,
        castIsPlaying: Boolean,
        castOffsetMs: Long,
    ) {
        val st = _state.value
        if (!st.active) return
        val nowElapsed = SystemClock.elapsedRealtime()

        if (isCastAuthoritative) {
            val nextPhase = if (castIsPlaying) TvSyncPhase.LOCKED else TvSyncPhase.PAUSED
            synchronized(engineLock) {
                externalCastActive = true
                externalCastPlaying = castIsPlaying
                lockedAnchorPlaybackMs = castRawVideoMs.coerceAtLeast(0L)
                lockedAnchorElapsedMs = nowElapsed
                phaseBeforePause = TvSyncPhase.LOCKED
            }
            if (!st.usingCastClock ||
                st.phase != nextPhase ||
                st.userOffsetMs != castOffsetMs ||
                abs(st.playbackTimeMs - castRawVideoMs) > 80L
            ) {
                _state.update {
                    it.copy(
                        usingCastClock = true,
                        phase = nextPhase,
                        playbackTimeMs = castRawVideoMs.coerceAtLeast(0L),
                        userOffsetMs = castOffsetMs,
                        statusNote = "Synced via Chromecast",
                        errorMessage = null,
                    )
                }
            }
        } else if (st.usingCastClock) {
            var carryMs = 0L
            synchronized(engineLock) {
                carryMs = computeCurrentPlaybackMsLocked(nowElapsed, st.phase)
                externalCastActive = false
                externalCastPlaying = false
                lockedAnchorPlaybackMs = carryMs
                lockedAnchorElapsedMs = nowElapsed
                phaseBeforePause = if (carryMs > 0L) TvSyncPhase.LOCKED else TvSyncPhase.SEARCHING
            }
            _state.update {
                it.copy(
                    usingCastClock = false,
                    phase = if (carryMs > 0L) TvSyncPhase.LOCKED else TvSyncPhase.SEARCHING,
                    playbackTimeMs = carryMs,
                    statusNote = "Listening to TV audio…",
                )
            }
        }
    }

    fun updateLoadedCues(
        scoredCues: List<ScoredCue>,
        secondaryCues: List<RawTimedCue>? = null,
    ) {
        val currentMode = _state.value.overlayTrackMode
        var alignedCount = _state.value.secondaryCueCount
        synchronized(engineLock) {
            primaryScoredCues = scoredCues
            primaryRawCues = scoredCues.map { RawTimedCue(it.startMs, it.endMs, it.text) }
            if (secondaryCues != null) {
                rawSecondaryCues = secondaryCues
            }
            recomputeAlignedSecondaryAndGridLocked(currentMode)
            alignedCount = alignedSecondaryCues.size
        }
        _state.update {
            it.copy(secondaryCueCount = alignedCount)
        }
    }

    /**
     * Returns the cross-track aligned secondary cues currently loaded in memory (or aligns on demand).
     */
    fun getAlignedSecondaryCuesSnapshot(): List<RawTimedCue> = synchronized(engineLock) {
        alignedSecondaryCues
    }

    private fun recomputeAlignedSecondaryAndGridLocked(mode: TvOverlayTrackMode) {
        val key = AlignmentCacheKey(
            primaryCount = primaryRawCues.size,
            primaryLastEndMs = primaryRawCues.lastOrNull()?.endMs ?: 0L,
            secondaryCount = rawSecondaryCues.size,
            secondaryLastEndMs = rawSecondaryCues.lastOrNull()?.endMs ?: 0L,
        )
        if (key != lastAlignmentKey) {
            alignedSecondaryCues = if (primaryRawCues.isNotEmpty() && rawSecondaryCues.isNotEmpty()) {
                SubtitleTrackAligner.alignSecondaryToPrimary(primaryRawCues, rawSecondaryCues)
            } else {
                rawSecondaryCues
            }
            lastAlignmentKey = key
            val refSource = selectReferenceCuesLocked(mode)
            if (refSource.isNotEmpty()) {
                referenceGrid = SubtitleTimelineGrid.fromCues(refSource)
            }
        }
    }

    private fun selectReferenceCuesLocked(mode: TvOverlayTrackMode): List<RawTimedCue> {
        if (primaryRawCues.isNotEmpty()) return primaryRawCues
        return alignedSecondaryCues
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
        synchronized(engineLock) {
            externalCastActive = false
            externalCastPlaying = false
        }

        _state.update {
            it.copy(
                active = false,
                phase = TvSyncPhase.IDLE,
                usingCastClock = false,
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
        if (_state.value.usingCastClock) return
        synchronized(engineLock) {
            vad.resetCorrelationHistoryOnly()
            phaseBeforePause = TvSyncPhase.SEARCHING
            vadFramesSinceGlobalSearch = 0
            vadFramesSinceLocalDriftCheck = 0
            vadFramesSincePeriodicGlobalVerify = 0
            pendingGlobalRelockTargetMs = -1L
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
                statusNote = "Re-syncing to TV voice…",
                errorMessage = null,
            )
        }
    }

    /**
     * Explicit jump to [targetCueStartMs] (invoked only from explicit Transcript "Sync Here" actions,
     * never from tapping words on stage).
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
            vadFramesSincePeriodicGlobalVerify = 0
            pendingGlobalRelockTargetMs = -1L
        }

        _state.update {
            it.copy(
                phase = if (it.phase == TvSyncPhase.PAUSED) TvSyncPhase.PAUSED else TvSyncPhase.LOCKED,
                playbackTimeMs = targetPlaybackMs,
                statusNote = "Synced to ${formatSec(targetCueStartMs)}",
                errorMessage = null,
            )
        }
    }

    fun setUserOffsetDirectMs(offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-600_000L, 600_000L)
        val st = _state.value
        val key = st.animeId?.takeIf { it.isNotBlank() } ?: st.episodeId.orEmpty()
        if (key.isNotBlank()) {
            sessionStore.setSubtitleOffsetMs(key, clamped)
            sessionStore.setTvSyncOffsetMs(key, clamped)
        }
        _state.update { it.copy(userOffsetMs = clamped) }
    }

    fun nudgeUserOffsetMs(deltaMs: Long) {
        setUserOffsetDirectMs(_state.value.userOffsetMs + deltaMs)
    }

    fun resetUserOffsetMs() {
        setUserOffsetDirectMs(0L)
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

    fun triggerAiLockNow() {
        val apiKey = sessionStore.tvGeminiApiKey.value
        if (apiKey.isBlank() || !_state.value.active || _state.value.usingCastClock) return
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
                if (!_state.value.active || _state.value.usingCastClock) return@onSuccess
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
                        vadFramesSincePeriodicGlobalVerify = 0
                        pendingGlobalRelockTargetMs = -1L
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
                        statusNote = err.message ?: "Continuing on-device voice sync…",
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
            val pausedDur = if (!externalCastActive && st.phase == TvSyncPhase.PAUSED && pausedSinceElapsedMs > 0L) {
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
                // Never disrupt TV overlay if Chromecast is already driving the clock!
                if (!_state.value.usingCastClock) {
                    _state.update {
                        it.copy(
                            phase = TvSyncPhase.ERROR,
                            errorMessage = msg,
                        )
                    }
                }
            },
        )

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
        var triggerPeriodicGlobalVerifyWindow: Pair<FloatArray, Long>? = null
        var triggerAutoAi = false
        var currentGrid = referenceGrid

        synchronized(engineLock) {
            // When Chromecast is connected and authoritative, keep PCM buffer & audio meters alive
            // without letting audio correlation override Chromecast's exact video timestamp.
            if (externalCastActive) {
                _state.update {
                    it.copy(
                        rawRms = frame.rawRms,
                        speechProb = frame.speechProbability,
                        packetsReceived = pktCount,
                    )
                }
                return
            }

            currentGrid = referenceGrid
            val currentPhase = _state.value.phase

            if (frame.isAutoPaused) {
                if (currentPhase != TvSyncPhase.PAUSED) {
                    if (currentPhase == TvSyncPhase.LOCKED) {
                        val rawAtPauseDetect = computeCurrentPlaybackMsLocked(nowElapsed, TvSyncPhase.LOCKED)
                        // Rewind the 1.4s of digital-zero frames that elapsed before pause triggered
                        val preRewind = minOf(1_400L, rawAtPauseDetect)
                        lockedAnchorPlaybackMs = rawAtPauseDetect - preRewind
                        pausePreRewindAppliedMs = preRewind
                    } else {
                        pausePreRewindAppliedMs = 0L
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
                            statusNote = "TV Paused",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(rawRms = frame.rawRms, packetsReceived = pktCount)
                    }
                }
                return
            }

            totalAccruedPlayingMs += 100L
            lastPlayingTickElapsedMs = nowElapsed

            val effectivePhase = if (currentPhase == TvSyncPhase.PAUSED) {
                val pauseDurMs = if (pausedSinceElapsedMs > 0L) (nowElapsed - pausedSinceElapsedMs).coerceAtLeast(0L) else 0L
                if (phaseBeforePause == TvSyncPhase.LOCKED && pauseDurMs in 1L until SHORT_SCENE_CUT_MAX_MS) {
                    // Short mid-episode black-screen fade/eyecatch (< 4.0s): video never stopped playing!
                    // Restore exact elapsed time + backfill zero bins into VAD so 0 ms drift accumulates.
                    lockedAnchorPlaybackMs += pausePreRewindAppliedMs + pauseDurMs
                    vad.backfillSilentBins(((pauseDurMs + 50L) / 100L).toInt())
                }
                pausePreRewindAppliedMs = 0L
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

                if (!autoAiAttemptedForCurrentSearch &&
                    speechBinsInCurrentSearch >= 80 &&
                    sessionStore.tvGeminiApiKey.value.isNotBlank()
                ) {
                    autoAiAttemptedForCurrentSearch = true
                    triggerAutoAi = true
                }

                if (frame.activeVadHistorySize >= SpeechRhythmCorrelator.MIN_SEARCH_BINS &&
                    vadFramesSinceGlobalSearch >= 10
                ) {
                    vadFramesSinceGlobalSearch = 0
                    triggerGlobalSearchWindow = vad.snapshotRecentVadWindow(SpeechRhythmCorrelator.MAX_SEARCH_BINS)
                }
            } else if (effectivePhase == TvSyncPhase.LOCKED) {
                vadFramesSinceLocalDriftCheck++
                vadFramesSincePeriodicGlobalVerify++

                // 1. Wide ±15 s local voice-rhythm drift & offset correction every 2.0 s
                if (vadFramesSinceLocalDriftCheck >= 20 && frame.activeVadHistorySize >= 120) {
                    vadFramesSinceLocalDriftCheck = 0
                    val expectedMs = computeCurrentPlaybackMsLocked(nowElapsed, TvSyncPhase.LOCKED)
                    triggerLocalDriftWindow = vad.snapshotRecentVadWindow(320) to expectedMs
                }

                // 2. Periodic full-episode on-device voice-detection re-sync every 5.0 s
                if (vadFramesSincePeriodicGlobalVerify >= 50 && frame.activeVadHistorySize >= 180) {
                    vadFramesSincePeriodicGlobalVerify = 0
                    val expectedMs = computeCurrentPlaybackMsLocked(nowElapsed, TvSyncPhase.LOCKED)
                    triggerPeriodicGlobalVerifyWindow = vad.snapshotRecentVadWindow(360) to expectedMs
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
                        if (!externalCastActive && _state.value.phase == TvSyncPhase.SEARCHING) {
                            lockedAnchorPlaybackMs = match.endPlaybackMs
                            lockedAnchorElapsedMs = lockNow
                            phaseBeforePause = TvSyncPhase.LOCKED
                            lowCorrelationSpeechStreak = 0
                            pendingGlobalRelockTargetMs = -1L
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

        // Local ±15s drift lock
        var latestExpectedPositionR = 0f
        val localReq = triggerLocalDriftWindow
        if (localReq != null && currentGrid.sizeBins > localReq.first.size) {
            val (win, expectedMs) = localReq
            val local = SpeechRhythmCorrelator.localSearch(
                grid = currentGrid,
                vadWindow = win,
                expectedEndPlaybackMs = expectedMs,
                radiusMs = 15_000L,
            )
            if (local != null) {
                latestExpectedPositionR = local.expectedPositionR
                val adjNow = SystemClock.elapsedRealtime()
                synchronized(engineLock) {
                    if (!externalCastActive && _state.value.phase == TvSyncPhase.LOCKED) {
                        val curPlayback = computeCurrentPlaybackMsLocked(adjNow, TvSyncPhase.LOCKED)
                        val absErr = abs(local.errorMs)
                        val rGain = local.pearsonR - local.expectedPositionR

                        val correctionMs = when {
                            local.pearsonR >= 0.24f && rGain >= 0.015f && absErr in 40L..1_600L ->
                                (local.errorMs * 0.45f).toLong()
                            local.pearsonR >= 0.36f && rGain >= 0.075f && absErr in 1_601L..15_000L ->
                                local.errorMs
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

        // Periodic 5s Full-Episode On-Device Voice Re-Sync (recovers automatically from OP skips, seeks, or drift)
        val periodicGlobalReq = triggerPeriodicGlobalVerifyWindow
        if (periodicGlobalReq != null && currentGrid.sizeBins > periodicGlobalReq.first.size) {
            val (win, expectedMs) = periodicGlobalReq
            val globalMatch = SpeechRhythmCorrelator.globalSearch(currentGrid, win)
            val localAtExpected = SpeechRhythmCorrelator.localSearch(
                grid = currentGrid,
                vadWindow = win,
                expectedEndPlaybackMs = expectedMs,
                radiusMs = 1_500L,
            )
            val expectedR = localAtExpected?.pearsonR ?: latestExpectedPositionR
            if (globalMatch != null) {
                val adjNow = SystemClock.elapsedRealtime()
                synchronized(engineLock) {
                    if (!externalCastActive && _state.value.phase == TvSyncPhase.LOCKED) {
                        val curPlayback = computeCurrentPlaybackMsLocked(adjNow, TvSyncPhase.LOCKED)
                        val decision = evaluatePeriodicGlobalVoiceResync(
                            globalMatch = globalMatch,
                            currentPlaybackMs = curPlayback,
                            expectedPositionR = expectedR,
                            prevCandidateEndMs = pendingGlobalRelockTargetMs,
                            elapsedSincePrevCandidateMs = if (pendingGlobalRelockAtElapsedMs > 0L) {
                                (adjNow - pendingGlobalRelockAtElapsedMs).coerceAtLeast(0L)
                            } else {
                                0L
                            },
                        )
                        when (decision) {
                            PeriodicResyncDecision.SNAP_NOW -> {
                                lockedAnchorPlaybackMs = globalMatch.endPlaybackMs
                                lockedAnchorElapsedMs = adjNow
                                pendingGlobalRelockTargetMs = -1L
                                pendingGlobalRelockAtElapsedMs = 0L
                                _state.update {
                                    it.copy(
                                        playbackTimeMs = globalMatch.endPlaybackMs,
                                        pearsonR = globalMatch.pearsonR,
                                        margin = globalMatch.margin,
                                        statusNote = "Auto re-synced to TV voice",
                                    )
                                }
                            }
                            PeriodicResyncDecision.STAGE_CANDIDATE -> {
                                pendingGlobalRelockTargetMs = globalMatch.endPlaybackMs
                                pendingGlobalRelockAtElapsedMs = adjNow
                            }
                            PeriodicResyncDecision.KEEP_CURRENT -> {
                                pendingGlobalRelockTargetMs = -1L
                                pendingGlobalRelockAtElapsedMs = 0L
                            }
                        }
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
                alignedSecondaryCues,
            )
        }

        val holdMs = sessionStore.tvSubtitleHoldMs.value
        val displayMs = (playbackMs + st.userOffsetMs).coerceAtLeast(0L)
        val primaryIdx = findDisplayScoredCueIndex(pCues, displayMs, holdMs)

        val shouldRenderOnTv = st.phase == TvSyncPhase.LOCKED || st.phase == TvSyncPhase.PAUSED
        val overlayText: String? = if (!shouldRenderOnTv) {
            null
        } else {
            resolveTvOverlayText(
                mode = st.overlayTrackMode,
                primaryCues = pCues,
                alignedSecondaryCues = sCues,
                displayMs = displayMs,
                extraHoldMs = holdMs,
            )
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

    /**
     * Slices `[cueStartMs - 250ms .. cueEndMs + 350ms]` from the rolling 60-second TV PCM ring buffer
     * into a temporary `.wav` file in `cacheDir` so the learner can replay any line spoken in the last
     * minute quietly on their phone without pausing or rewinding the TV!
     */
    fun captureTemporaryCuePreviewFile(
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
            val pausedDur = if (!externalCastActive && st.phase == TvSyncPhase.PAUSED && pausedSinceElapsedMs > 0L) {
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
            val outFile = File(appContext.cacheDir, "tv_preview_cue.wav")
            val wav = TvSyncProtocols.encodeMono16BitWav(
                samples = extracted.first,
                sampleRate = extracted.second,
                fadeEdgeMs = 15,
            )
            outFile.writeBytes(wav)
            outFile
        }.getOrNull()
    }

    private fun computeCurrentPlaybackMsLocked(nowElapsed: Long, phase: TvSyncPhase): Long {
        if (externalCastActive) {
            return if (externalCastPlaying) {
                lockedAnchorPlaybackMs + (nowElapsed - lockedAnchorElapsedMs).coerceAtLeast(0L)
            } else {
                lockedAnchorPlaybackMs
            }
        }
        return if (phase == TvSyncPhase.LOCKED) {
            lockedAnchorPlaybackMs + (nowElapsed - lockedAnchorElapsedMs).coerceAtLeast(0L)
        } else {
            lockedAnchorPlaybackMs
        }
    }

    private fun currentAccruedPlayingMsLocked(): Long = totalAccruedPlayingMs

    private fun formatSec(ms: Long): String {
        val s = (ms.coerceAtLeast(0L) / 1000L)
        return String.format(Locale.US, "%02d:%02d", s / 60L, s % 60L)
    }

    enum class PeriodicResyncDecision {
        KEEP_CURRENT,
        STAGE_CANDIDATE,
        SNAP_NOW,
    }

    companion object {
        private const val SHORT_SCENE_CUT_MAX_MS = 4_000L

        /**
         * Resolves the exact subtitle string to render on the TV X11 overlay at [displayMs]:
         * - [TvOverlayTrackMode.PRIMARY_AUTO_HIDE] (`Smart EN`):
         *   - Auto-hides (`null`) whenever all words in the spoken line are already mature in SRS.
         *   - Shows **only the clean direct English/translation line** whenever a line contains
         *     unknown or fragile words (`hasBlockingWords == true`), holding it comfortably across
         *     any subsequent hidden known replies (`"うん"`, `"そうだな"`) and clamping only against
         *     the next cue that actually needs to show on the TV!
         */
        fun resolveTvOverlayText(
            mode: TvOverlayTrackMode,
            primaryCues: List<ScoredCue>,
            alignedSecondaryCues: List<RawTimedCue>,
            displayMs: Long,
            extraHoldMs: Long,
        ): String? {
            return when (mode) {
                TvOverlayTrackMode.OFF -> null

                TvOverlayTrackMode.PRIMARY_AUTO_HIDE -> {
                    resolveSmartTranslationText(
                        primaryCues = primaryCues,
                        alignedSecondaryCues = alignedSecondaryCues,
                        displayMs = displayMs,
                        extraHoldMs = extraHoldMs,
                    )
                }

                TvOverlayTrackMode.TRANSLATION -> {
                    val secCue = findDisplayRawCue(alignedSecondaryCues, displayMs, extraHoldMs)
                    if (secCue != null && secCue.text.isNotBlank()) {
                        secCue.text
                    } else {
                        val pIdx = findDisplayScoredCueIndex(primaryCues, displayMs, extraHoldMs)
                        primaryCues.getOrNull(pIdx)?.translationEn?.takeIf { it.isNotBlank() }
                    }
                }

                TvOverlayTrackMode.DUAL -> {
                    val pIdx = findDisplayScoredCueIndex(primaryCues, displayMs, extraHoldMs)
                    val pCue = primaryCues.getOrNull(pIdx)
                    val jp = pCue?.text?.trim().orEmpty()
                    val trans = findDisplayRawCue(alignedSecondaryCues, displayMs, extraHoldMs)?.text?.trim()
                        ?.ifEmpty { null }
                        ?: pCue?.translationEn?.trim()?.ifEmpty { null }
                    when {
                        jp.isNotEmpty() && !trans.isNullOrEmpty() -> "$jp\n$trans"
                        jp.isNotEmpty() -> jp
                        else -> trans
                    }
                }

                TvOverlayTrackMode.PRIMARY -> {
                    val pIdx = findDisplayScoredCueIndex(primaryCues, displayMs, extraHoldMs)
                    primaryCues.getOrNull(pIdx)?.text
                }
            }
        }

        private fun resolveSmartTranslationText(
            primaryCues: List<ScoredCue>,
            alignedSecondaryCues: List<RawTimedCue>,
            displayMs: Long,
            extraHoldMs: Long,
        ): String? {
            if (primaryCues.isEmpty()) return null
            // Binary search for last primary cue starting at or before displayMs
            var low = 0
            var high = primaryCues.lastIndex
            var lastStarted = -1
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (primaryCues[mid].startMs <= displayMs) {
                    lastStarted = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            if (lastStarted < 0) return null

            // Walk backward to the most recent cue that actually has unknown/fragile words
            var blockingIdx = lastStarted
            while (blockingIdx >= 0 && !primaryCues[blockingIdx].hasBlockingWords) {
                blockingIdx--
            }
            if (blockingIdx < 0) return null

            val cue = primaryCues[blockingIdx]
            val matchedSec = findOverlappingSecondaryCue(cue.startMs, cue.endMs, alignedSecondaryCues)
            val cleanEnglish = matchedSec?.text?.trim()?.takeIf { it.isNotEmpty() }
                ?: cue.translationEn.trim().takeIf { it.isNotEmpty() }
                ?: cue.text.trim().takeIf { it.isNotEmpty() }
                ?: return null

            // Clamp ONLY against the next cue that will actually be displayed on the TV (ignoring hidden known replies!)
            var nextBlockingStartMs: Long? = null
            var k = blockingIdx + 1
            while (k < primaryCues.size) {
                if (primaryCues[k].hasBlockingWords) {
                    nextBlockingStartMs = primaryCues[k].startMs
                    break
                }
                k++
            }

            val rawEnd = maxOf(cue.endMs, matchedSec?.endMs ?: cue.endMs)
            val comfortableHoldMs = maxOf(extraHoldMs, 2_800L)
            val effectiveEnd = computeEffectiveCueDisplayEndMs(
                startMs = cue.startMs,
                rawEndMs = rawEnd,
                textLength = cleanEnglish.length,
                nextCueStartMs = nextBlockingStartMs,
                extraHoldMs = comfortableHoldMs,
            )
            return if (displayMs <= effectiveEnd) cleanEnglish else null
        }

        private fun findOverlappingSecondaryCue(
            startMs: Long,
            endMs: Long,
            secondaryCues: List<RawTimedCue>,
        ): RawTimedCue? {
            if (secondaryCues.isEmpty()) return null
            val windowStart = startMs - 750L
            val windowEnd = endMs + 750L
            var low = 0
            var high = secondaryCues.lastIndex
            var firstIdx = secondaryCues.size
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (secondaryCues[mid].endMs >= windowStart) {
                    firstIdx = mid
                    high = mid - 1
                } else {
                    low = mid + 1
                }
            }
            var bestCue: RawTimedCue? = null
            var bestOverlap = Long.MIN_VALUE
            var i = firstIdx
            while (i < secondaryCues.size) {
                val sec = secondaryCues[i]
                if (sec.startMs > windowEnd) break
                val overlap = minOf(endMs, sec.endMs) - maxOf(startMs, sec.startMs)
                if (overlap > bestOverlap && overlap >= -450L) {
                    bestOverlap = overlap
                    bestCue = sec
                }
                i++
            }
            return bestCue
        }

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
            val minDurationMs = (2_400L + textLength.coerceAtLeast(0) * 55L).coerceAtMost(7_500L)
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

        /**
         * Decides whether a periodic 5-second on-device global voice correlation scan should
         * re-lock the playback clock (e.g. after skipping an OP, seeking on the TV remote, or drifting).
         */
        fun evaluatePeriodicGlobalVoiceResync(
            globalMatch: GlobalNccMatch,
            currentPlaybackMs: Long,
            expectedPositionR: Float,
            prevCandidateEndMs: Long,
            elapsedSincePrevCandidateMs: Long,
        ): PeriodicResyncDecision {
            val discrepancyMs = abs(globalMatch.endPlaybackMs - currentPlaybackMs)
            if (discrepancyMs <= 6_000L) return PeriodicResyncDecision.KEEP_CURRENT
            if (!SpeechRhythmCorrelator.meetsGlobalLockThreshold(globalMatch)) {
                return PeriodicResyncDecision.KEEP_CURRENT
            }
            val rAdvantage = globalMatch.pearsonR - expectedPositionR.coerceAtLeast(0f)
            if (rAdvantage < 0.16f) return PeriodicResyncDecision.KEEP_CURRENT

            // High-confidence unambiguous match -> snap immediately!
            if (globalMatch.pearsonR >= 0.54f && globalMatch.margin >= 0.11f) {
                return PeriodicResyncDecision.SNAP_NOW
            }

            // Moderate-confidence match -> require 2 consecutive trajectory-consistent 5s scans
            if (prevCandidateEndMs >= 0L && elapsedSincePrevCandidateMs in 2_000L..12_000L) {
                val projectedFromPrev = prevCandidateEndMs + elapsedSincePrevCandidateMs
                if (abs(globalMatch.endPlaybackMs - projectedFromPrev) <= 2_500L) {
                    return PeriodicResyncDecision.SNAP_NOW
                }
            }
            return PeriodicResyncDecision.STAGE_CANDIDATE
        }
    }
}
