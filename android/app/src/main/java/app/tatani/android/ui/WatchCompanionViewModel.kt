package app.tatani.android.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tatani.android.TataniApp
import app.tatani.android.data.local.EpisodeCueEntity
import app.tatani.android.data.local.LibraryEpisodeEntity
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.SavedCastDevice
import app.tatani.android.data.remote.WatchExplainLineDto
import app.tatani.android.data.remote.WatchExplainRequestDto
import app.tatani.android.data.remote.WatchExplainUnknownWordDto
import app.tatani.android.domain.SrsEngine
import app.tatani.android.tvsync.SubtitleTrackAligner
import app.tatani.android.tvsync.TvOverlayTrackMode
import app.tatani.android.tvsync.TvSyncPhase
import app.tatani.android.tvsync.TvSyncUiState
import app.tatani.android.watch.CueWordToken
import app.tatani.android.watch.LookaheadAlert
import app.tatani.android.watch.RawCueWithTokens
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.ScoredCue
import app.tatani.android.watch.SpeechRecognizerManager
import app.tatani.android.watch.VoiceInputPhase
import app.tatani.android.watch.WatchComprehensionEngine
import app.tatani.android.watch.WordFamiliarity
import app.tatani.android.watch.cast.CastConnectionPhase
import app.tatani.android.watch.cast.CastDiscoveryManager
import app.tatani.android.watch.cast.CastLanDevice
import app.tatani.android.watch.cast.CastSessionState
import app.tatani.android.watch.cast.CastV2Client
import app.tatani.android.watch.cast.ClockSourceMode
import app.tatani.android.watch.cast.PlaybackClockSnapshot
import app.tatani.android.watch.cast.PlaybackClockTransitions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

data class ExplainPanelState(
    val isOpen: Boolean = false,
    val contextCues: List<ScoredCue> = emptyList(),
    val targetCue: ScoredCue? = null,
    val aiStreamText: String = "",
    val isStreaming: Boolean = false,
    val streamError: String? = null,
    val askedQuestion: String? = null,
)

data class UndoWordMutation(
    val card: WordCardEntity,
    val previousSnapshot: SrsEngine.SrsSnapshot,
    val label: String,
)

data class MissedLookaheadFeedback(
    val word: String,
    val reading: String?,
    val meaning: String,
)

