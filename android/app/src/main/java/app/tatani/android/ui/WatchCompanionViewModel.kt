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
import app.tatani.android.tvsync.TvSyncPhase
import app.tatani.android.watch.CueWordToken
import app.tatani.android.watch.LookaheadAlert
import app.tatani.android.watch.RawCueWithTokens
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    val tts = JapaneseTtsManager(application)
    val castDiscovery = CastDiscoveryManager(application)
    val castClient = CastV2Client()
    val speech = SpeechRecognizerManager(application)

    private val _episodeId = MutableStateFlow("")
    val episodeId: StateFlow<String> = _episodeId.asStateFlow()

    val castState: StateFlow<CastSessionState> = castClient.state
    val discoveredDevices: StateFlow<List<CastLanDevice>> = castDiscovery.devices
    val castScanning: StateFlow<Boolean> = castDiscovery.scanning
    val maturityThresholdDays: StateFlow<Int> = sessionStore.watchMaturityDays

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

    private val _selectedWordCard = MutableStateFlow<WordCardEntity?>(null)
    val selectedWordCard: StateFlow<WordCardEntity?> = _selectedWordCard.asStateFlow()

    private val _undoMutation = MutableStateFlow<UndoWordMutation?>(null)
    val undoMutation: StateFlow<UndoWordMutation?> = _undoMutation.asStateFlow()

    private val _dismissedLookaheadKeys = MutableStateFlow<Set<String>>(emptySet())
    val dismissedLookaheadKeys: StateFlow<Set<String>> = _dismissedLookaheadKeys.asStateFlow()

    private val _missedFeedback = MutableStateFlow<MissedLookaheadFeedback?>(null)
    val missedFeedback: StateFlow<MissedLookaheadFeedback?> = _missedFeedback.asStateFlow()

    private val _explainState = MutableStateFlow(ExplainPanelState())
    val explainState: StateFlow<ExplainPanelState> = _explainState.asStateFlow()

    private var explainStreamJob: Job? = null
    private var consecutivePrevSteps = 0
    private var lastRewindTargetIndex: Int? = null
    private var autoReconnectAttempted = false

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
            }
        }

        // Bridge Samsung TV Live Sync audio clock when active for this episode without Cast
        viewModelScope.launch {
            combine(app.tvSyncEngine.state, _episodeId, castState, _forceManualClock) { tv, epId, cast, forceManual ->
                val useTvClock = tv.active &&
                    epId.isNotBlank() &&
                    tv.episodeId == epId &&
                    (tv.phase == TvSyncPhase.LOCKED || tv.phase == TvSyncPhase.PAUSED) &&
                    !forceManual &&
                    (!cast.isConnected || cast.drmTimeHidden || cast.mediaSessionId == null)
                if (useTvClock) tv else null
            }.collect { tv ->
                if (tv != null) {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    _clockSnapshot.update { prev ->
                        prev.copy(
                            mode = ClockSourceMode.LOCAL_MANUAL,
                            isPlaying = tv.phase == TvSyncPhase.LOCKED,
                            anchorRawVideoMs = tv.playbackTimeMs,
                            anchorElapsedMs = nowElapsed,
                            subtitleOffsetMs = tv.userOffsetMs,
                        )
                    }
                }
            }
        }

        // Keep selectedWordCard reactive when SRS grades update Room
        viewModelScope.launch {
            deckCards.collect { cards ->
                val current = _selectedWordCard.value ?: return@collect
                val updated = cards.firstOrNull { it.word == current.word }
                if (updated != null && updated != current) {
                    _selectedWordCard.value = updated
                }
            }
        }
    }

    fun bindEpisode(targetEpisodeId: String) {
        if (targetEpisodeId.isBlank()) return
        val changed = _episodeId.value != targetEpisodeId
        _episodeId.value = targetEpisodeId

        if (changed) {
            _forcedRevealCueIndex.value = null
            _peekCueIndex.value = null
            _selectedWordCard.value = null
            _dismissedLookaheadKeys.value = emptySet()
            _missedFeedback.value = null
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
    }

    /**
     * 1-tap "Sync Here" on any line in the episode transcript:
     * - When synced to live Chromecast, locks `subtitleOffsetMs` so the TV's current timestamp
     *   immediately matches [cue.startMs].
     * - When using Manual Local Clock, jumps the manual clock straight to [cue.startMs] and plays.
     */
    fun syncToCueLine(cue: ScoredCue) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val snap = _clockSnapshot.value
        if (snap.mode == ClockSourceMode.CAST_LIVE && !_forceManualClock.value && castState.value.isConnected) {
            val newOffset = PlaybackClockTransitions.computeOffsetToAlignCue(snap, cue.startMs, nowElapsed)
            applySubtitleOffset(newOffset)
        } else {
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

    fun togglePlayPause() {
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
        if (!_forceManualClock.value && castState.value.canControlMedia) {
            viewModelScope.launch {
                if (nextPlaying) castClient.play() else castClient.pause()
            }
        }
    }

    fun pausePlaybackImmediate() {
        val nowElapsed = SystemClock.elapsedRealtime()
        val wasPlaying = _clockSnapshot.value.isPlaying
        _clockSnapshot.update { prev ->
            prev.copy(
                anchorRawVideoMs = prev.computeRawVideoMs(nowElapsed),
                anchorElapsedMs = nowElapsed,
                isPlaying = false,
            )
        }
        if (!_forceManualClock.value &&
            castState.value.canControlMedia &&
            (wasPlaying || castState.value.playerState == "PLAYING" || castState.value.playerState == "BUFFERING")
        ) {
            viewModelScope.launch { castClient.pause() }
        }
    }

    fun resumePlaybackImmediate() {
        val nowElapsed = SystemClock.elapsedRealtime()
        _clockSnapshot.update { prev ->
            prev.copy(
                anchorRawVideoMs = prev.computeRawVideoMs(nowElapsed),
                anchorElapsedMs = nowElapsed,
                isPlaying = true,
            )
        }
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
            if (cue == null || effectiveCueMs > cue.endMs + 450L) {
                _forcedRevealCueIndex.value = null
                consecutivePrevSteps = 0
                lastRewindTargetIndex = null
            }
        }

        val peekIdx = _peekCueIndex.value
        if (peekIdx != null && _selectedWordCard.value == null) {
            val cue = cues.getOrNull(peekIdx)
            val activeIdx = WatchComprehensionEngine.findActiveCueIndex(cues, effectiveCueMs)
            if (cue == null || (activeIdx >= 0 && activeIdx != peekIdx && effectiveCueMs > cue.endMs + 300L)) {
                _peekCueIndex.value = null
            }
        }
    }

    fun toggleStagePeek(effectiveCueMs: Long) {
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

        val rawSeekMs = WatchComprehensionEngine.computeReplaySeekRawVideoMs(
            cueStartMs = targetCue.startMs,
            subtitleOffsetMs = _clockSnapshot.value.subtitleOffsetMs,
        )
        seekToRawVideoMs(rawSeekMs, resumePlay = true)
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

    fun openWordPopover(token: CueWordToken, pausePlayback: Boolean = false) {
        if (pausePlayback) {
            pausePlaybackImmediate()
        }
        _selectedWordCard.value = token.card
    }

    fun openWordCardDirect(card: WordCardEntity) {
        _selectedWordCard.value = card
    }

    fun dismissWordPopover() {
        _selectedWordCard.value = null
    }

    fun markForgotInTatani(card: WordCardEntity) {
        viewModelScope.launch {
            val prev = repository.markForgotInWatchOptimistic(card)
            _undoMutation.value = UndoWordMutation(
                card = card,
                previousSnapshot = prev,
                label = "Re-queued \"${card.word}\" for 4h SRS review",
            )
        }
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
     * - Tier 1 (0 ms synchronous): Pauses Chromecast & populates the Explain panel with the last
     *   3 dialogue lines + preloaded word glosses/translations from memory on Frame 1.
     * - Tier 2 (~400-600 ms streaming): Streams 2-3 concise Flash-Lite bullets skipping known words.
     */
    fun triggerExplain(effectiveCueMs: Long, customQuestion: String? = null) {
        speech.cancel()
        pausePlaybackImmediate()

        val cues = scoredTimeline.value
        if (cues.isEmpty()) return

        val existingContext = _explainState.value.contextCues
        val contextCues = if (!customQuestion.isNullOrBlank() && _explainState.value.isOpen && existingContext.isNotEmpty()) {
            existingContext
        } else {
            val endIdx = WatchComprehensionEngine.findMostRecentOrActiveCueIndex(cues, effectiveCueMs)
                .coerceAtLeast(0)
            val startIdx = (endIdx - 2).coerceAtLeast(0)
            cues.subList(startIdx, endIdx + 1)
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
     * - First tap pauses Chromecast, opens context lines immediately, and starts on-device `SpeechRecognizer`.
     * - Automatic silence detection (or a second tap) submits the transcribed question to `watch-explain`.
     */
    fun onVoiceQuestionButtonTapped(effectiveCueMs: Long) {
        if (voicePhase.value == VoiceInputPhase.LISTENING) {
            speech.finishListeningAndSubmit()
            return
        }

        pausePlaybackImmediate()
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
        castDiscovery.stopDiscovery()
        castClient.disconnect()
        speech.shutdown()
        tts.shutdown()
    }
}
