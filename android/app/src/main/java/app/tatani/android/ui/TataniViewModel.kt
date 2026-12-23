package app.tatani.android.ui

import android.app.Application
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tatani.android.TataniApp
import app.tatani.android.data.local.LibraryEpisodeEntity
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.AnimeSearchResultDto
import app.tatani.android.data.remote.AuthSession
import app.tatani.android.domain.SrsEngine
import app.tatani.android.notifications.BoosterActionReceiver
import app.tatani.android.notifications.DueBoosterWorker
import app.tatani.android.tvsync.TvOverlayTrackMode
import app.tatani.android.tvsync.TvSyncUiState
import app.tatani.android.watch.RawCueWithTokens
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.ScoredCue
import app.tatani.android.watch.WatchComprehensionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class NextLearnTarget(
    val episodeId: String,
    val animeTitle: String,
    val episodeNumber: Int,
    val unlearnedWords: List<WordCardEntity>,
)

data class BatchProcessState(
    val animeId: String,
    val done: Int,
    val total: Int,
    val currentEpisodeNumber: Int,
    val failedCount: Int = 0,
)

data class AddingAnimeState(
    val anilistId: Int,
    val title: String,
    val coverUrl: String?,
    val episodeCount: Int,
)

@OptIn(ExperimentalCoroutinesApi::class)
class TataniViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as TataniApp
    val repository = app.repository
    val sessionStore = app.sessionStore
    val tvSyncEngine = app.tvSyncEngine
    val clipAudioPlayer = app.clipAudioPlayer
    val tts = JapaneseTtsManager(application)

    val tvSyncState: StateFlow<TvSyncUiState> = tvSyncEngine.state
    private val _tvTrackLoading = MutableStateFlow(false)
    val tvTrackLoading: StateFlow<Boolean> = _tvTrackLoading.asStateFlow()
    private val _tvTrackNotice = MutableStateFlow<String?>(null)
    val tvTrackNotice: StateFlow<String?> = _tvTrackNotice.asStateFlow()

    val session: StateFlow<AuthSession?> = app.sessionStore.session
    val boostersEnabled: StateFlow<Boolean> = app.sessionStore.boostersEnabled
    val boosterIntervalMinutes: StateFlow<Int> = app.sessionStore.boosterIntervalMinutes
    val syncing: StateFlow<Boolean> = repository.syncing
    val syncError: StateFlow<String?> = repository.syncError
    val outboxCount: StateFlow<Int> = repository.outboxCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private val _authBusy = MutableStateFlow(false)
    val authBusy: StateFlow<Boolean> = _authBusy.asStateFlow()

    private val _authMessage = MutableStateFlow<String?>(null)
    val authMessage: StateFlow<String?> = _authMessage.asStateFlow()

    private val _processingEpisodeIds = MutableStateFlow<Set<String>>(emptySet())
    val processingEpisodeIds: StateFlow<Set<String>> = _processingEpisodeIds.asStateFlow()

    private val _episodeProcessErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val episodeProcessErrors: StateFlow<Map<String, String>> = _episodeProcessErrors.asStateFlow()

    private val _batchProcessState = MutableStateFlow<BatchProcessState?>(null)
    val batchProcessState: StateFlow<BatchProcessState?> = _batchProcessState.asStateFlow()
    private var batchProcessJob: Job? = null

    private val _addingAnime = MutableStateFlow<AddingAnimeState?>(null)
    val addingAnime: StateFlow<AddingAnimeState?> = _addingAnime.asStateFlow()

    private val _addAnimeError = MutableStateFlow<String?>(null)
    val addAnimeError: StateFlow<String?> = _addAnimeError.asStateFlow()

    private val foregroundRefreshTick = MutableStateFlow(0L)
    private val minuteTicker = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(60_000L)
        }
    }

    val deckCards: StateFlow<List<WordCardEntity>> = session
        .flatMapLatest { s ->
            if (s == null) flowOf(emptyList())
            else repository.observeDeckCards(s.learningLanguage)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val dailyStreak: StateFlow<Int> = combine(
        deckCards,
        minuteTicker,
        foregroundRefreshTick,
    ) { list, _, _ ->
        val timestamps = ArrayList<String?>(list.size * 2)
        for (c in list) {
            if (!c.lastReviewedAtIso.isNullOrBlank()) timestamps += c.lastReviewedAtIso
            if (c.knownSource == "learned" && !c.markedKnownAtIso.isNullOrBlank()) {
                timestamps += c.markedKnownAtIso
            }
        }
        SrsEngine.computeDailyStreak(timestamps)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val dueCards: StateFlow<List<WordCardEntity>> = combine(
        deckCards,
        minuteTicker,
        foregroundRefreshTick,
    ) { list, _, _ ->
        val now = System.currentTimeMillis()
        list.filter {
            SrsEngine.isDueForSprint(
                preference = it.preference,
                knownSource = it.knownSource,
                srsDueAtEpochMs = it.srsDueAtEpochMs,
                nowMs = now,
            )
        }.sortedBy { it.srsDueAtEpochMs ?: 0L }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val graduatedCards: StateFlow<List<WordCardEntity>> = deckCards
        .map { list ->
            list.filter {
                SrsEngine.isGraduatedForSrs(
                    preference = it.preference,
                    knownSource = it.knownSource,
                    srsDueAtEpochMs = it.srsDueAtEpochMs,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val libraryEpisodes: StateFlow<List<LibraryEpisodeEntity>> = session
        .flatMapLatest { s ->
            if (s == null) flowOf(emptyList())
            else repository.observeLibraryEpisodes(s.learningLanguage)
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val nextLearnTarget: StateFlow<NextLearnTarget?> = combine(
        deckCards,
        session,
    ) { list, sess ->
        val userRank = SrsEngine.jlptRank(sess?.userLevel)
        val candidates = list.filter { c ->
            val below = userRank in 1..50 && SrsEngine.jlptRank(c.level) < userRank
            SrsEngine.isUnlearnedCandidate(
                hasExistingState = c.hasServerState,
                state = c.state,
                preference = c.preference,
                knownSource = c.knownSource,
                srsDueAtEpochMs = c.srsDueAtEpochMs,
                isBelowUserLevel = below,
            ) && !c.primaryEpisodeId.isNullOrBlank()
        }
        if (candidates.isEmpty()) return@combine null
        val firstEp = candidates.minWithOrNull(
            compareBy<WordCardEntity>({ it.animeOrder }, { it.seasonNumber }, { it.episodeNumber })
        ) ?: return@combine null

        val epWords = candidates
            .filter { it.primaryEpisodeId == firstEp.primaryEpisodeId }
            .sortedByDescending { c ->
                c.frequency * 10 + (7 - SrsEngine.jlptRank(c.level).coerceAtMost(7)).coerceAtLeast(0)
            }

        NextLearnTarget(
            episodeId = firstEp.primaryEpisodeId!!,
            animeTitle = firstEp.animeTitle.ifBlank { "Anime" },
            episodeNumber = firstEp.episodeNumber,
            unlearnedWords = epWords,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun onAppForegrounded() {
        foregroundRefreshTick.value = System.currentTimeMillis()
        if (session.value != null) {
            repository.triggerBackgroundSync()
        }
    }

    fun signIn(email: String, password: String) {
        viewModelScope.launch {
            _authBusy.value = true
            _authMessage.value = null
            val res = app.supabaseClient.signInWithEmail(email, password)
            _authBusy.value = false
            res.onSuccess {
                repository.triggerBackgroundSync()
            }.onFailure { err ->
                _authMessage.value = err.message ?: "Sign-in failed"
            }
        }
    }

    private fun isRunningInFirebaseTestLab(): Boolean =
        runCatching {
            Settings.System.getString(app.contentResolver, "firebase.test.lab") == "true"
        }.getOrDefault(false)

    fun signUp(email: String, password: String) {
        if (isRunningInFirebaseTestLab()) {
            _authMessage.value = "Automated test device detected — sign-up disabled during Pre-Launch crawl."
            return
        }
        viewModelScope.launch {
            _authBusy.value = true
            _authMessage.value = null
            val res = app.supabaseClient.signUpWithEmail(email, password)
            _authBusy.value = false
            res.onSuccess { immediate ->
                if (immediate) {
                    repository.triggerBackgroundSync()
                } else {
                    _authMessage.value = "Check your email to confirm your account, then sign in."
                }
            }.onFailure { err ->
                _authMessage.value = err.message ?: "Sign-up failed"
            }
        }
    }

    fun googleOAuthUrl(): String = app.supabaseClient.buildGoogleOAuthUrl()

    fun onOAuthDeepLink(urlString: String) {
        viewModelScope.launch {
            _authBusy.value = true
            _authMessage.value = null
            val res = app.supabaseClient.handleOAuthRedirect(urlString)
            _authBusy.value = false
            res.onSuccess {
                repository.triggerBackgroundSync()
            }.onFailure { err ->
                _authMessage.value = err.message ?: "Google sign-in failed"
            }
        }
    }

    fun gradeCard(
        card: WordCardEntity,
        remembered: Boolean,
        onPreviousReady: (SrsEngine.SrsSnapshot) -> Unit = {},
    ) {
        viewModelScope.launch {
            val prev = repository.gradeCardOptimistic(card, remembered)
            onPreviousReady(prev)
        }
    }

    fun markPriorKnown(card: WordCardEntity) {
        viewModelScope.launch {
            repository.markPriorKnownOptimistic(card)
        }
    }

    fun restudyCard(card: WordCardEntity) {
        viewModelScope.launch {
            repository.restudyCardOptimistic(card)
        }
    }

    fun restoreSnapshot(card: WordCardEntity, snapshot: SrsEngine.SrsSnapshot) {
        viewModelScope.launch {
            repository.restoreSnapshotOptimistic(card, snapshot)
        }
    }

    fun refreshSync() {
        foregroundRefreshTick.value = System.currentTimeMillis()
        repository.triggerBackgroundSync()
    }

    fun setBoostersEnabled(enabled: Boolean) {
        app.sessionStore.setBoostersEnabled(enabled)
        DueBoosterWorker.syncSchedule(app, enabled, boosterIntervalMinutes.value)
    }

    fun setBoosterIntervalMinutes(minutes: Int) {
        app.sessionStore.setBoosterIntervalMinutes(minutes)
        DueBoosterWorker.syncSchedule(app, boostersEnabled.value, boosterIntervalMinutes.value)
    }

    fun sendTestBoosterNotification(): Result<String> {
        val targetCard = dueCards.value.randomOrNull() ?: graduatedCards.value.randomOrNull()
        if (targetCard != null) {
            val contexts = repository.decodeContexts(targetCard)
            val posted = BoosterActionReceiver.postCardPrompt(
                context = app,
                card = targetCard,
                contexts = contexts,
                forcePeekReading = false,
                silentAudioAlert = false,
            )
            return if (posted) {
                Result.success(
                    "Sent \"${targetCard.word}\" — tap \"I know\", \"I don't know\", or \"かな Peek\" right on the banner!"
                )
            } else {
                Result.failure(
                    IllegalStateException("Notifications are disabled for Tatani in Android Settings.")
                )
            }
        }

        val sample = deckCards.value.firstOrNull()
        val sampleCtx = sample?.let { repository.decodeContexts(it).firstOrNull() }
        val posted = if (sample != null) {
            BoosterActionReceiver.postDemoPrompt(
                context = app,
                word = sample.word,
                reading = sample.reading,
                meaning = sample.meaning,
                sentenceJp = sampleCtx?.jp ?: "${sample.word} — sample SRS card",
                sentenceEn = sampleCtx?.en.orEmpty(),
                lang = sample.learningLanguage,
            )
        } else {
            BoosterActionReceiver.postDemoPrompt(context = app)
        }

        return if (posted) {
            Result.success(
                "Sent sample SRS preview — graduate words in Learn to receive your own SRS cards!"
            )
        } else {
            Result.failure(
                IllegalStateException("Notifications are disabled for Tatani in Android Settings.")
            )
        }
    }

    suspend fun updateUserLevel(level: String): Result<Unit> =
        repository.updateUserLevelAndSync(level)

    suspend fun updateLearningLanguage(lang: String): Result<Unit> =
        repository.updateLearningLanguageAndSync(lang)

    suspend fun searchAnime(query: String): Result<List<AnimeSearchResultDto>> =
        repository.searchAnime(query)

    suspend fun addAnime(anime: AnimeSearchResultDto): Result<Unit> =
        repository.addAnimeAndSync(anime)

    fun clearAddAnimeError() {
        _addAnimeError.value = null
    }

    /**
     * Adds [anime] inside [viewModelScope] so dismissing the Add Anime dialog never cancels
     * the server call or catalog sync, while surfacing live progress in both the modal and Library.
     */
    fun enqueueAddAnime(anime: AnimeSearchResultDto, onSuccess: () -> Unit = {}) {
        if (_addingAnime.value != null) return
        viewModelScope.launch {
            _addAnimeError.value = null
            _addingAnime.value = AddingAnimeState(
                anilistId = anime.anilistId,
                title = anime.titleEn?.takeIf { it.isNotBlank() } ?: anime.titleRomaji,
                coverUrl = anime.coverUrl,
                episodeCount = anime.episodeCount,
            )
            try {
                repository.addAnimeAndSync(anime)
                    .onSuccess { onSuccess() }
                    .onFailure { err ->
                        _addAnimeError.value = err.message ?: "Couldn't add anime"
                    }
            } finally {
                _addingAnime.value = null
            }
        }
    }

    suspend fun removeAnime(animeId: String): Result<Unit> =
        repository.removeAnimeAndSync(animeId)

    fun processEpisode(episodeId: String, onFinished: (Result<Unit>) -> Unit = {}) {
        if (episodeId in _processingEpisodeIds.value) return
        viewModelScope.launch {
            _processingEpisodeIds.update { it + episodeId }
            _episodeProcessErrors.update { it - episodeId }
            try {
                val res = repository.processEpisodeAndSync(episodeId)
                res.onFailure { err ->
                    _episodeProcessErrors.update {
                        it + (episodeId to (err.message ?: "Episode processing failed"))
                    }
                }
                onFinished(res)
            } finally {
                _processingEpisodeIds.update { it - episodeId }
            }
        }
    }

    /**
     * Sequentially processes all unprocessed episodes for [animeId] in watch order
     * (Season 1 Ep 1 -> Ep 2 -> ...), syncing Room after every episode so Episode 1 is
     * study-ready within seconds while later episodes finish in the background without
     * exceeding AI rate limits.
     */
    fun processAllEpisodes(animeId: String) {
        if (batchProcessJob?.isActive == true) return
        val targets = libraryEpisodes.value
            .filter {
                it.animeId == animeId &&
                    !it.episodeId.startsWith("placeholder:") &&
                    it.processingStatus != "ready"
            }
            .sortedWith(compareBy<LibraryEpisodeEntity>({ it.seasonNumber }, { it.episodeNumber }))
        if (targets.isEmpty()) return

        batchProcessJob = viewModelScope.launch {
            var done = 0
            var failed = 0
            try {
                for ((idx, ep) in targets.withIndex()) {
                    if (!isActive) break
                    _batchProcessState.value = BatchProcessState(
                        animeId = animeId,
                        done = done,
                        total = targets.size,
                        currentEpisodeNumber = ep.episodeNumber,
                        failedCount = failed,
                    )
                    if (ep.episodeId in _processingEpisodeIds.value) {
                        done++
                        continue
                    }
                    _processingEpisodeIds.update { it + ep.episodeId }
                    _episodeProcessErrors.update { it - ep.episodeId }
                    var wasCached = false
                    try {
                        val res = repository.processEpisodeDetailedAndSync(ep.episodeId)
                        res.onSuccess { cached ->
                            wasCached = cached
                        }.onFailure { err ->
                            failed++
                            _episodeProcessErrors.update {
                                it + (ep.episodeId to (err.message ?: "Episode processing failed"))
                            }
                        }
                    } finally {
                        _processingEpisodeIds.update { it - ep.episodeId }
                    }
                    done++
                    _batchProcessState.value = BatchProcessState(
                        animeId = animeId,
                        done = done,
                        total = targets.size,
                        currentEpisodeNumber = ep.episodeNumber,
                        failedCount = failed,
                    )
                    // Pace uncached AI calls smoothly below Free Tier 15 RPM while allowing instant cache sweeps
                    if (!wasCached && idx + 1 < targets.size && isActive) {
                        delay(1_250L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _batchProcessState.value = null
                batchProcessJob = null
            }
        }
    }

    fun cancelProcessAll() {
        batchProcessJob?.cancel()
        batchProcessJob = null
        _batchProcessState.value = null
    }

    fun processEpisodeManual(
        episodeId: String,
        subtitleText: String,
        onFinished: (Result<Unit>) -> Unit = {},
    ) {
        if (episodeId in _processingEpisodeIds.value) return
        viewModelScope.launch {
            _processingEpisodeIds.update { it + episodeId }
            _episodeProcessErrors.update { it - episodeId }
            try {
                val res = repository.processEpisodeManualAndSync(episodeId, subtitleText)
                res.onFailure { err ->
                    _episodeProcessErrors.update {
                        it + (episodeId to (err.message ?: "Subtitle processing failed"))
                    }
                }
                onFinished(res)
            } finally {
                _processingEpisodeIds.update { it - episodeId }
            }
        }
    }

    fun clearEpisodeProcessError(episodeId: String) {
        _episodeProcessErrors.update { it - episodeId }
    }

    fun clearTvTrackNotice() {
        _tvTrackNotice.value = null
    }

    fun observeScoredEpisodeCues(episodeId: String): Flow<List<ScoredCue>> {
        if (episodeId.isBlank()) return flowOf(emptyList())
        val rawFlow = session.flatMapLatest { sess ->
            val lang = sess?.learningLanguage ?: "ja"
            repository.observeEpisodeCues(episodeId, lang)
        }
        return combine(
            rawFlow,
            deckCards,
            session,
            sessionStore.watchMaturityDays,
        ) { cueEntities, cards, sess, maturityDays ->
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
                maturityThresholdDays = maturityDays,
                lang = sess?.learningLanguage ?: "ja",
            )
        }.flowOn(Dispatchers.Default)
    }

    fun observeSecondaryTvCues(episodeId: String): Flow<List<RawTimedCue>> {
        if (episodeId.isBlank()) return flowOf(emptyList())
        return sessionStore.tvTranslationLang.flatMapLatest { lang ->
            repository.observeTvOverlayTrack(episodeId, lang).map { entities ->
                entities.map { RawTimedCue(startMs = it.startMs, endMs = it.endMs, text = it.text) }
            }
        }
    }

    private val inFlightSecondaryFetches = HashSet<String>()

    fun ensureEpisodeTimelineLoaded(episodeId: String, onError: (String) -> Unit = {}) {
        if (episodeId.isBlank()) return
        viewModelScope.launch {
            repository.ensureEpisodeCuesLoaded(episodeId)
                .onFailure { err -> onError(err.message ?: "Couldn't load timed cues for this episode.") }
        }
        // Automatically pre-fetch English (or configured translation) subtitles in the background
        val transLang = sessionStore.tvTranslationLang.value.trim().lowercase().ifEmpty { "en" }
        val learningLang = session.value?.learningLanguage?.trim()?.lowercase() ?: "ja"
        if (transLang != learningLang) {
            fetchSecondaryTvTrackInBackground(episodeId, transLang, silent = true)
        }
    }

    fun toggleTvLiveSync(
        episodeId: String,
        currentScoredCues: List<ScoredCue>,
        currentSecondaryCues: List<RawTimedCue>,
        onStarted: () -> Unit = {},
    ) {
        val st = tvSyncState.value
        if (st.active && st.episodeId == episodeId) {
            tvSyncEngine.stopSync()
            return
        }

        val epMeta = libraryEpisodes.value.firstOrNull { it.episodeId == episodeId }
        val title = epMeta?.let { "${it.animeTitle} · Ep ${it.episodeNumber}" } ?: "Episode"
        _tvTrackNotice.value = null

        viewModelScope.launch {
            val resolvedPrimary = if (currentScoredCues.isNotEmpty()) {
                currentScoredCues
            } else {
                _tvTrackLoading.value = true
                val res = repository.ensureEpisodeCuesLoaded(episodeId)
                _tvTrackLoading.value = false
                res.onFailure { err ->
                    _tvTrackNotice.value = err.message ?: "Import or process episode subtitles first to start TV Sync."
                    return@launch
                }
                observeScoredEpisodeCues(episodeId).first { it.isNotEmpty() }
            }

            val transLang = sessionStore.tvTranslationLang.value.trim().lowercase().ifEmpty { "en" }
            val cachedSecondary = if (currentSecondaryCues.isNotEmpty()) {
                currentSecondaryCues
            } else {
                repository.getCachedTvOverlayTrack(episodeId, transLang)
            }

            tvSyncEngine.startOrUpdateSession(
                episodeId = episodeId,
                animeId = epMeta?.animeId,
                episodeTitle = title,
                scoredCues = resolvedPrimary,
                secondaryCues = cachedSecondary,
                startForegroundService = true,
            )
            onStarted()

            // Always auto-fetch English/translation subtitles if not yet cached
            val learningLang = session.value?.learningLanguage?.trim()?.lowercase() ?: "ja"
            if (cachedSecondary.isEmpty() && transLang != learningLang) {
                val mode = TvOverlayTrackMode.fromCode(sessionStore.tvOverlayTrackMode.value)
                val needsExplicitFeedback = mode == TvOverlayTrackMode.TRANSLATION || mode == TvOverlayTrackMode.DUAL
                fetchSecondaryTvTrackInBackground(episodeId, transLang, silent = !needsExplicitFeedback)
            }
        }
    }

    fun selectTvOverlayTrackMode(
        episodeId: String,
        mode: TvOverlayTrackMode,
        currentScoredCues: List<ScoredCue>,
    ) {
        _tvTrackNotice.value = null
        tvSyncEngine.setOverlayTrackMode(mode)
        if (mode == TvOverlayTrackMode.TRANSLATION || mode == TvOverlayTrackMode.DUAL) {
            val transLang = sessionStore.tvTranslationLang.value.trim().lowercase().ifEmpty { "en" }
            viewModelScope.launch {
                val cached = repository.getCachedTvOverlayTrack(episodeId, transLang)
                if (cached.isNotEmpty()) {
                    tvSyncEngine.updateLoadedCues(currentScoredCues, cached)
                } else {
                    fetchSecondaryTvTrackInBackground(episodeId, transLang, silent = false)
                }
            }
        }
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
                            "Couldn't auto-find ${normLang.uppercase()} subtitles — tap \"Load .srt\" to import a file."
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

    fun importSecondaryTvSubtitleFile(
        episodeId: String,
        subtitleText: String,
    ) {
        val transLang = sessionStore.tvTranslationLang.value
        viewModelScope.launch {
            _tvTrackLoading.value = true
            _tvTrackNotice.value = null
            val res = repository.importCustomTvOverlayTrack(episodeId, transLang, subtitleText)
            _tvTrackLoading.value = false
            res.onSuccess { cues ->
                _tvTrackNotice.value = "Imported ${cues.size} ${transLang.uppercase()} cues for TV overlay."
            }.onFailure { err ->
                _tvTrackNotice.value = err.message ?: "Couldn't parse TV overlay subtitle file."
            }
        }
    }

    /**
     * Mines [card] from a dialogue [cue] into Tatani's 4h SRS review queue, optionally slicing
     * `[cue.startMs - 250ms .. cue.endMs + 350ms]` straight out of the rolling 60-second Samsung TV
     * PCM ring buffer as a playable `.wav` clip attached to the flashcard!
     */
    fun mineWordFromLiveCue(
        card: WordCardEntity,
        cue: ScoredCue,
        episodeId: String,
        episodeMeta: LibraryEpisodeEntity?,
        includeTvAudio: Boolean,
        onDone: (previousSnapshot: SrsEngine.SrsSnapshot, savedAudioPath: String?) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch {
            val wavFile = if (includeTvAudio) {
                tvSyncEngine.captureCueAudioClipToFile(
                    word = card.word,
                    episodeId = episodeId,
                    cueStartMs = cue.startMs,
                    cueEndMs = cue.endMs,
                )
            } else {
                null
            }
            val prev = repository.mineWordWithTvClipOptimistic(
                card = card,
                cueText = cue.text,
                cueTranslationEn = cue.translationEn,
                episodeId = episodeId,
                animeTitle = episodeMeta?.animeTitle ?: card.animeTitle,
                episodeNumber = episodeMeta?.episodeNumber ?: card.episodeNumber,
                audioClipPath = wavFile?.absolutePath,
            )
            onDone(prev, wavFile?.absolutePath)
        }
    }

    fun signOut() {
        cancelProcessAll()
        tvSyncEngine.stopSync()
        viewModelScope.launch {
            repository.signOut()
        }
    }

    suspend fun deleteAccountData(): Result<Unit> {
        tvSyncEngine.stopSync()
        return repository.deleteAccountDataAndSignOut()
    }

    override fun onCleared() {
        super.onCleared()
        tts.shutdown()
    }
}