@OptIn(ExperimentalCoroutinesApi::class)
class WatchCompanionViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as TataniApp
    val repository = app.repository
    val sessionStore = app.sessionStore
    val tvSyncEngine = app.tvSyncEngine
    val clipAudioPlayer = app.clipAudioPlayer
    val tts = JapaneseTtsManager(application)
    val castDiscovery = CastDiscoveryManager(application)
    val castClient = CastV2Client()
    val speech = SpeechRecognizerManager(application)

    private val _episodeId = MutableStateFlow("")
    val episodeId: StateFlow<String> = _episodeId.asStateFlow()

    val castState: StateFlow<CastSessionState> = castClient.state
    val tvSyncState: StateFlow<TvSyncUiState> = tvSyncEngine.state
    val discoveredDevices: StateFlow<List<CastLanDevice>> = castDiscovery.devices
    val castScanning: StateFlow<Boolean> = castDiscovery.scanning
    val maturityThresholdDays: StateFlow<Int> = sessionStore.watchMaturityDays
    val autoPauseTv: StateFlow<Boolean> = sessionStore.watchAutoPauseTv

    private val _tvTrackLoading = MutableStateFlow(false)
    val tvTrackLoading: StateFlow<Boolean> = _tvTrackLoading.asStateFlow()

    private val _tvTrackNotice = MutableStateFlow<String?>(null)
    val tvTrackNotice: StateFlow<String?> = _tvTrackNotice.asStateFlow()

    val voicePhase: StateFlow<VoiceInputPhase> = speech.phase
    val voicePartialText: StateFlow<String> = speech.partialText
    val voiceError: StateFlow<String?> = speech.errorMessage

    private val _forceManualClock = MutableStateFlow(false)
    val forceManualClock: StateFlow<Boolean> = _forceManualClock.asStateFlow()

    private val _clockSnapshot = MutableStateFlow(
        PlaybackClockSnapshot(
            mode = ClockSourceMode.LOCAL_MANUAL,
            isPlaying = false,
            anchorRawVideoMs = 0L,
            anchorElapsedMs = SystemClock.elapsedRealtime(),
        )
    )
    val clockSnapshot: StateFlow<PlaybackClockSnapshot> = _clockSnapshot.asStateFlow()

    private val _loadingCues = MutableStateFlow(false)
    val loadingCues: StateFlow<Boolean> = _loadingCues.asStateFlow()

    private val _cuesError = MutableStateFlow<String?>(null)
    val cuesError: StateFlow<String?> = _cuesError.asStateFlow()

    private val _forcedRevealCueIndex = MutableStateFlow<Int?>(null)
    val forcedRevealCueIndex: StateFlow<Int?> = _forcedRevealCueIndex.asStateFlow()

    private val _peekCueIndex = MutableStateFlow<Int?>(null)
    val peekCueIndex: StateFlow<Int?> = _peekCueIndex.asStateFlow()

    private val _expandedKnownCueIndices = MutableStateFlow<Set<Int>>(emptySet())
    val expandedKnownCueIndices: StateFlow<Set<Int>> = _expandedKnownCueIndices.asStateFlow()

    private val _playingPreviewCueIndex = MutableStateFlow<Int?>(null)
    val playingPreviewCueIndex: StateFlow<Int?> = _playingPreviewCueIndex.asStateFlow()

    private val _selectedWordCard = MutableStateFlow<WordCardEntity?>(null)
    val selectedWordCard: StateFlow<WordCardEntity?> = _selectedWordCard.asStateFlow()

    private val _selectedWordCue = MutableStateFlow<ScoredCue?>(null)
    val selectedWordCue: StateFlow<ScoredCue?> = _selectedWordCue.asStateFlow()

    private val _lastSavedClipPath = MutableStateFlow<String?>(null)
    val lastSavedClipPath: StateFlow<String?> = _lastSavedClipPath.asStateFlow()

    private val _undoMutation = MutableStateFlow<UndoWordMutation?>(null)
    val undoMutation: StateFlow<UndoWordMutation?> = _undoMutation.asStateFlow()

    private val _dismissedLookaheadKeys = MutableStateFlow<Set<String>>(emptySet())
    val dismissedLookaheadKeys: StateFlow<Set<String>> = _dismissedLookaheadKeys.asStateFlow()

    private val _missedFeedback = MutableStateFlow<MissedLookaheadFeedback?>(null)
    val missedFeedback: StateFlow<MissedLookaheadFeedback?> = _missedFeedback.asStateFlow()

    private val _explainState = MutableStateFlow(ExplainPanelState())
    val explainState: StateFlow<ExplainPanelState> = _explainState.asStateFlow()

    private var explainStreamJob: Job? = null
    private var previewPulseJob: Job? = null
    private var consecutivePrevSteps = 0
    private var lastRewindTargetIndex: Int? = null
    private var autoReconnectAttempted = false
    private val inFlightSecondaryFetches = HashSet<String>()

    val episodeMeta: StateFlow<LibraryEpisodeEntity?> = combine(
        _episodeId,
        sessionStore.session.flatMapLatest { s ->
            if (s == null) flowOf(emptyList())
            else repository.observeLibraryEpisodes(s.learningLanguage)
        },
    ) { epId, list ->
        list.firstOrNull { it.episodeId == epId }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val deckCards: StateFlow<List<WordCardEntity>> = sessionStore.session
        .flatMapLatest { s ->
            if (s == null) flowOf(emptyList())
            else repository.observeDeckCards(s.learningLanguage)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val rawEpisodeCues: StateFlow<List<EpisodeCueEntity>> = combine(
        _episodeId,
        sessionStore.session,
    ) { epId, sess ->
        epId to (sess?.learningLanguage ?: "ja")
    }.flatMapLatest { (epId, lang) ->
        if (epId.isBlank()) flowOf(emptyList())
        else repository.observeEpisodeCues(epId, lang)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val secondaryTvCues: StateFlow<List<RawTimedCue>> = combine(
        _episodeId,
        sessionStore.tvTranslationLang,
    ) { epId, lang ->
        epId to lang.trim().lowercase().ifEmpty { "en" }
    }.flatMapLatest { (epId, lang) ->
        if (epId.isBlank()) flowOf(emptyList())
        else repository.observeTvOverlayTrack(epId, lang).map { entities ->
            entities.map { RawTimedCue(startMs = it.startMs, endMs = it.endMs, text = it.text) }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val scoredTimeline: StateFlow<List<ScoredCue>> = combine(
        rawEpisodeCues,
        deckCards,
        sessionStore.session,
        maturityThresholdDays,
    ) { cueEntities, cards, sess, thresholdDays ->
        if (cueEntities.isEmpty()) return@combine emptyList()
        val cardsByWord = cards.associateBy { it.word }
        val rawWithTokens = cueEntities.map { entity ->
            RawCueWithTokens(
                cueIndex = entity.cueIndex,
                startMs = entity.startMs,
                endMs = entity.endMs,
                text = entity.text,
                translationEn = entity.translationEn,
                tokens = repository.decodeCueTokens(entity),
            )
        }
        WatchComprehensionEngine.scoreTimeline(
            rawCues = rawWithTokens,
            cardsByWord = cardsByWord,
            userLevel = sess?.userLevel,
            maturityThresholdDays = thresholdDays,
            lang = sess?.learningLanguage ?: "ja",
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Secondary translation cues (English/German/etc.) piecewise cross-correlated onto the primary
     * Japanese cue timestamps so stage translations and mining dialogs match even across Netflix/TV cuts.
     */
    val alignedSecondaryTvCues: StateFlow<List<RawTimedCue>> = combine(
        scoredTimeline,
        secondaryTvCues,
    ) { primary, secondary ->
        if (secondary.isEmpty()) return@combine emptyList()
        if (primary.isEmpty()) return@combine secondary
        SubtitleTrackAligner.alignSecondaryToPrimary(
            primaryCues = primary.map { RawTimedCue(it.startMs, it.endMs, it.text) },
            secondaryCues = secondary,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val justLearnedWords: StateFlow<Set<String>> = deckCards
        .combine(_episodeId) { cards, _ ->
            val now = System.currentTimeMillis()
            val out = HashSet<String>()
            for (c in cards) {
                if (WatchComprehensionEngine.isJustLearnedCandidate(c, now)) {
                    out += c.word
                }
            }
            out
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    init {
        // 1. Chromecast -> WatchCompanion Clock (+ forward authoritative Cast clock to TV X11 overlay!)
        viewModelScope.launch {
            combine(castState, _forceManualClock) { cast, forceManual ->
                cast to forceManual
            }.collect { (cast, forceManual) ->
                val nowElapsed = SystemClock.elapsedRealtime()
                _clockSnapshot.update { prev ->
                    PlaybackClockTransitions.applyCastUpdate(
                        prev = prev,
                        cast = cast,
                        nowElapsedMs = nowElapsed,
                        forceManualMode = forceManual,
                    )
                }
                syncTvEngineWithCastAuthority(cast = cast, forceManual = forceManual)
            }
        }

        // 2. Keep TvSyncEngine's loaded primary + secondary cues refreshed when active for this episode
        viewModelScope.launch {
            combine(
                _episodeId,
                scoredTimeline,
                secondaryTvCues,
                tvSyncState.map { it.active to it.episodeId },
            ) { epId, primary, secondary, (tvActive, tvEpId) ->
                if (tvActive && epId.isNotBlank() && tvEpId == epId && (primary.isNotEmpty() || secondary.isNotEmpty())) {
                    primary to secondary
                } else {
                    null
                }
            }.collect { pair ->
                if (pair != null) {
                    tvSyncEngine.updateLoadedCues(pair.first, pair.second)
                }
            }
        }

        // 3. On-Device TV Voice Sync -> WatchCompanion Clock (when Chromecast is NOT driving)
        viewModelScope.launch {
            combine(tvSyncState, _episodeId, castState, _forceManualClock) { tv, epId, cast, forceManual ->
                val useTvVoiceClock = tv.active &&
                    !tv.usingCastClock &&
                    epId.isNotBlank() &&
                    tv.episodeId == epId &&
                    (tv.phase == TvSyncPhase.LOCKED || tv.phase == TvSyncPhase.PAUSED) &&
                    !forceManual &&
                    !isCastClockAuthoritative(cast, forceManual)
                if (useTvVoiceClock) tv else null
            }.collect { tv ->
                if (tv != null) {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val wantPlaying = tv.phase == TvSyncPhase.LOCKED
                    _clockSnapshot.update { prev ->
                        val curRaw = prev.computeRawVideoMs(nowElapsed)
                        if (prev.mode == ClockSourceMode.LOCAL_MANUAL &&
                            prev.isPlaying == wantPlaying &&
                            prev.subtitleOffsetMs == tv.userOffsetMs &&
                            abs(curRaw - tv.playbackTimeMs) <= 80L
                        ) {
                            prev
                        } else {
                            prev.copy(
                                mode = ClockSourceMode.LOCAL_MANUAL,
                                isPlaying = wantPlaying,
                                anchorRawVideoMs = tv.playbackTimeMs,
                                anchorElapsedMs = nowElapsed,
                                subtitleOffsetMs = tv.userOffsetMs,
                            )
                        }
                    }
                }
            }
        }

        // 4. Keep selectedWordCard reactive when SRS grades update Room
        viewModelScope.launch {
            deckCards.collect { cards ->
                val current = _selectedWordCard.value ?: return@collect
                val updated = cards.firstOrNull { it.word == current.word }
                if (updated != null && updated != current) {
                    _selectedWordCard.value = updated
                    _lastSavedClipPath.value = existingClipPathForCard(updated)
                }
            }
        }
    }

    private fun isCastClockAuthoritative(cast: CastSessionState, forceManual: Boolean): Boolean =
        !forceManual && cast.isConnected && !cast.drmTimeHidden && cast.mediaSessionId != null

    private fun syncTvEngineWithCastAuthority(
        cast: CastSessionState = castState.value,
        forceManual: Boolean = _forceManualClock.value,
    ) {
        val tv = tvSyncState.value
        val epId = _episodeId.value
        if (!tv.active || epId.isBlank() || tv.episodeId != epId) return

        val snap = _clockSnapshot.value
        val nowElapsed = SystemClock.elapsedRealtime()
        if (isCastClockAuthoritative(cast, forceManual)) {
            tvSyncEngine.updateExternalCastClock(
                isCastAuthoritative = true,
                castRawVideoMs = snap.computeRawVideoMs(nowElapsed),
                castIsPlaying = snap.isPlaying,
                castOffsetMs = snap.subtitleOffsetMs,
            )
        } else {
            tvSyncEngine.updateExternalCastClock(
                isCastAuthoritative = false,
                castRawVideoMs = 0L,
                castIsPlaying = false,
                castOffsetMs = snap.subtitleOffsetMs,
            )
        }
    }

    fun bindEpisode(targetEpisodeId: String) {
        if (targetEpisodeId.isBlank()) return
        val changed = _episodeId.value != targetEpisodeId
        _episodeId.value = targetEpisodeId

        if (changed) {
            _forcedRevealCueIndex.value = null
            _peekCueIndex.value = null
            _expandedKnownCueIndices.value = emptySet()
            _playingPreviewCueIndex.value = null
            _selectedWordCard.value = null
            _selectedWordCue.value = null
            _lastSavedClipPath.value = null
            _dismissedLookaheadKeys.value = emptySet()
            _missedFeedback.value = null
            _tvTrackNotice.value = null
            closeExplainPanel(resumePlayback = false)
        }

        viewModelScope.launch {
            repository.supabase.prewarmWatchExplain()
        }

        // Apply saved per-anime subtitle sync offset
        viewModelScope.launch {
            episodeMeta.collect { meta ->
                if (meta != null && meta.episodeId == targetEpisodeId) {
                    val key = offsetScopeKey(meta, targetEpisodeId)
                    val savedOffset = sessionStore.getSubtitleOffsetMs(key)
                    _clockSnapshot.update { PlaybackClockTransitions.withSubtitleOffset(it, savedOffset) }
                }
            }
        }

        if (!autoReconnectAttempted) {
            autoReconnectAttempted = true
            val savedCast = sessionStore.getLastCastDevice()
            if (savedCast != null && castState.value.phase == CastConnectionPhase.DISCONNECTED) {
                connectToCast(savedCast.host, savedCast.port, savedCast.name)
            }
        }

        loadEpisodeCues(forceRefresh = false)

        // Automatically pre-fetch secondary English/translation track in background
        val transLang = sessionStore.tvTranslationLang.value.trim().lowercase().ifEmpty { "en" }
        val learningLang = sessionStore.session.value?.learningLanguage?.trim()?.lowercase() ?: "ja"
        if (transLang != learningLang) {
            fetchSecondaryTvTrackInBackground(targetEpisodeId, transLang, silent = true)
        }

        // If TV Screen Subtitles were already active on another episode, seamlessly switch to this episode
        val activeTv = tvSyncState.value
        if (activeTv.active && activeTv.episodeId != targetEpisodeId && activeTv.overlayTrackMode != TvOverlayTrackMode.OFF) {
            selectTvScreenMode(activeTv.overlayTrackMode)
        } else {
            syncTvEngineWithCastAuthority()
        }
    }

    /**
     * Unified TV Screen Subtitles selector (`Off | Japanese | Smart | English | Both`).
     * Automatically pairs with Chromecast's `0 ms`-drift clock when casting, or falls back to
     * on-device `:8892` TV Voice Sync when watching native TV apps (Netflix/HDMI).
     */
    fun selectTvScreenMode(mode: TvOverlayTrackMode) {
        val epId = _episodeId.value.takeIf { it.isNotBlank() } ?: return
        _tvTrackNotice.value = null

        if (mode == TvOverlayTrackMode.OFF) {
            tvSyncEngine.setOverlayTrackMode(TvOverlayTrackMode.OFF)
            tvSyncEngine.stopSync()
            return
        }

        tvSyncEngine.setOverlayTrackMode(mode)

        viewModelScope.launch {
            val primary = if (scoredTimeline.value.isNotEmpty()) {
                scoredTimeline.value
            } else {
                _tvTrackLoading.value = true
                val res = repository.ensureEpisodeCuesLoaded(epId)
                _tvTrackLoading.value = false
                res.onFailure { err ->
                    _tvTrackNotice.value = err.message ?: "Load episode subtitles first to display on TV."
                    return@launch
                }
                scoredTimeline.first { it.isNotEmpty() }
            }

            val transLang = sessionStore.tvTranslationLang.value.trim().lowercase().ifEmpty { "en" }
            val secondary = if (secondaryTvCues.value.isNotEmpty()) {
                secondaryTvCues.value
            } else {
                repository.getCachedTvOverlayTrack(epId, transLang)
            }

            val meta = episodeMeta.value
            val title = meta?.let { "${it.animeTitle} · Ep ${it.episodeNumber}" } ?: "Watch Companion"

            tvSyncEngine.startOrUpdateSession(
                episodeId = epId,
                animeId = meta?.animeId,
                episodeTitle = title,
                scoredCues = primary,
                secondaryCues = secondary,
                initialOffsetMs = _clockSnapshot.value.subtitleOffsetMs,
                startForegroundService = true,
            )
            syncTvEngineWithCastAuthority()

            val learningLang = sessionStore.session.value?.learningLanguage?.trim()?.lowercase() ?: "ja"
            if (secondary.isEmpty() && transLang != learningLang) {
                val explicit = mode == TvOverlayTrackMode.TRANSLATION || mode == TvOverlayTrackMode.DUAL
                fetchSecondaryTvTrackInBackground(epId, transLang, silent = !explicit)
            }
        }
    }

    fun resyncTvVoice() {
        tvSyncEngine.resync()
    }

    fun triggerTvAiLockNow() {
        tvSyncEngine.triggerAiLockNow()
    }

    private fun fetchSecondaryTvTrackInBackground(
        episodeId: String,
        transLang: String,
        silent: Boolean,
    ) {
        val normLang = transLang.trim().lowercase().ifEmpty { "en" }
        val fetchKey = "$episodeId:$normLang"
        viewModelScope.launch {
            if (repository.getCachedTvOverlayTrack(episodeId, normLang).isNotEmpty()) return@launch
            synchronized(inFlightSecondaryFetches) {
                if (!inFlightSecondaryFetches.add(fetchKey)) return@launch
            }
            try {
                _tvTrackLoading.value = true
                val res = repository.loadOrFetchTvOverlayTrack(episodeId, normLang)
                res.onFailure {
                    if (!silent) {
                        _tvTrackNotice.value =
                            "Couldn't auto-find ${normLang.uppercase()} subtitles — tap \"Load .srt\" to import."
                    }
                }
            } finally {
                synchronized(inFlightSecondaryFetches) {
                    inFlightSecondaryFetches.remove(fetchKey)
                    _tvTrackLoading.value = inFlightSecondaryFetches.isNotEmpty()
                }
            }
        }
    }

    fun importSecondaryTvSubtitleFile(subtitleText: String) {
        val epId = _episodeId.value.takeIf { it.isNotBlank() } ?: return
        val transLang = sessionStore.tvTranslationLang.value
        viewModelScope.launch {
            _tvTrackLoading.value = true
            _tvTrackNotice.value = null
            val res = repository.importCustomTvOverlayTrack(epId, transLang, subtitleText)
            _tvTrackLoading.value = false
            res.onFailure { err ->
                _tvTrackNotice.value = err.message ?: "Couldn't parse TV translation subtitle file."
            }
        }
    }

    fun loadEpisodeCues(forceRefresh: Boolean = false) {
        val epId = _episodeId.value.takeIf { it.isNotBlank() } ?: return
        if (_loadingCues.value) return
        viewModelScope.launch {
            _loadingCues.value = true
            _cuesError.value = null
            try {
                repository.ensureEpisodeCuesLoaded(epId, forceRefresh = forceRefresh)
                    .onFailure { err ->
                        _cuesError.value = err.message ?: "Couldn't load episode subtitle timeline."
                    }
            } finally {
                _loadingCues.value = false
            }
        }
    }

    fun importLocalSubtitles(subtitleText: String) {
        val epId = _episodeId.value.takeIf { it.isNotBlank() } ?: return
        viewModelScope.launch {
            _loadingCues.value = true
            _cuesError.value = null
            try {
                repository.importLocalSubtitleTimeline(epId, subtitleText)
                    .onFailure { err ->
                        _cuesError.value = err.message ?: "Couldn't parse subtitle file."
                    }
            } finally {
                _loadingCues.value = false
            }
        }
    }

    fun startCastDiscovery() {
        castDiscovery.startDiscovery()
    }

    fun stopCastDiscovery() {
        castDiscovery.stopDiscovery()
    }

    fun connectToCast(host: String, port: Int = 8009, friendlyName: String = host) {
        val trimmedHost = host.trim()
        if (trimmedHost.isEmpty()) return
        _forceManualClock.value = false
        sessionStore.saveLastCastDevice(SavedCastDevice(host = trimmedHost, port = port, name = friendlyName))
        castClient.connect(host = trimmedHost, port = port, deviceName = friendlyName)
    }

    fun disconnectCast() {
        castClient.disconnect()
    }

    fun setForceManualClock(manual: Boolean) {
        _forceManualClock.value = manual
        val nowElapsed = SystemClock.elapsedRealtime()
        if (manual) {
            _clockSnapshot.update { prev ->
                val curRaw = prev.computeRawVideoMs(nowElapsed)
                prev.copy(
                    mode = ClockSourceMode.LOCAL_MANUAL,
                    anchorRawVideoMs = curRaw,
                    anchorElapsedMs = nowElapsed,
                )
            }
        } else {
            _clockSnapshot.update { prev ->
                PlaybackClockTransitions.applyCastUpdate(
                    prev = prev,
                    cast = castState.value,
                    nowElapsedMs = nowElapsed,
                    forceManualMode = false,
                )
            }
        }
        syncTvEngineWithCastAuthority(forceManual = manual)
    }

    fun setMaturityThresholdDays(days: Int) {
        sessionStore.setWatchMaturityDays(days)
    }

    fun nudgeSubtitleOffset(deltaMs: Long) {
        val nextOffset = (_clockSnapshot.value.subtitleOffsetMs + deltaMs).coerceIn(-600_000L, 600_000L)
        applySubtitleOffset(nextOffset)
    }

    fun resetSubtitleOffset() {
        applySubtitleOffset(0L)
    }

    private fun applySubtitleOffset(offsetMs: Long) {
        _clockSnapshot.update { PlaybackClockTransitions.withSubtitleOffset(it, offsetMs) }
        val key = offsetScopeKey(episodeMeta.value, _episodeId.value)
        sessionStore.setSubtitleOffsetMs(key, offsetMs)
        sessionStore.setTvSyncOffsetMs(key, offsetMs)
        if (tvSyncState.value.active && tvSyncState.value.episodeId == _episodeId.value) {
            tvSyncEngine.setUserOffsetDirectMs(offsetMs)
            syncTvEngineWithCastAuthority()
        }
    }

    /**
     * Explicit "Sync Here" on any line in the Episode Transcript modal:
     * - When synced to live Chromecast, locks `subtitleOffsetMs` so the TV's current timestamp
     *   immediately matches [cue.startMs].
     * - When synced via On-Device TV Voice Sync, locks `TvSyncEngine` directly to [cue.startMs].
     * - When using Manual Local Clock, jumps the manual clock straight to [cue.startMs] and plays.
     */
    fun syncToCueLine(cue: ScoredCue) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val snap = _clockSnapshot.value
        val tv = tvSyncState.value
        val isTvVoiceDriving = tv.active &&
            tv.episodeId == _episodeId.value &&
            !tv.usingCastClock &&
            !_forceManualClock.value

        when {
            snap.mode == ClockSourceMode.CAST_LIVE && !_forceManualClock.value && castState.value.isConnected -> {
                val newOffset = PlaybackClockTransitions.computeOffsetToAlignCue(snap, cue.startMs, nowElapsed)
                applySubtitleOffset(newOffset)
            }
            isTvVoiceDriving -> {
                tvSyncEngine.manualLockToCueStartMs(cue.startMs)
            }
            else -> {
                val rawTarget = (cue.startMs - snap.subtitleOffsetMs).coerceAtLeast(0L)
                _clockSnapshot.update {
                    PlaybackClockTransitions.seekRawVideoMs(
                        prev = it,
                        targetRawVideoMs = rawTarget,
                        nowElapsedMs = nowElapsed,
                        resumePlay = true,
                    )
                }
            }
        }
    }

    fun togglePlayPause() {
        val tv = tvSyncState.value
        val isTvVoiceDriving = tv.active &&
            tv.episodeId == _episodeId.value &&
            !tv.usingCastClock &&
            !_forceManualClock.value &&
            !castState.value.canControlMedia
        if (isTvVoiceDriving) {
            // TV playback is controlled by the physical TV remote; avoid desyncing the voice-locked clock
            return
        }

        val nowElapsed = SystemClock.elapsedRealtime()
        val snap = _clockSnapshot.value
        val nextPlaying = !snap.isPlaying
        _clockSnapshot.update { prev ->
            prev.copy(
                anchorRawVideoMs = prev.computeRawVideoMs(nowElapsed),
                anchorElapsedMs = nowElapsed,
                isPlaying = nextPlaying,
            )
        }
        syncTvEngineWithCastAuthority()
        if (!_forceManualClock.value && castState.value.canControlMedia) {
            viewModelScope.launch {
                if (nextPlaying) castClient.play() else castClient.pause()
            }
        }
    }

    fun pausePlaybackImmediate() {
        val tv = tvSyncState.value
        val isTvVoiceDriving = tv.active &&
            tv.episodeId == _episodeId.value &&
            !tv.usingCastClock &&
            !_forceManualClock.value &&
            !castState.value.canControlMedia
        if (isTvVoiceDriving) return

        val nowElapsed = SystemClock.elapsedRealtime()
        val wasPlaying = _clockSnapshot.value.isPlaying
        _clockSnapshot.update { prev ->
            prev.copy(
                anchorRawVideoMs = prev.computeRawVideoMs(nowElapsed),
                anchorElapsedMs = nowElapsed,
                isPlaying = false,
            )
        }
        syncTvEngineWithCastAuthority()
        if (!_forceManualClock.value &&
            castState.value.canControlMedia &&
            (wasPlaying || castState.value.playerState == "PLAYING" || castState.value.playerState == "BUFFERING")
        ) {
            viewModelScope.launch { castClient.pause() }
        }
    }

    fun resumePlaybackImmediate() {
        val tv = tvSyncState.value
        val isTvVoiceDriving = tv.active &&
            tv.episodeId == _episodeId.value &&
            !tv.usingCastClock &&
            !_forceManualClock.value &&
            !castState.value.canControlMedia
        if (isTvVoiceDriving) return

        val nowElapsed = SystemClock.elapsedRealtime()
        _clockSnapshot.update { prev ->
            prev.copy(
                anchorRawVideoMs = prev.computeRawVideoMs(nowElapsed),
                anchorElapsedMs = nowElapsed,
                isPlaying = true,
            )
        }
        syncTvEngineWithCastAuthority()
        if (!_forceManualClock.value && castState.value.canControlMedia) {
            viewModelScope.launch { castClient.play() }
        }
    }

    fun seekToRawVideoMs(targetRawMs: Long, resumePlay: Boolean? = null) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val clamped = targetRawMs.coerceAtLeast(0L)
        _clockSnapshot.update { prev ->
            PlaybackClockTransitions.seekRawVideoMs(
                prev = prev,
                targetRawVideoMs = clamped,
                nowElapsedMs = nowElapsed,
                resumePlay = resumePlay,
            )
        }
        syncTvEngineWithCastAuthority()
        if (!_forceManualClock.value && castState.value.canControlMedia) {
            viewModelScope.launch {
                castClient.seek(
                    positionSeconds = clamped / 1000.0,
                    resumePlay = resumePlay ?: true,
                )
            }
        }
    }

    fun onPlaybackFrameTick(effectiveCueMs: Long) {
        val cues = scoredTimeline.value
        val forcedIdx = _forcedRevealCueIndex.value
        if (forcedIdx != null && _selectedWordCard.value == null && !_explainState.value.isOpen) {
            val cue = cues.getOrNull(forcedIdx)
            val tvVoiceOnly = tvSyncState.value.active &&
                tvSyncState.value.episodeId == _episodeId.value &&
                !tvSyncState.value.usingCastClock &&
                !castState.value.canControlMedia
            // When inspecting a previous line during native TV Voice Sync (without Cast seek), hold it for
            // the user until they tap the stage or 6s after the current live line moves on.
            val holdPastEndMs = if (tvVoiceOnly) 6_000L else 1_200L
            if (cue == null || (effectiveCueMs > cue.endMs + holdPastEndMs && !tvVoiceOnly)) {
                _forcedRevealCueIndex.value = null
                consecutivePrevSteps = 0
                lastRewindTargetIndex = null
            }
        }

        val peekIdx = _peekCueIndex.value
        if (peekIdx != null && _selectedWordCard.value == null) {
            val cue = cues.getOrNull(peekIdx)
            val activeIdx = WatchComprehensionEngine.findActiveDisplayCueIndex(cues, effectiveCueMs)
            if (cue == null || (activeIdx >= 0 && activeIdx != peekIdx && effectiveCueMs > cue.endMs + 1_200L)) {
                _peekCueIndex.value = null
            }
        }
    }

    fun toggleStagePeek(effectiveCueMs: Long) {
        if (_forcedRevealCueIndex.value != null &&
            !castState.value.canControlMedia &&
            tvSyncState.value.active &&
            !tvSyncState.value.usingCastClock
        ) {
            _forcedRevealCueIndex.value = null
            consecutivePrevSteps = 0
            lastRewindTargetIndex = null
            return
        }
        if (_peekCueIndex.value != null) {
            _peekCueIndex.value = null
            return
        }
        val cues = scoredTimeline.value
        val idx = WatchComprehensionEngine.findMostRecentOrActiveCueIndex(cues, effectiveCueMs)
        if (idx >= 0) {
            _peekCueIndex.value = idx
        }
    }

    fun replayCurrentOrLastLine(effectiveCueMs: Long) {
        consecutivePrevSteps = 0
        rewindToLine(effectiveCueMs, stepBack = 0)
    }

    fun replayPreviousLine(effectiveCueMs: Long) {
        val cues = scoredTimeline.value
        if (cues.isEmpty()) return
        val lastIdx = lastRewindTargetIndex
        val targetIdx = if (lastIdx != null && _forcedRevealCueIndex.value == lastIdx) {
            (lastIdx - 1).coerceAtLeast(0)
        } else {
            consecutivePrevSteps++
            WatchComprehensionEngine.selectReplayTargetCueIndex(
                cues = cues,
                timeMs = effectiveCueMs,
                stepBackCount = consecutivePrevSteps,
            )
        }
        executeRewindToCueIndex(targetIdx)
    }

    private fun rewindToLine(effectiveCueMs: Long, stepBack: Int) {
        val cues = scoredTimeline.value
        if (cues.isEmpty()) return
        val targetIdx = WatchComprehensionEngine.selectReplayTargetCueIndex(
            cues = cues,
            timeMs = effectiveCueMs,
            stepBackCount = stepBack,
        )
        executeRewindToCueIndex(targetIdx)
    }

    private fun executeRewindToCueIndex(targetIdx: Int) {
        val cues = scoredTimeline.value
        val targetCue = cues.getOrNull(targetIdx) ?: return
        lastRewindTargetIndex = targetIdx
        _forcedRevealCueIndex.value = targetIdx
        _peekCueIndex.value = null
        _selectedWordCard.value = null
        _selectedWordCue.value = null

        // Only seek the clock when Chromecast can actually seek the TV video (or in pure local manual mode).
        // When watching native TV apps via On-Device Voice Sync, force-reveal the line on stage without
        // desyncing the live TV subtitle clock!
        val isTvVoiceDriving = tvSyncState.value.active &&
            tvSyncState.value.episodeId == _episodeId.value &&
            !tvSyncState.value.usingCastClock &&
            !_forceManualClock.value &&
            !castState.value.canControlMedia
        if (!isTvVoiceDriving) {
            val rawSeekMs = WatchComprehensionEngine.computeReplaySeekRawVideoMs(
                cueStartMs = targetCue.startMs,
                subtitleOffsetMs = _clockSnapshot.value.subtitleOffsetMs,
            )
            seekToRawVideoMs(rawSeekMs, resumePlay = true)
        }
    }

    fun gradeLookahead(alert: LookaheadAlert, caught: Boolean) {
        _dismissedLookaheadKeys.update { it + alert.eventKey }
        if (!caught) {
            _missedFeedback.value = MissedLookaheadFeedback(
                word = alert.word,
                reading = alert.reading,
                meaning = alert.meaning,
            )
        } else {
            _missedFeedback.value = null
        }
        viewModelScope.launch {
            val prev = repository.gradeCardOptimistic(alert.card, remembered = caught)
            _undoMutation.value = UndoWordMutation(
                card = alert.card,
                previousSnapshot = prev,
                label = if (caught) "Marked \"${alert.word}\" caught" else "Re-queued \"${alert.word}\" (4h)",
            )
        }
    }

    fun clearMissedFeedback() {
        _missedFeedback.value = null
    }

    fun openWordPopover(token: CueWordToken, cue: ScoredCue? = null, pausePlayback: Boolean = false) {
        if (pausePlayback) {
            pausePlaybackImmediate()
        }
        _selectedWordCard.value = token.card
        _selectedWordCue.value = cue
        _lastSavedClipPath.value = existingClipPathForCard(token.card)
    }

    fun openWordCardDirect(card: WordCardEntity, cue: ScoredCue? = null) {
        _selectedWordCard.value = card
        _selectedWordCue.value = cue
        _lastSavedClipPath.value = existingClipPathForCard(card)
    }

    fun dismissWordPopover() {
        _selectedWordCard.value = null
        _selectedWordCue.value = null
        _lastSavedClipPath.value = null
    }

    fun canAttachLiveTvAudio(cue: ScoredCue?): Boolean {
        if (cue == null) return false
        return tvSyncEngine.isCueAvailableInAudioBuffer(
            episodeId = _episodeId.value,
            cueStartMs = cue.startMs,
            cueEndMs = cue.endMs,
        )
    }

    private fun existingClipPathForCard(card: WordCardEntity): String? =
        repository.decodeContexts(card)
            .firstOrNull { !it.audioClipPath.isNullOrBlank() && File(it.audioClipPath).exists() }
            ?.audioClipPath

    fun markForgotInTatani(
        card: WordCardEntity,
        cue: ScoredCue? = null,
        includeTvAudio: Boolean = false,
    ) {
        val epId = _episodeId.value
        val meta = episodeMeta.value
        val alignedSec = alignedSecondaryTvCues.value
        viewModelScope.launch {
            if (cue != null && epId.isNotBlank()) {
                val wavFile = if (includeTvAudio) {
                    tvSyncEngine.captureCueAudioClipToFile(
                        word = card.word,
                        episodeId = epId,
                        cueStartMs = cue.startMs,
                        cueEndMs = cue.endMs,
                    )
                } else {
                    null
                }
                val fallbackEn = cue.translationEn.ifBlank {
                    findAlignedTranslationForCue(cue, alignedSec).orEmpty()
                }
                val prev = repository.mineWordWithTvClipOptimistic(
                    card = card,
                    cueText = cue.text,
                    cueTranslationEn = fallbackEn,
                    episodeId = epId,
                    animeTitle = meta?.animeTitle ?: card.animeTitle,
                    episodeNumber = meta?.episodeNumber ?: card.episodeNumber,
                    audioClipPath = wavFile?.absolutePath,
                )
                if (wavFile != null) {
                    _lastSavedClipPath.value = wavFile.absolutePath
                }
                _undoMutation.value = UndoWordMutation(
                    card = card,
                    previousSnapshot = prev,
                    label = if (wavFile != null) {
                        "Saved \"${card.word}\" + TV Audio Clip (4h)"
                    } else {
                        "Re-queued \"${card.word}\" for 4h SRS review"
                    },
                )
            } else {
                val prev = repository.markForgotInWatchOptimistic(card)
                _undoMutation.value = UndoWordMutation(
                    card = card,
                    previousSnapshot = prev,
                    label = "Re-queued \"${card.word}\" for 4h SRS review",
                )
            }
        }
    }

    private fun findAlignedTranslationForCue(cue: ScoredCue, alignedSec: List<RawTimedCue>): String? {
        if (alignedSec.isEmpty()) return null
        var best: RawTimedCue? = null
        var bestOverlap = Long.MIN_VALUE
        for (sec in alignedSec) {
            if (sec.startMs > cue.endMs + 700L) break
            if (sec.endMs < cue.startMs - 700L) continue
            val overlap = minOf(cue.endMs, sec.endMs) - maxOf(cue.startMs, sec.startMs)
            if (overlap > bestOverlap && overlap >= -500L) {
                bestOverlap = overlap
                best = sec
            }
        }
        return best?.text
    }

    fun markKnownInTatani(card: WordCardEntity) {
        viewModelScope.launch {
            val prev = repository.markPriorKnownOptimistic(card)
            _undoMutation.value = UndoWordMutation(
                card = card,
                previousSnapshot = prev,
                label = "Marked \"${card.word}\" known",
            )
        }
    }

    fun setAutoPauseTv(enabled: Boolean) {
        sessionStore.setWatchAutoPauseTv(enabled)
    }

    fun toggleKnownCueExpanded(cueIndex: Int) {
        _expandedKnownCueIndices.update { prev ->
            if (cueIndex in prev) prev - cueIndex else prev + cueIndex
        }
    }

    /**
     * Replays [cue]'s actual spoken dialogue from the rolling 60-second TV audio buffer right on
     * the phone (without pausing or rewinding the TV!), falling back to TTS if TV audio isn't buffered.
     */
    fun playLineAudioOnPhone(cue: ScoredCue) {
        val epId = _episodeId.value
        val previewFile = if (epId.isNotBlank()) {
            tvSyncEngine.captureTemporaryCuePreviewFile(
                episodeId = epId,
                cueStartMs = cue.startMs,
                cueEndMs = cue.endMs,
            )
        } else {
            null
        }
        if (previewFile != null) {
            clipAudioPlayer.playFile(previewFile.absolutePath)
        } else {
            tts.speak(cue.text, sessionStore.session.value?.learningLanguage ?: "ja")
        }

        previewPulseJob?.cancel()
        _playingPreviewCueIndex.value = cue.cueIndex
        previewPulseJob = viewModelScope.launch {
            val durMs = (cue.endMs - cue.startMs + 600L).coerceIn(1_200L, 6_000L)
            delay(durMs)
            if (_playingPreviewCueIndex.value == cue.cueIndex) {
                _playingPreviewCueIndex.value = null
            }
        }
    }

    fun quickLearnWordFromCue(token: CueWordToken, cue: ScoredCue) {
        val attachAudio = canAttachLiveTvAudio(cue)
        markForgotInTatani(
            card = token.card,
            cue = cue,
            includeTvAudio = attachAudio,
        )
    }

    fun undoLastWordMutation() {
        val pending = _undoMutation.value ?: return
        _undoMutation.value = null
        viewModelScope.launch {
            repository.restoreSnapshotOptimistic(pending.card, pending.previousSnapshot)
        }
    }

    fun dismissUndoBanner() {
        _undoMutation.value = null
    }

    /**
     * Two-tier (<1s perceived latency) Explanation:
     * - Tier 1 (0 ms synchronous): Pauses Chromecast (only when [autoPauseTv] is ON!) & populates
     *   the Explain panel with the 3-line dialogue context + preloaded word glosses on Frame 1.
     * - Tier 2 (~400-600 ms streaming): Streams 2-3 concise Flash-Lite bullets skipping known words.
     */
    fun triggerExplain(
        effectiveCueMs: Long,
        customQuestion: String? = null,
        targetCueIndex: Int? = null,
    ) {
        speech.cancel()
        if (autoPauseTv.value) {
            pausePlaybackImmediate()
        }

        val cues = scoredTimeline.value
        if (cues.isEmpty()) return

        val existingContext = _explainState.value.contextCues
        val contextCues = when {
            targetCueIndex != null && targetCueIndex in cues.indices -> {
                val startIdx = (targetCueIndex - 2).coerceAtLeast(0)
                cues.subList(startIdx, targetCueIndex + 1)
            }
            !customQuestion.isNullOrBlank() && _explainState.value.isOpen && existingContext.isNotEmpty() -> {
                existingContext
            }
            else -> {
                val endIdx = WatchComprehensionEngine.findMostRecentOrActiveCueIndex(cues, effectiveCueMs)
                    .coerceAtLeast(0)
                val startIdx = (endIdx - 2).coerceAtLeast(0)
                cues.subList(startIdx, endIdx + 1)
            }
        }
        val target = contextCues.lastOrNull() ?: return

        // Tier 1: Immediate 0 ms UI state emission
        _explainState.value = ExplainPanelState(
            isOpen = true,
            contextCues = contextCues,
            targetCue = target,
            aiStreamText = "",
            isStreaming = true,
            streamError = null,
            askedQuestion = customQuestion?.trim()?.takeIf { it.isNotEmpty() },
        )

        // Tier 2: Parallel SSE stream
        val knownWords = LinkedHashSet<String>()
        val unknownByWord = LinkedHashMap<String, WatchExplainUnknownWordDto>()
        for (cue in contextCues) {
            for (tok in cue.tokens) {
                if (tok.familiarity == WordFamiliarity.MATURE) {
                    knownWords += tok.word
                } else {
                    unknownByWord.putIfAbsent(
                        tok.word,
                        WatchExplainUnknownWordDto(
                            word = tok.word,
                            reading = tok.card.reading,
                            meaning = tok.shortGloss.ifBlank { tok.fullMeaning },
                        )
                    )
                }
            }
        }
        knownWords.removeAll(unknownByWord.keys)

        val sess = sessionStore.session.value
        val meta = episodeMeta.value
        val req = WatchExplainRequestDto(
            lines = contextCues.mapIndexed { idx, c ->
                WatchExplainLineDto(
                    text = c.text,
                    isTarget = idx == contextCues.lastIndex,
                )
            },
            knownWords = knownWords.take(50),
            unknownWords = unknownByWord.values.take(25),
            question = customQuestion?.trim()?.takeIf { it.isNotEmpty() },
            animeTitle = meta?.animeTitle.orEmpty(),
            episodeNumber = meta?.episodeNumber,
            learningLanguage = sess?.learningLanguage ?: "ja",
            uiLanguage = "en",
            userLevel = sess?.userLevel ?: "none",
        )

        explainStreamJob?.cancel()
        explainStreamJob = viewModelScope.launch {
            try {
                repository.supabase.streamWatchExplain(req).collect { delta ->
                    _explainState.update { st ->
                        st.copy(aiStreamText = st.aiStreamText + delta)
                    }
                }
                _explainState.update { it.copy(isStreaming = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                _explainState.update {
                    it.copy(
                        isStreaming = false,
                        streamError = e.message ?: "Offline — showing local Tatani glosses above.",
                    )
                }
            }
        }
    }

    /**
     * 1-tap Push-to-Talk voice follow-up:
     * - First tap pauses Chromecast (if [autoPauseTv] is ON), opens context lines immediately,
     *   and starts on-device `SpeechRecognizer`.
     * - Automatic silence detection (or a second tap) submits the transcribed question to `watch-explain`.
     */
    fun onVoiceQuestionButtonTapped(effectiveCueMs: Long) {
        if (voicePhase.value == VoiceInputPhase.LISTENING) {
            speech.finishListeningAndSubmit()
            return
        }

        if (autoPauseTv.value) {
            pausePlaybackImmediate()
        }
        explainStreamJob?.cancel()

        val cues = scoredTimeline.value
        if (cues.isNotEmpty() && !_explainState.value.isOpen) {
            val endIdx = WatchComprehensionEngine.findMostRecentOrActiveCueIndex(cues, effectiveCueMs)
                .coerceAtLeast(0)
            val startIdx = (endIdx - 2).coerceAtLeast(0)
            val slice = cues.subList(startIdx, endIdx + 1)
            _explainState.value = ExplainPanelState(
                isOpen = true,
                contextCues = slice,
                targetCue = slice.lastOrNull(),
                aiStreamText = "",
                isStreaming = false,
            )
        }

        val anchorTimeMs = effectiveCueMs
        speech.startListening { transcript ->
            triggerExplain(anchorTimeMs, customQuestion = transcript)
        }
    }

    fun closeExplainPanel(resumePlayback: Boolean) {
        explainStreamJob?.cancel()
        explainStreamJob = null
        speech.cancel()
        _explainState.value = ExplainPanelState(isOpen = false)
        if (resumePlayback) {
            resumePlaybackImmediate()
        }
    }

    private fun offsetScopeKey(meta: LibraryEpisodeEntity?, fallbackEpId: String): String =
        meta?.animeId?.takeIf { it.isNotBlank() } ?: fallbackEpId

    override fun onCleared() {
        super.onCleared()
        explainStreamJob?.cancel()
        previewPulseJob?.cancel()
        castDiscovery.stopDiscovery()
        castClient.disconnect()
        speech.shutdown()
        tts.shutdown()
    }
}
