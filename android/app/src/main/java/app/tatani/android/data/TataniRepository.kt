package app.tatani.android.data

import app.tatani.android.data.local.EpisodeCueEntity
import app.tatani.android.data.local.LibraryEpisodeEntity
import app.tatani.android.data.local.OutboxMutationEntity
import app.tatani.android.data.local.TataniDao
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.data.remote.AlignedCueDto
import app.tatani.android.data.remote.AnimeSearchResultDto
import app.tatani.android.data.remote.CueTokenDto
import app.tatani.android.data.remote.SessionStore
import app.tatani.android.data.remote.SupabaseClient
import app.tatani.android.data.remote.UserWordStateDto
import app.tatani.android.domain.SrsEngine
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.SubtitleCueParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class TataniRepository(
    private val dao: TataniDao,
    val sessionStore: SessionStore,
    val supabase: SupabaseClient,
    private val bgScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onOutboxFlushFailed: (() -> Unit)? = null,
) {
    private data class VersionedMutation(
        val seq: Long,
        val userId: String,
        val word: String,
        val learningLanguage: String,
        val dto: UserWordStateDto?,
    )

    private val flushMutex = Mutex()
    private val syncMutex = Mutex()
    private val authEpoch = AtomicLong(0L)
    private val localMutationSeq = AtomicLong(0L)
    private val recentMutations = ConcurrentHashMap<Triple<String, String, String>, VersionedMutation>()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val outboxCount: Flow<Int> = sessionStore.session.flatMapLatest { s ->
        if (s == null) flowOf(0) else dao.observeOutboxCount(s.userId)
    }

    fun observeDeckCards(lang: String): Flow<List<WordCardEntity>> =
        dao.observeDeckCards(lang)

    fun observeLibraryEpisodes(lang: String): Flow<List<LibraryEpisodeEntity>> =
        dao.observeLibraryEpisodes(lang)

    fun observeEpisodeCues(episodeId: String, lang: String): Flow<List<EpisodeCueEntity>> =
        dao.observeEpisodeCues(episodeId, lang)

    fun decodeContexts(card: WordCardEntity): List<SrsEngine.EpisodeContext> {
        if (card.contextsJson.isBlank() || card.contextsJson == "[]") return emptyList()
        return runCatching {
            supabase.json.decodeFromString<List<SrsEngine.EpisodeContext>>(card.contextsJson)
        }.getOrDefault(emptyList())
    }

    fun decodeCueTokens(cue: EpisodeCueEntity): List<CueTokenDto> {
        if (cue.tokensJson.isBlank() || cue.tokensJson == "[]") return emptyList()
        return runCatching {
            supabase.json.decodeFromString<List<CueTokenDto>>(cue.tokensJson)
        }.getOrDefault(emptyList())
    }

    /**
     * Optimistic <2ms local SQLite grade + optional non-blocking background outbox flush.
     */
    suspend fun gradeCardOptimistic(
        card: WordCardEntity,
        remembered: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        autoFlush: Boolean = true,
    ): SrsEngine.SrsSnapshot {
        val previous = card.toSrsSnapshot()
        val next = SrsEngine.computeNextSrsState(
            prev = previous,
            word = card.word,
            reading = card.reading,
            level = card.level,
            remembered = remembered,
            nowMs = nowMs,
        )
        persistSnapshotOptimistic(card, next, nowMs, autoFlush = autoFlush)
        return previous
    }

    /**
     * Re-queues any word missed during Live Watch Companion (including words previously marked
     * `prior` known or untouched below-level words) straight into active 4-hour SRS consolidation.
     */
    suspend fun markForgotInWatchOptimistic(
        card: WordCardEntity,
        nowMs: Long = System.currentTimeMillis(),
        autoFlush: Boolean = true,
    ): SrsEngine.SrsSnapshot {
        val previous = card.toSrsSnapshot()
        val nowIso = Instant.ofEpochMilli(nowMs).toString()
        val consolidationMs = SrsEngine.INITIAL_CONSOLIDATION_HOURS * 3_600_000L
        val next = SrsEngine.SrsSnapshot(
            word = card.word,
            reading = card.reading,
            level = card.level,
            state = "learning",
            preference = "study",
            knownSource = "learned",
            correctStreak = 0,
            srsLevel = 0,
            srsDueAtEpochMs = nowMs + consolidationMs,
            lastReviewedAtIso = nowIso,
            markedKnownAtIso = card.markedKnownAtIso ?: nowIso,
            hasServerState = true,
        )
        persistSnapshotOptimistic(card, next, nowMs, autoFlush = autoFlush)
        return previous
    }

    /**
     * Mines [card] during TV Live Sync / Watch mode, attaching an optional locally recorded 16 kHz
     * mono WAV snippet from the live TV audio ring buffer onto the card's primary `EpisodeContext`
     * and queueing the word into active 4-hour SRS review.
     */
    suspend fun mineWordWithTvClipOptimistic(
        card: WordCardEntity,
        cueText: String,
        cueTranslationEn: String = "",
        episodeId: String = "",
        animeTitle: String = "",
        episodeNumber: Int = 0,
        audioClipPath: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        autoFlush: Boolean = true,
    ): SrsEngine.SrsSnapshot {
        val previous = card.toSrsSnapshot()
        val existingContexts = decodeContexts(card)
        val cleanCue = cueText.trim()
        val updatedCard = if (cleanCue.isNotEmpty()) {
            val existingMatch = existingContexts.firstOrNull { it.jp.trim() == cleanCue }
            val mergedContext = SrsEngine.EpisodeContext(
                jp = cleanCue,
                en = cueTranslationEn.ifBlank { existingMatch?.en.orEmpty() },
                animeTitle = animeTitle.ifBlank { existingMatch?.animeTitle ?: card.animeTitle },
                episodeNumber = if (episodeNumber > 0) episodeNumber else (existingMatch?.episodeNumber ?: card.episodeNumber),
                episodeId = episodeId.ifBlank { existingMatch?.episodeId ?: card.primaryEpisodeId.orEmpty() },
                audioClipPath = audioClipPath ?: existingMatch?.audioClipPath,
            )
            val newContexts = listOf(mergedContext) + existingContexts.filterNot { it.jp.trim() == cleanCue }
            card.copy(contextsJson = supabase.json.encodeToString(newContexts.take(12)))
        } else {
            card
        }

        val nowIso = Instant.ofEpochMilli(nowMs).toString()
        val consolidationMs = SrsEngine.INITIAL_CONSOLIDATION_HOURS * 3_600_000L
        val next = SrsEngine.SrsSnapshot(
            word = updatedCard.word,
            reading = updatedCard.reading,
            level = updatedCard.level,
            state = "learning",
            preference = "study",
            knownSource = "learned",
            correctStreak = 0,
            srsLevel = 0,
            srsDueAtEpochMs = nowMs + consolidationMs,
            lastReviewedAtIso = nowIso,
            markedKnownAtIso = updatedCard.markedKnownAtIso ?: nowIso,
            hasServerState = true,
        )
        persistSnapshotOptimistic(updatedCard, next, nowMs, autoFlush = autoFlush)
        return previous
    }

    suspend fun markPriorKnownOptimistic(
        card: WordCardEntity,
        nowMs: Long = System.currentTimeMillis(),
    ): SrsEngine.SrsSnapshot {
        val previous = card.toSrsSnapshot()
        val next = SrsEngine.computePriorKnownState(
            prev = previous,
            word = card.word,
            reading = card.word.let { card.reading },
            level = card.level,
            nowMs = nowMs,
        )
        persistSnapshotOptimistic(card, next, nowMs, autoFlush = true)
        return previous
    }

    suspend fun restudyCardOptimistic(
        card: WordCardEntity,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val resetSnap = SrsEngine.SrsSnapshot(
            word = card.word,
            reading = card.reading,
            level = card.level,
            state = "unknown",
            preference = "study",
            knownSource = null,
            correctStreak = 0,
            srsLevel = 0,
            srsDueAtEpochMs = null,
            lastReviewedAtIso = null,
            markedKnownAtIso = null,
            hasServerState = true,
        )
        persistSnapshotOptimistic(card, resetSnap, nowMs, autoFlush = true)
    }

    suspend fun restoreSnapshotOptimistic(
        card: WordCardEntity,
        snapshot: SrsEngine.SrsSnapshot,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!snapshot.hasServerState) {
            val restoredCard = card.copy(
                reading = snapshot.reading,
                level = snapshot.level,
                hasServerState = false,
                state = "unknown",
                preference = "study",
                knownSource = null,
                correctStreak = 0,
                srsLevel = 0,
                srsDueAtEpochMs = null,
                lastReviewedAtIso = null,
                markedKnownAtIso = null,
            )
            dao.upsertWordCard(restoredCard)
            val uid = sessionStore.session.value?.userId
            if (!uid.isNullOrBlank()) {
                val seq = localMutationSeq.incrementAndGet()
                recentMutations[Triple(uid, card.word, card.learningLanguage)] = VersionedMutation(
                    seq = seq,
                    userId = uid,
                    word = card.word,
                    learningLanguage = card.learningLanguage,
                    dto = null,
                )
                dao.upsertOutboxMutation(
                    OutboxMutationEntity(
                        userId = uid,
                        word = card.word,
                        learningLanguage = card.learningLanguage,
                        reading = snapshot.reading,
                        level = snapshot.level,
                        state = OUTBOX_DELETE_STATE,
                        preference = "study",
                        knownSource = null,
                        correctStreak = 0,
                        srsLevel = 0,
                        srsDueAtEpochMs = null,
                        lastReviewedAtIso = null,
                        markedKnownAtIso = null,
                        queuedAtEpochMs = nowMs,
                    )
                )
                bgScope.launch { flushOutbox() }
            }
            return
        }
        persistSnapshotOptimistic(card, snapshot, nowMs, autoFlush = true)
    }

    private suspend fun persistSnapshotOptimistic(
        card: WordCardEntity,
        snap: SrsEngine.SrsSnapshot,
        nowMs: Long,
        autoFlush: Boolean,
    ) {
        val updatedCard = card.copy(
            reading = snap.reading,
            level = snap.level,
            hasServerState = snap.hasServerState,
            state = snap.state,
            preference = snap.preference,
            knownSource = snap.knownSource,
            correctStreak = snap.correctStreak,
            srsLevel = snap.srsLevel,
            srsDueAtEpochMs = snap.srsDueAtEpochMs,
            lastReviewedAtIso = snap.lastReviewedAtIso,
            markedKnownAtIso = snap.markedKnownAtIso,
        )
        dao.upsertWordCard(updatedCard)
        val uid = sessionStore.session.value?.userId
        if (!uid.isNullOrBlank()) {
            val seq = localMutationSeq.incrementAndGet()
            recentMutations[Triple(uid, card.word, card.learningLanguage)] = VersionedMutation(
                seq = seq,
                userId = uid,
                word = card.word,
                learningLanguage = card.learningLanguage,
                dto = UserWordStateDto(
                    userId = uid,
                    word = card.word,
                    reading = snap.reading,
                    level = snap.level?.takeIf { it != "none" },
                    learningLanguage = card.learningLanguage,
                    state = snap.state,
                    preference = snap.preference,
                    knownSource = snap.knownSource,
                    correctStreak = snap.correctStreak,
                    srsLevel = snap.srsLevel,
                    srsDueAt = snap.srsDueAtEpochMs?.let { Instant.ofEpochMilli(it).toString() },
                    lastReviewedAt = snap.lastReviewedAtIso,
                    markedKnownAt = snap.markedKnownAtIso,
                ),
            )
            dao.upsertOutboxMutation(
                OutboxMutationEntity(
                    userId = uid,
                    word = card.word,
                    learningLanguage = card.learningLanguage,
                    reading = snap.reading,
                    level = snap.level,
                    state = snap.state,
                    preference = snap.preference,
                    knownSource = snap.knownSource,
                    correctStreak = snap.correctStreak,
                    srsLevel = snap.srsLevel,
                    srsDueAtEpochMs = snap.srsDueAtEpochMs,
                    lastReviewedAtIso = snap.lastReviewedAtIso,
                    markedKnownAtIso = snap.markedKnownAtIso,
                    queuedAtEpochMs = nowMs,
                )
            )
            if (autoFlush) {
                bgScope.launch { flushOutbox() }
            }
        }
    }

    suspend fun flushOutbox(): Boolean = flushMutex.withLock {
        val startEpoch = authEpoch.get()
        val session = sessionStore.session.value ?: return@withLock false
        dao.claimUnassignedOutboxMutations(session.userId)
        val pending = dao.getOutboxMutations(session.userId)
        if (pending.isEmpty()) return@withLock true

        val (toDelete, toUpsert) = pending.partition { it.state == OUTBOX_DELETE_STATE }
        var allOk = true

        if (toUpsert.isNotEmpty()) {
            val dtos = toUpsert.map { m ->
                UserWordStateDto(
                    userId = session.userId,
                    word = m.word,
                    reading = m.reading,
                    level = m.level?.takeIf { it != "none" },
                    learningLanguage = m.learningLanguage,
                    state = m.state,
                    preference = m.preference,
                    knownSource = m.knownSource,
                    correctStreak = m.correctStreak,
                    srsLevel = m.srsLevel,
                    srsDueAt = m.srsDueAtEpochMs?.let { Instant.ofEpochMilli(it).toString() },
                    lastReviewedAt = m.lastReviewedAtIso,
                    markedKnownAt = m.markedKnownAtIso,
                )
            }
            val ok = runCatching { supabase.upsertWordStates(dtos) }.getOrDefault(false)
            if (ok && authEpoch.get() == startEpoch) {
                for (sent in toUpsert) {
                    dao.deleteOutboxIfUnchanged(
                        sent.userId,
                        sent.word,
                        sent.learningLanguage,
                        sent.queuedAtEpochMs
                    )
                }
            } else if (!ok) {
                allOk = false
            }
        }

        if (toDelete.isNotEmpty()) {
            for ((lang, langDeletes) in toDelete.groupBy { it.learningLanguage }) {
                val ok = runCatching {
                    supabase.deleteWordStates(session.userId, lang, langDeletes.map { it.word })
                }.getOrDefault(false)
                if (ok && authEpoch.get() == startEpoch) {
                    for (sent in langDeletes) {
                        dao.deleteOutboxIfUnchanged(
                            sent.userId,
                            sent.word,
                            sent.learningLanguage,
                            sent.queuedAtEpochMs
                        )
                    }
                } else if (!ok) {
                    allOk = false
                }
            }
        }

        if (!allOk) {
            onOutboxFlushFailed?.invoke()
        }
        allOk
    }

    fun triggerBackgroundSync() {
        bgScope.launch { syncAllFromServer() }
    }

    suspend fun syncAllFromServer() {
        syncMutex.withLock {
            val startEpoch = authEpoch.get()
            val currentSession = sessionStore.session.value ?: return@withLock
            fun isSessionStillValid(): Boolean =
                authEpoch.get() == startEpoch &&
                    sessionStore.session.value?.userId == currentSession.userId

            _syncing.value = true
            try {
                _syncError.value = null
                flushOutbox()
                if (!isSessionStillValid()) return@withLock

                val (lang, userLevel) = supabase.fetchProfileAndProgress(currentSession.userId)
                if (!isSessionStillValid()) return@withLock

                val userRank = SrsEngine.jlptRank(userLevel)
                fun isBelowUserLevel(lvl: String?): Boolean =
                    userRank in 1..50 && SrsEngine.jlptRank(lvl) < userRank

                val fetchBoundarySeq = localMutationSeq.get()
                val serverStates = supabase.fetchWordStates(currentSession.userId, lang)
                if (!isSessionStillValid()) return@withLock

                val stateMap = serverStates.associateBy { it.word }.toMutableMap()

                data class MutableCard(
                    val word: String,
                    var reading: String? = null,
                    var meaning: String = "",
                    var partOfSpeech: String = "",
                    var level: String? = null,
                    var frequency: Int = 1,
                    var primaryEpisodeId: String? = null,
                    var animeOrder: Int = 999,
                    var seasonNumber: Int = 1,
                    var episodeNumber: Int = 1,
                    var animeTitle: String = "",
                    val contexts: MutableList<SrsEngine.EpisodeContext> = mutableListOf(),
                )

                val cardBuilder = linkedMapOf<String, MutableCard>()

                // 1. Hydrate from study_chunk_words
                for (cw in supabase.fetchChunkWords(currentSession.userId, lang)) {
                    if (cw.word.isBlank() || cw.meaning.isNullOrBlank()) continue
                    val entry = cardBuilder.getOrPut(cw.word) { MutableCard(cw.word) }
                    if (entry.reading == null) entry.reading = cw.reading
                    if (entry.meaning.isBlank()) entry.meaning = cw.meaning
                    if (entry.partOfSpeech.isBlank()) entry.partOfSpeech = cw.partOfSpeech.orEmpty()
                    if (entry.level == null) entry.level = cw.level
                    if (!cw.exampleSentenceJp.isNullOrBlank() && entry.contexts.none { it.jp == cw.exampleSentenceJp }) {
                        entry.contexts += SrsEngine.EpisodeContext(
                            jp = cw.exampleSentenceJp,
                            en = cw.exampleSentenceEn.orEmpty(),
                        )
                    }
                }
                if (!isSessionStillValid()) return@withLock

                // 2. Hydrate from user_anime -> episodes -> episode_vocab_cache
                val userAnime = supabase.fetchUserAnime(currentSession.userId, lang)
                if (!isSessionStillValid()) return@withLock

                val animeMetaById = userAnime.mapIndexedNotNull { idx, row ->
                    val anime = row.anime ?: return@mapIndexedNotNull null
                    anime.id to Triple(idx, anime.titleEn ?: anime.titleRomaji, anime)
                }.toMap()

                val episodes = supabase.fetchEpisodesForAnimeIds(animeMetaById.keys.toList())
                if (!isSessionStillValid()) return@withLock

                val allEpisodeIds = episodes.map { it.id }
                val cachesByEpisode = supabase.fetchEpisodeVocabCaches(allEpisodeIds, lang)
                    .associateBy { it.episodeId }
                if (!isSessionStillValid()) return@withLock

                // Re-read outbox & any in-memory mutations recorded after fetchWordStates started
                // (including mutations already flushed to Supabase while episode caches downloaded!)
                val pendingForLang = dao.getOutboxMutations(currentSession.userId)
                    .filter { it.learningLanguage == lang }

                val concurrentWords = HashSet<String>()
                val recentForLang = recentMutations.values
                    .filter { it.userId == currentSession.userId && it.learningLanguage == lang }
                    .sortedBy { it.seq }
                for (rm in recentForLang) {
                    if (rm.seq > fetchBoundarySeq) {
                        concurrentWords += rm.word
                        if (rm.dto == null) {
                            stateMap.remove(rm.word)
                        } else {
                            stateMap[rm.word] = rm.dto
                        }
                    } else if (pendingForLang.none { it.word == rm.word }) {
                        recentMutations.remove(
                            Triple(rm.userId, rm.word, rm.learningLanguage),
                            rm,
                        )
                    }
                }

                for (pending in pendingForLang) {
                    concurrentWords += pending.word
                    if (pending.state == OUTBOX_DELETE_STATE) {
                        stateMap.remove(pending.word)
                    } else {
                        stateMap[pending.word] = UserWordStateDto(
                            userId = currentSession.userId,
                            word = pending.word,
                            reading = pending.reading,
                            level = pending.level,
                            learningLanguage = lang,
                            state = pending.state,
                            preference = pending.preference,
                            knownSource = pending.knownSource,
                            correctStreak = pending.correctStreak,
                            srsLevel = pending.srsLevel,
                            srsDueAt = pending.srsDueAtEpochMs?.let { Instant.ofEpochMilli(it).toString() },
                            lastReviewedAt = pending.lastReviewedAtIso,
                            markedKnownAt = pending.markedKnownAtIso,
                        )
                    }
                }

                val sortedEpisodes = episodes.sortedWith(
                    compareBy<app.tatani.android.data.remote.EpisodeRowDto>(
                        { animeMetaById[it.seasons.animeId]?.first ?: 999 },
                        { it.seasons.seasonNumber },
                        { it.episodeNumber },
                    )
                )

                val libraryEntities = mutableListOf<LibraryEpisodeEntity>()
                val coveredAnimeIds = HashSet<String>()

                for (ep in sortedEpisodes) {
                    val meta = animeMetaById[ep.seasons.animeId] ?: continue
                    coveredAnimeIds += ep.seasons.animeId
                    val animePos = meta.first
                    val animeTitle = meta.second
                    val catalog = meta.third
                    val vocabList = cachesByEpisode[ep.id]?.vocab.orEmpty()
                    val effectiveStatus = when {
                        vocabList.isNotEmpty() -> "ready"
                        ep.processingStatus == "processing" || ep.processingStatus == "failed" -> ep.processingStatus
                        else -> "not_processed"
                    }

                    var knownCount = 0
                    var unlearnedCount = 0

                    for (v in vocabList) {
                        if (v.word.isBlank() || v.meaning.isNullOrBlank()) continue
                        val lvl = (v.level ?: v.jlptLevel)?.takeIf { it != "none" }
                        val entry = cardBuilder.getOrPut(v.word) {
                            MutableCard(
                                word = v.word,
                                primaryEpisodeId = ep.id,
                                animeOrder = animePos,
                                seasonNumber = ep.seasons.seasonNumber,
                                episodeNumber = ep.episodeNumber,
                                animeTitle = animeTitle,
                            )
                        }
                        if (entry.primaryEpisodeId == null || animePos < entry.animeOrder) {
                            entry.primaryEpisodeId = ep.id
                            entry.animeOrder = animePos
                            entry.seasonNumber = ep.seasons.seasonNumber
                            entry.episodeNumber = ep.episodeNumber
                            entry.animeTitle = animeTitle
                        }
                        if (entry.reading == null) entry.reading = v.reading
                        if (entry.meaning.isBlank()) entry.meaning = v.meaning
                        if (entry.partOfSpeech.isBlank()) entry.partOfSpeech = v.partOfSpeech.orEmpty()
                        if (entry.level == null) entry.level = lvl
                        entry.frequency = maxOf(entry.frequency, v.frequency ?: 1)

                        if (!v.exampleSentenceJp.isNullOrBlank() && entry.contexts.none { it.jp == v.exampleSentenceJp }) {
                            entry.contexts += SrsEngine.EpisodeContext(
                                jp = v.exampleSentenceJp,
                                en = v.exampleSentenceEn.orEmpty(),
                                animeTitle = animeTitle,
                                episodeNumber = ep.episodeNumber,
                                episodeId = ep.id,
                            )
                        }

                        val st = stateMap[v.word]
                        val dueMs = resolveDueMillis(st)
                        val unlearned = SrsEngine.isUnlearnedCandidate(
                            hasExistingState = st != null,
                            state = st?.state ?: "unknown",
                            preference = st?.preference ?: "study",
                            knownSource = st?.knownSource,
                            srsDueAtEpochMs = dueMs,
                            isBelowUserLevel = isBelowUserLevel(lvl),
                        )
                        if (unlearned) unlearnedCount++ else knownCount++
                    }

                    libraryEntities += LibraryEpisodeEntity(
                        episodeId = ep.id,
                        learningLanguage = lang,
                        animeId = catalog.id,
                        animeTitle = animeTitle,
                        animeTitleJp = catalog.titleJp,
                        coverUrl = catalog.coverUrl,
                        animePosition = animePos,
                        seasonNumber = ep.seasons.seasonNumber,
                        episodeNumber = ep.episodeNumber,
                        processingStatus = effectiveStatus,
                        totalWords = knownCount + unlearnedCount,
                        knownWords = knownCount,
                        unlearnedWords = unlearnedCount,
                        episodeTitleEn = ep.titleEn,
                        episodeTitleJp = ep.titleJp,
                    )
                }

                // Keep anime visible in Library even if server-side episodes have not populated yet
                for ((animeId, meta) in animeMetaById) {
                    if (animeId in coveredAnimeIds) continue
                    val catalog = meta.third
                    libraryEntities += LibraryEpisodeEntity(
                        episodeId = "placeholder:$animeId",
                        learningLanguage = lang,
                        animeId = catalog.id,
                        animeTitle = meta.second,
                        animeTitleJp = catalog.titleJp,
                        coverUrl = catalog.coverUrl,
                        animePosition = meta.first,
                        seasonNumber = 1,
                        episodeNumber = 1,
                        processingStatus = "not_processed",
                        totalWords = 0,
                        knownWords = 0,
                        unlearnedWords = 0,
                    )
                }

                val existingLocalDeck = dao.getDeckCardsSnapshot(lang)
                val existingByWord = existingLocalDeck.associateBy { it.word }

                val entities = cardBuilder.values.map { item ->
                    val st = stateMap[item.word]
                    val dueMs = resolveDueMillis(st)
                    val localCard = existingByWord[item.word]
                    val localAudioContexts = if (localCard != null) {
                        decodeContexts(localCard).filter { ctx ->
                            !ctx.audioClipPath.isNullOrBlank() && File(ctx.audioClipPath).exists()
                        }
                    } else {
                        emptyList()
                    }
                    val mergedContexts = if (localAudioContexts.isEmpty()) {
                        item.contexts
                    } else {
                        val audioJpSet = localAudioContexts.mapTo(HashSet()) { it.jp.trim() }
                        localAudioContexts + item.contexts.filterNot { it.jp.trim() in audioJpSet }
                    }
                    WordCardEntity(
                        word = item.word,
                        learningLanguage = lang,
                        reading = item.reading ?: st?.reading,
                        meaning = item.meaning,
                        partOfSpeech = item.partOfSpeech,
                        level = item.level ?: st?.level,
                        frequency = item.frequency,
                        hasServerState = st != null,
                        state = st?.state ?: "unknown",
                        preference = st?.preference ?: "study",
                        knownSource = st?.knownSource,
                        correctStreak = st?.correctStreak ?: 0,
                        srsLevel = st?.srsLevel ?: 0,
                        srsDueAtEpochMs = dueMs,
                        lastReviewedAtIso = st?.lastReviewedAt,
                        markedKnownAtIso = st?.markedKnownAt,
                        primaryEpisodeId = item.primaryEpisodeId,
                        animeOrder = item.animeOrder,
                        seasonNumber = item.seasonNumber,
                        episodeNumber = item.episodeNumber,
                        animeTitle = item.animeTitle,
                        contextsJson = supabase.json.encodeToString(mergedContexts),
                    )
                }.toMutableList()

                // Preserve any locally cached graduated SRS cards whose anime was removed from library
                val builtWords = entities.mapTo(HashSet()) { it.word }
                val existingGraduated = existingLocalDeck.filter { existing ->
                    existing.word !in builtWords &&
                        (resolveDueMillis(stateMap[existing.word]) != null ||
                            existing.word in concurrentWords ||
                            pendingForLang.any { it.word == existing.word })
                }
                for (existing in existingGraduated) {
                    val st = stateMap[existing.word]
                    val dueMs = resolveDueMillis(st)
                    entities += existing.copy(
                        hasServerState = st != null,
                        state = st?.state ?: "unknown",
                        preference = st?.preference ?: "study",
                        knownSource = st?.knownSource,
                        correctStreak = st?.correctStreak ?: 0,
                        srsLevel = st?.srsLevel ?: 0,
                        srsDueAtEpochMs = dueMs,
                        lastReviewedAtIso = st?.lastReviewedAt,
                        markedKnownAtIso = st?.markedKnownAt,
                    )
                }

                // Final ultra-narrow guard: apply any mutation recorded during the entity-mapping loop
                val lateMutations = recentMutations.values
                    .filter {
                        it.userId == currentSession.userId &&
                            it.learningLanguage == lang &&
                            it.seq > fetchBoundarySeq
                    }
                    .sortedBy { it.seq }
                if (lateMutations.isNotEmpty()) {
                    val indexByWord = entities.withIndex().associate { it.value.word to it.index }
                    for (lm in lateMutations) {
                        concurrentWords += lm.word
                        val idx = indexByWord[lm.word] ?: continue
                        val base = entities[idx]
                        val st = lm.dto
                        entities[idx] = if (st == null) {
                            base.copy(
                                hasServerState = false,
                                state = "unknown",
                                preference = "study",
                                knownSource = null,
                                correctStreak = 0,
                                srsLevel = 0,
                                srsDueAtEpochMs = null,
                                lastReviewedAtIso = null,
                                markedKnownAtIso = null,
                            )
                        } else {
                            base.copy(
                                reading = base.reading ?: st.reading,
                                level = base.level ?: st.level,
                                hasServerState = true,
                                state = st.state,
                                preference = st.preference,
                                knownSource = st.knownSource,
                                correctStreak = st.correctStreak,
                                srsLevel = st.srsLevel,
                                srsDueAtEpochMs = resolveDueMillis(st),
                                lastReviewedAtIso = st.lastReviewedAt,
                                markedKnownAtIso = st.markedKnownAt,
                            )
                        }
                    }
                }

                val keepWords = HashSet<String>(entities.size + pendingForLang.size + concurrentWords.size)
                entities.forEach { keepWords += it.word }
                pendingForLang.forEach { keepWords += it.word }
                keepWords += concurrentWords

                if (!isSessionStillValid()) return@withLock
                dao.replaceLibraryAndPruneOrphans(
                    lang = lang,
                    episodes = libraryEntities,
                    activeWords = entities,
                    keepWords = keepWords,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                // Offline-safe: retain cached Room entities and expose diagnostic error
                if (isSessionStillValid()) {
                    runCatching { android.util.Log.w("TataniSync", "syncAllFromServer failed", e) }
                    _syncError.value = e.message ?: e::class.simpleName
                }
            } finally {
                _syncing.value = false
            }
        }
    }

    suspend fun updateUserLevelAndSync(level: String): Result<Unit> {
        val current = sessionStore.session.value
            ?: return Result.failure(IllegalStateException("Not signed in"))
        val prevLevel = current.userLevel
        sessionStore.updateLanguagePrefs(current.learningLanguage, level)
        val res = supabase.updateUserLevel(current.userId, current.learningLanguage, level)
        if (res.isSuccess) {
            triggerBackgroundSync()
        } else {
            sessionStore.updateLanguagePrefs(current.learningLanguage, prevLevel)
        }
        return res
    }

    suspend fun updateLearningLanguageAndSync(lang: String): Result<Unit> {
        val current = sessionStore.session.value
            ?: return Result.failure(IllegalStateException("Not signed in"))
        val res = supabase.updateLearningLanguage(current.userId, lang)
        return res.map { newLevel ->
            sessionStore.updateLanguagePrefs(lang, newLevel)
            syncAllFromServer()
        }
    }

    suspend fun searchAnime(query: String): Result<List<AnimeSearchResultDto>> =
        supabase.searchAnime(query)

    suspend fun addAnimeAndSync(anime: AnimeSearchResultDto): Result<Unit> {
        val lang = sessionStore.session.value?.learningLanguage ?: "ja"
        val res = supabase.addAnimeToLibrary(anime, lang)
        if (res.isSuccess) {
            syncAllFromServer()
        }
        return res
    }

    suspend fun removeAnimeAndSync(animeId: String): Result<Unit> {
        val current = sessionStore.session.value
            ?: return Result.failure(IllegalStateException("Not signed in"))
        val res = supabase.removeUserAnime(current.userId, animeId, current.learningLanguage)
        if (res.isSuccess) {
            syncAllFromServer()
        }
        return res
    }

    suspend fun processEpisodeAndSync(episodeId: String): Result<Unit> =
        processEpisodeDetailedAndSync(episodeId).map { }

    suspend fun processEpisodeDetailedAndSync(episodeId: String): Result<Boolean> {
        val res = supabase.autoFetchAndProcessEpisodeDetailed(episodeId)
        if (res.isSuccess) {
            syncAllFromServer()
        }
        return res
    }

    suspend fun processEpisodeManualAndSync(episodeId: String, subtitleText: String): Result<Unit> {
        // Also parse timed cues locally right away so Watch Companion is ready immediately
        runCatching { persistLocalSubtitleCues(episodeId, subtitleText) }
        val res = supabase.processEpisodeWithSubtitleText(episodeId, subtitleText)
        if (res.isSuccess) {
            syncAllFromServer()
            runCatching { ensureEpisodeCuesLoaded(episodeId, forceRefresh = true) }
        }
        return res
    }

    /**
     * Ensures timed subtitle cues for [episodeId] are cached in Room `episode_cues`:
     * 1. Returns immediately (`0 ms`) if already cached locally and `!forceRefresh`.
     * 2. Fetches `cues` JSONB from `episode_vocab_cache`.
     * 3. If empty on server (e.g., an episode processed before Watch Companion existed), triggers
     *    the 0-AI server cue backfill and caches the result in Room.
     */
    suspend fun ensureEpisodeCuesLoaded(
        episodeId: String,
        forceRefresh: Boolean = false,
    ): Result<Int> = runCatching {
        val lang = sessionStore.session.value?.learningLanguage ?: "ja"
        if (!forceRefresh) {
            val localCount = dao.countEpisodeCues(episodeId, lang)
            if (localCount > 0) return@runCatching localCount
        }

        val remoteCues = runCatching { supabase.fetchEpisodeCues(episodeId, lang) }.getOrDefault(emptyList())
        if (remoteCues.isNotEmpty()) {
            saveAlignedCuesToRoom(episodeId, lang, remoteCues)
            return@runCatching remoteCues.size
        }

        val backfilled = supabase.backfillOrReplaceEpisodeCues(episodeId).getOrThrow()
        if (backfilled.isEmpty()) {
            error("No timed subtitle cues found — import a .srt or .ass file for this episode.")
        }
        saveAlignedCuesToRoom(episodeId, lang, backfilled)
        backfilled.size
    }

    /**
     * Parses a user-selected `.srt` / `.ass` / `.vtt` file locally in `<10 ms`, aligns spans against
     * the local Room deck so Watch Companion works immediately offline, and asynchronously syncs
     * server `kuromoji` alignment + vocabulary in the background.
     */
    suspend fun importLocalSubtitleTimeline(
        episodeId: String,
        subtitleText: String,
    ): Result<Int> = runCatching {
        val count = persistLocalSubtitleCues(episodeId, subtitleText)
        if (count == 0) {
            error("No timed subtitle cues (.srt / .ass / .vtt timestamps) found in the selected file.")
        }
        bgScope.launch {
            supabase.backfillOrReplaceEpisodeCues(
                episodeId = episodeId,
                subtitleText = subtitleText,
                forceReplace = true,
            ).onSuccess { serverCues ->
                val lang = sessionStore.session.value?.learningLanguage ?: "ja"
                if (serverCues.isNotEmpty()) {
                    saveAlignedCuesToRoom(episodeId, lang, serverCues)
                }
                syncAllFromServer()
            }
        }
        count
    }

    private suspend fun persistLocalSubtitleCues(
        episodeId: String,
        subtitleText: String,
    ): Int {
        val lang = sessionStore.session.value?.learningLanguage ?: "ja"
        val rawCues = SubtitleCueParser.parseTimedSubtitleCues(subtitleText)
        if (rawCues.isEmpty()) return 0

        val deck = dao.getDeckCardsSnapshot(lang)
        val translations = HashMap<String, String>()
        for (card in deck) {
            for (ctx in decodeContexts(card)) {
                if (ctx.jp.isNotBlank() && ctx.en.isNotBlank()) {
                    translations.putIfAbsent(ctx.jp.trim(), ctx.en.trim())
                }
            }
        }

        val aligned = SubtitleCueParser.alignCuesAgainstDeck(
            cues = rawCues,
            deckCards = deck,
            lang = lang,
            translationsByText = translations,
        )
        saveAlignedCuesToRoom(episodeId, lang, aligned)
        return aligned.size
    }

    private suspend fun saveAlignedCuesToRoom(
        episodeId: String,
        lang: String,
        cues: List<AlignedCueDto>,
    ) {
        val entities = cues.mapIndexed { idx, dto ->
            EpisodeCueEntity(
                episodeId = episodeId,
                learningLanguage = lang,
                cueIndex = idx,
                startMs = dto.s,
                endMs = dto.e,
                text = dto.t,
                translationEn = dto.en.orEmpty(),
                tokensJson = supabase.json.encodeToString(dto.k),
            )
        }
        dao.replaceEpisodeCues(episodeId, lang, entities)
    }

    fun observeTvOverlayTrack(episodeId: String, trackLang: String): Flow<List<EpisodeCueEntity>> =
        dao.observeEpisodeCues(episodeId, "tv:${trackLang.trim().lowercase()}")

    suspend fun getCachedTvOverlayTrack(episodeId: String, trackLang: String): List<RawTimedCue> {
        val keyLang = "tv:${trackLang.trim().lowercase()}"
        return dao.getEpisodeCuesSnapshot(episodeId, keyLang).map {
            RawTimedCue(startMs = it.startMs, endMs = it.endMs, text = it.text)
        }
    }

    suspend fun loadOrFetchTvOverlayTrack(
        episodeId: String,
        trackLang: String,
        forceRefresh: Boolean = false,
    ): Result<List<RawTimedCue>> = runCatching {
        val normLang = trackLang.trim().lowercase().ifEmpty { "en" }
        val keyLang = "tv:$normLang"
        if (!forceRefresh) {
            val cached = dao.getEpisodeCuesSnapshot(episodeId, keyLang)
            if (cached.isNotEmpty()) {
                return@runCatching cached.map { RawTimedCue(it.startMs, it.endMs, it.text) }
            }
        }
        val rawContent = supabase.fetchRawSubtitlesForLanguage(episodeId, normLang).getOrThrow()
        val parsed = SubtitleCueParser.parseTimedSubtitleCues(rawContent)
        if (parsed.isEmpty()) {
            error("Fetched ${normLang.uppercase()} subtitle file had no timed dialogue cues.")
        }
        val entities = parsed.mapIndexed { idx, cue ->
            EpisodeCueEntity(
                episodeId = episodeId,
                learningLanguage = keyLang,
                cueIndex = idx,
                startMs = cue.startMs,
                endMs = cue.endMs,
                text = cue.text,
            )
        }
        dao.replaceEpisodeCues(episodeId, keyLang, entities)
        parsed
    }

    suspend fun importCustomTvOverlayTrack(
        episodeId: String,
        trackLang: String,
        rawSubtitleText: String,
    ): Result<List<RawTimedCue>> = runCatching {
        val normLang = trackLang.trim().lowercase().ifEmpty { "en" }
        val keyLang = "tv:$normLang"
        val parsed = SubtitleCueParser.parseTimedSubtitleCues(rawSubtitleText)
        if (parsed.isEmpty()) {
            error("Selected file had no timed .srt / .ass / .vtt cues.")
        }
        val entities = parsed.mapIndexed { idx, cue ->
            EpisodeCueEntity(
                episodeId = episodeId,
                learningLanguage = keyLang,
                cueIndex = idx,
                startMs = cue.startMs,
                endMs = cue.endMs,
                text = cue.text,
            )
        }
        dao.replaceEpisodeCues(episodeId, keyLang, entities)
        parsed
    }

    suspend fun deleteAccountDataAndSignOut(): Result<Unit> {
        val uid = sessionStore.session.value?.userId
            ?: return Result.failure(IllegalStateException("Not signed in"))
        val res = supabase.deleteAllUserData(uid)
        if (res.isSuccess) {
            dao.clearOutboxForUser(uid)
            signOut()
        }
        return res
    }

    suspend fun signOut() {
        authEpoch.incrementAndGet()
        recentMutations.clear()
        sessionStore.clear()
        syncMutex.withLock {
            flushMutex.withLock {
                dao.clearAllCards()
                dao.clearAllEpisodes()
                dao.clearAllCues()
                dao.clearUnassignedOutbox()
                _syncError.value = null
            }
        }
    }

    private fun resolveDueMillis(st: UserWordStateDto?): Long? {
        if (st == null) return null
        val parsed = SrsEngine.parseTimestampMillis(st.srsDueAt)
        if (parsed != null) return parsed
        if (st.knownSource == "learned" || (st.state == "known" && st.knownSource != "prior")) {
            return SrsEngine.parseTimestampMillis(st.lastReviewedAt)
                ?: SrsEngine.parseTimestampMillis(st.markedKnownAt)
                ?: System.currentTimeMillis()
        }
        return null
    }

    companion object {
        const val OUTBOX_DELETE_STATE = "__delete__"
    }
}
