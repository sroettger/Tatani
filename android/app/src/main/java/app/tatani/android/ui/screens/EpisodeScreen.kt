package app.tatani.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.domain.SrsEngine
import app.tatani.android.tvsync.TvOverlayTrackMode
import app.tatani.android.tvsync.TvSyncPhase
import app.tatani.android.tvsync.TvSyncUiState
import app.tatani.android.ui.TataniViewModel
import app.tatani.android.ui.components.HighlightedSentenceText
import app.tatani.android.ui.theme.AmberAccent
import app.tatani.android.ui.theme.CrimsonAgain
import app.tatani.android.ui.theme.JadeSuccess
import app.tatani.android.ui.theme.SumiBackground
import app.tatani.android.ui.theme.SumiBorder
import app.tatani.android.ui.theme.SumiElevated
import app.tatani.android.ui.theme.SumiSurface
import app.tatani.android.ui.theme.VermilionPrimary
import app.tatani.android.ui.theme.WashiForeground
import app.tatani.android.ui.theme.WashiMuted
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.ScoredCue
import app.tatani.android.watch.WordFamiliarity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private enum class EpisodeViewMode {
    STUDY,
    TV_SUBTITLES,
    BINGO,
}

private data class ActiveCueWordSheet(
    val card: WordCardEntity,
    val cue: ScoredCue,
)

private data class LastMinedResult(
    val card: WordCardEntity,
    val prevSnapshot: SrsEngine.SrsSnapshot,
    val savedAudioPath: String?,
)

@Composable
fun EpisodeScreen(
    viewModel: TataniViewModel,
    episodeId: String,
    onBack: () -> Unit,
    onStartLearn: (String) -> Unit,
    onOpenWatchCompanion: (String) -> Unit = {},
    onGoSprint: () -> Unit,
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val episodes by viewModel.libraryEpisodes.collectAsState()
    val deckCards by viewModel.deckCards.collectAsState()
    val session by viewModel.session.collectAsState()
    val processingIds by viewModel.processingEpisodeIds.collectAsState()
    val episodeErrors by viewModel.episodeProcessErrors.collectAsState()
    val tvSyncState by viewModel.tvSyncState.collectAsState()
    val tvTrackLoading by viewModel.tvTrackLoading.collectAsState()
    val tvTrackNotice by viewModel.tvTrackNotice.collectAsState()
    val tvGeminiKey by viewModel.sessionStore.tvGeminiApiKey.collectAsState()
    val tvTranslationLang by viewModel.sessionStore.tvTranslationLang.collectAsState()

    val scoredCuesFlow = remember(episodeId) { viewModel.observeScoredEpisodeCues(episodeId) }
    val scoredCues by scoredCuesFlow.collectAsState(initial = emptyList())

    val secondaryTvCuesFlow = remember(episodeId) { viewModel.observeSecondaryTvCues(episodeId) }
    val secondaryTvCues by secondaryTvCuesFlow.collectAsState(initial = emptyList())

    val isTvSyncForThisEpisode = tvSyncState.active && tvSyncState.episodeId == episodeId

    val processing = episodeId in processingIds
    var localImportError by remember { mutableStateOf<String?>(null) }
    var pasteDialogOpen by remember { mutableStateOf(false) }
    var pastedSubtitles by remember { mutableStateOf("") }
    var showKnownTab by remember { mutableStateOf(false) }
    var viewMode by remember {
        mutableStateOf(if (isTvSyncForThisEpisode) EpisodeViewMode.TV_SUBTITLES else EpisodeViewMode.STUDY)
    }
    var activeWordSheet by remember { mutableStateOf<ActiveCueWordSheet?>(null) }
    var lastMinedResult by remember { mutableStateOf<LastMinedResult?>(null) }

    BackHandler(enabled = viewMode != EpisodeViewMode.STUDY) {
        viewMode = EpisodeViewMode.STUDY
    }

    val importFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            localImportError = null
            val contentResult = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?.trimStart('\uFEFF')
                        ?.trim()
                        .orEmpty()
                }
            }
            contentResult.onSuccess { text ->
                if (text.isBlank()) {
                    localImportError = "Selected subtitle file was empty."
                } else {
                    viewModel.processEpisodeManual(episodeId, text)
                }
            }.onFailure { err ->
                localImportError = err.message ?: "Couldn't read subtitle file."
            }
        }
    }

    val importSecondaryTvSubLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val contentResult = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?.trimStart('\uFEFF')
                        ?.trim()
                        .orEmpty()
                }
            }
            contentResult.onSuccess { text ->
                if (text.isNotBlank()) {
                    viewModel.importSecondaryTvSubtitleFile(episodeId, text)
                }
            }
        }
    }

    val epMeta = remember(episodes, episodeId) {
        episodes.firstOrNull { it.episodeId == episodeId }
    }

    val episodeWords = remember(deckCards, episodeId) {
        deckCards.filter { c ->
            c.primaryEpisodeId == episodeId ||
                viewModel.repository.decodeContexts(c).any { it.episodeId == episodeId }
        }.sortedByDescending { c ->
            c.frequency * 10 + (7 - SrsEngine.jlptRank(c.level).coerceAtMost(7)).coerceAtLeast(0)
        }
    }

    LaunchedEffect(episodeId, episodeWords.isNotEmpty(), tvTranslationLang) {
        if (episodeWords.isNotEmpty()) {
            viewModel.ensureEpisodeTimelineLoaded(episodeId)
        }
    }

    LaunchedEffect(isTvSyncForThisEpisode, scoredCues, secondaryTvCues) {
        if (isTvSyncForThisEpisode && (scoredCues.isNotEmpty() || secondaryTvCues.isNotEmpty())) {
            viewModel.tvSyncEngine.updateLoadedCues(scoredCues, secondaryTvCues)
        }
    }

    val userRank = SrsEngine.jlptRank(session?.userLevel)
    val unlearnedWords = remember(episodeWords, userRank) {
        episodeWords.filter { c ->
            val below = userRank in 1..50 && SrsEngine.jlptRank(c.level) < userRank
            SrsEngine.isUnlearnedCandidate(
                hasExistingState = c.hasServerState,
                state = c.state,
                preference = c.preference,
                knownSource = c.knownSource,
                srsDueAtEpochMs = c.srsDueAtEpochMs,
                isBelowUserLevel = below,
            )
        }
    }

    val languageName = when (session?.learningLanguage) {
        "es" -> "Spanish"
        "fr" -> "French"
        "de" -> "German"
        else -> "Japanese"
    }
    val processError = localImportError ?: episodeErrors[episodeId]

    fun openAndStartTvSubtitles() {
        viewMode = EpisodeViewMode.TV_SUBTITLES
        if (!isTvSyncForThisEpisode) {
            viewModel.toggleTvLiveSync(
                episodeId = episodeId,
                currentScoredCues = scoredCues,
                currentSecondaryCues = secondaryTvCues,
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        // Clean Top Bar (No setup gear clutter — TV setup lives in Settings)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = {
                    if (viewMode != EpisodeViewMode.STUDY) {
                        viewMode = EpisodeViewMode.STUDY
                    } else {
                        onBack()
                    }
                }
            ) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            val epTitleSuffix = epMeta?.let {
                val t = it.episodeTitleEn?.takeIf { s -> s.isNotBlank() }
                    ?: it.episodeTitleJp?.takeIf { s -> s.isNotBlank() }
                if (t != null) " · $t" else ""
            }.orEmpty()
            Text(
                text = epMeta?.let { "${it.animeTitle} · Ep ${it.episodeNumber}$epTitleSuffix" } ?: "Episode",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onGoSprint) {
                Icon(Icons.Outlined.Bolt, contentDescription = null, tint = VermilionPrimary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Sprint")
            }
        }

        Spacer(Modifier.height(8.dp))

        if (episodeWords.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = SumiSurface),
                border = BorderStroke(1.dp, SumiBorder),
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (processing) "Extracting $languageName vocabulary…" else "Process this episode",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Auto-fetch $languageName subtitles or import your own .srt / .ass file to build contextual flashcards ranked by episode importance.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = WashiMuted,
                    )
                    if (!processError.isNullOrBlank()) {
                        Text(
                            text = processError,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    Button(
                        onClick = {
                            localImportError = null
                            viewModel.processEpisode(episodeId)
                        },
                        enabled = !processing,
                        colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        if (processing) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Processing in background…")
                        } else {
                            Text("Auto-Fetch & Process Subtitles", fontWeight = FontWeight.SemiBold)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                localImportError = null
                                importFileLauncher.launch("*/*")
                            },
                            enabled = !processing,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            modifier = Modifier.weight(1f).height(46.dp),
                        ) {
                            Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Import .srt/.ass", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = {
                                localImportError = null
                                pasteDialogOpen = true
                            },
                            enabled = !processing,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            modifier = Modifier.weight(1f).height(46.dp),
                        ) {
                            Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Paste Subtitles", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        } else {
            when (viewMode) {
                EpisodeViewMode.BINGO -> {
                    WatchBingoBoardView(
                        episodeWords = episodeWords,
                        onClose = { viewMode = EpisodeViewMode.STUDY },
                        onHapticWin = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                    )
                }

                EpisodeViewMode.TV_SUBTITLES -> {
                    TvSubtitlesLiveView(
                        episodeId = episodeId,
                        state = tvSyncState,
                        isActiveForEpisode = isTvSyncForThisEpisode,
                        hasGeminiKey = tvGeminiKey.isNotBlank(),
                        trackLoading = tvTrackLoading,
                        trackNotice = tvTrackNotice,
                        scoredCues = scoredCues,
                        secondaryCues = secondaryTvCues,
                        episodeWords = episodeWords,
                        onStartSync = ::openAndStartTvSubtitles,
                        onStopSync = {
                            viewModel.tvSyncEngine.stopSync()
                            viewMode = EpisodeViewMode.STUDY
                        },
                        onNudgeOffset = { deltaMs ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            viewModel.tvSyncEngine.nudgeUserOffsetMs(deltaMs)
                        },
                        onResetOffset = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            viewModel.tvSyncEngine.resetUserOffsetMs()
                        },
                        onResync = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            viewModel.tvSyncEngine.resync()
                        },
                        onAiSync = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            viewModel.tvSyncEngine.triggerAiLockNow()
                        },
                        onSelectTrackMode = { mode ->
                            viewModel.selectTvOverlayTrackMode(episodeId, mode, scoredCues)
                        },
                        onImportSecondarySubtitle = {
                            importSecondaryTvSubLauncher.launch("*/*")
                        },
                        onJumpTvToCue = { cue ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (isTvSyncForThisEpisode) {
                                viewModel.tvSyncEngine.manualLockToCueStartMs(cue.startMs)
                            } else {
                                viewModel.toggleTvLiveSync(
                                    episodeId = episodeId,
                                    currentScoredCues = scoredCues,
                                    currentSecondaryCues = secondaryTvCues,
                                    onStarted = {
                                        viewModel.tvSyncEngine.manualLockToCueStartMs(cue.startMs)
                                    },
                                )
                            }
                        },
                        onTapWordInCue = { card, cue ->
                            lastMinedResult = null
                            activeWordSheet = ActiveCueWordSheet(card = card, cue = cue)
                        },
                        onImportEpisodeSubtitleFile = {
                            importFileLauncher.launch("*/*")
                        },
                    )
                }

                EpisodeViewMode.STUDY -> {
                    val knownCount = episodeWords.size - unlearnedWords.size
                    val coveragePct = SrsEngine.computeComprehensionPercent(knownCount, episodeWords.size)
                    val isWatchReady = coveragePct >= SrsEngine.WATCH_READY_COVERAGE_PCT

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SumiSurface,
                        border = BorderStroke(1.dp, if (isWatchReady) JadeSuccess.copy(alpha = 0.5f) else SumiBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (isWatchReady) "🎬 Watch-Ready Comprehension" else "Episode Comprehension",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isWatchReady) JadeSuccess else WashiForeground,
                                )
                                Text(
                                    text = "$coveragePct% ($knownCount/${episodeWords.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isWatchReady) JadeSuccess else VermilionPrimary,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { (coveragePct / 100f).coerceIn(0f, 1f) },
                                color = if (isWatchReady) JadeSuccess else VermilionPrimary,
                                trackColor = SumiElevated,
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp)),
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    val batchSize = unlearnedWords.size.coerceAtMost(SrsEngine.LEARN_BATCH_SIZE)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (batchSize > 0) {
                            Button(
                                onClick = { onStartLearn(episodeId) },
                                colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp),
                            ) {
                                Icon(Icons.Outlined.School, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Learn $batchSize (${unlearnedWords.size} left)",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Button(
                            onClick = ::openAndStartTvSubtitles,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isTvSyncForThisEpisode) JadeSuccess.copy(alpha = 0.20f) else SumiElevated,
                                contentColor = if (isTvSyncForThisEpisode) JadeSuccess else WashiForeground,
                            ),
                            border = BorderStroke(
                                1.2.dp,
                                if (isTvSyncForThisEpisode) JadeSuccess else VermilionPrimary.copy(alpha = 0.65f),
                            ),
                            modifier = Modifier
                                .let { if (batchSize > 0) it.weight(0.9f) else it.fillMaxWidth() }
                                .height(52.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Tv,
                                contentDescription = null,
                                tint = if (isTvSyncForThisEpisode) JadeSuccess else VermilionPrimary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isTvSyncForThisEpisode) "On TV · Open" else "Show on TV",
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onOpenWatchCompanion(episodeId) },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            Icon(
                                Icons.Outlined.Cast,
                                contentDescription = null,
                                tint = WashiMuted,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Tablet Cast", style = MaterialTheme.typography.labelMedium, color = WashiForeground)
                        }

                        OutlinedButton(
                            onClick = { viewMode = EpisodeViewMode.BINGO },
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f).height(40.dp),
                        ) {
                            Icon(
                                Icons.Outlined.GridView,
                                contentDescription = null,
                                tint = WashiMuted,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Watch Bingo", style = MaterialTheme.typography.labelMedium, color = WashiForeground)
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showKnownTab = false },
                            border = BorderStroke(1.dp, if (!showKnownTab) VermilionPrimary else SumiBorder),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("To Learn (${unlearnedWords.size})")
                        }
                        OutlinedButton(
                            onClick = { showKnownTab = true },
                            border = BorderStroke(1.dp, if (showKnownTab) JadeSuccess else SumiBorder),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Known ($knownCount)")
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    val unlearnedSet = remember(unlearnedWords) { unlearnedWords.mapTo(HashSet()) { it.word } }
                    val displayed = if (!showKnownTab) unlearnedWords else episodeWords.filter { it.word !in unlearnedSet }

                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(displayed, key = { it.word }) { item ->
                            val hasAudioClip = remember(item.contextsJson) {
                                viewModel.repository.decodeContexts(item).any { ctx ->
                                    !ctx.audioClipPath.isNullOrBlank() && File(ctx.audioClipPath).exists()
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = SumiSurface,
                                border = BorderStroke(1.dp, SumiBorder),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(item.word, fontWeight = FontWeight.Bold)
                                            if (!item.reading.isNullOrBlank() && item.reading != item.word) {
                                                Text(item.reading, style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                                            }
                                            if (!item.level.isNullOrBlank()) {
                                                Surface(shape = RoundedCornerShape(6.dp), color = SumiElevated) {
                                                    Text(
                                                        item.level.uppercase(),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                                    )
                                                }
                                            }
                                            if (hasAudioClip) {
                                                Surface(
                                                    shape = RoundedCornerShape(6.dp),
                                                    color = JadeSuccess.copy(alpha = 0.16f),
                                                ) {
                                                    Text(
                                                        text = "🎬 Clip",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = JadeSuccess,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = item.meaning,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = WashiMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }

                                    if (!showKnownTab) {
                                        TextButton(onClick = { viewModel.markPriorKnown(item) }) {
                                            Icon(
                                                Icons.Outlined.CheckCircleOutline,
                                                contentDescription = "Mark known",
                                                tint = JadeSuccess,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text("Known", color = JadeSuccess)
                                        }
                                    } else {
                                        TextButton(onClick = { viewModel.restudyCard(item) }) {
                                            Icon(
                                                Icons.AutoMirrored.Outlined.Undo,
                                                contentDescription = "Re-study word",
                                                tint = VermilionPrimary,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text("Re-study", color = VermilionPrimary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val sheet = activeWordSheet
    if (sheet != null) {
        val liveCard = deckCards.firstOrNull { it.word == sheet.card.word } ?: sheet.card
        val canAttachTvAudio = viewModel.tvSyncEngine.isCueAvailableInAudioBuffer(
            episodeId = episodeId,
            cueStartMs = sheet.cue.startMs,
            cueEndMs = sheet.cue.endMs,
        )
        LiveCueWordMiningDialog(
            card = liveCard,
            cue = sheet.cue,
            canAttachLiveTvAudio = canAttachTvAudio,
            lastMinedResult = lastMinedResult?.takeIf { it.card.word == liveCard.word },
            onSpeakTts = {
                viewModel.tts.speak(
                    liveCard.reading ?: liveCard.word,
                    session?.learningLanguage ?: "ja",
                )
            },
            onPlaySavedClip = { path ->
                viewModel.clipAudioPlayer.playFile(path)
            },
            onMineWithAudio = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                viewModel.mineWordFromLiveCue(
                    card = liveCard,
                    cue = sheet.cue,
                    episodeId = episodeId,
                    episodeMeta = epMeta,
                    includeTvAudio = true,
                ) { prevSnap, audioPath ->
                    lastMinedResult = LastMinedResult(liveCard, prevSnap, audioPath)
                }
            },
            onMineWithoutAudio = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                viewModel.mineWordFromLiveCue(
                    card = liveCard,
                    cue = sheet.cue,
                    episodeId = episodeId,
                    episodeMeta = epMeta,
                    includeTvAudio = false,
                ) { prevSnap, _ ->
                    lastMinedResult = LastMinedResult(liveCard, prevSnap, null)
                }
            },
            onMarkKnown = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                viewModel.markPriorKnown(liveCard)
                activeWordSheet = null
            },
            onUndoMine = { res ->
                viewModel.restoreSnapshot(res.card, res.prevSnapshot)
                lastMinedResult = null
            },
            onDismiss = {
                viewModel.clipAudioPlayer.stop()
                activeWordSheet = null
            },
        )
    }

    if (pasteDialogOpen) {
        AlertDialog(
            onDismissRequest = { pasteDialogOpen = false },
            containerColor = SumiSurface,
            title = { Text("Paste Subtitle Text") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Paste .srt, .ass, .vtt, or plain $languageName dialogue lines below.",
                        style = MaterialTheme.typography.labelMedium,
                        color = WashiMuted,
                    )
                    OutlinedTextField(
                        value = pastedSubtitles,
                        onValueChange = { pastedSubtitles = it },
                        placeholder = { Text("Paste subtitles here…") },
                        minLines = 6,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val text = pastedSubtitles.trim()
                        if (text.isNotEmpty()) {
                            pasteDialogOpen = false
                            pastedSubtitles = ""
                            viewModel.processEpisodeManual(episodeId, text)
                        }
                    },
                    enabled = pastedSubtitles.isNotBlank() && !processing,
                    colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                ) {
                    Text("Extract Vocabulary")
                }
            },
            dismissButton = {
                TextButton(onClick = { pasteDialogOpen = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/**
 * Clean, distraction-free TV Subtitles controller + auto-scrolling live script:
 * - Simple status header + 1-tap `Japanese | Smart | English | Both` pill bar + `−0.5s / +0.5s` nudge.
 * - Clean, readable script where tapping any line jumps the TV straight to that timestamp, and
 *   tappable vocabulary pills appear ONLY on the currently active/selected line!
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvSubtitlesLiveView(
    episodeId: String,
    state: TvSyncUiState,
    isActiveForEpisode: Boolean,
    hasGeminiKey: Boolean,
    trackLoading: Boolean,
    trackNotice: String?,
    scoredCues: List<ScoredCue>,
    secondaryCues: List<RawTimedCue>,
    episodeWords: List<WordCardEntity>,
    onStartSync: () -> Unit,
    onStopSync: () -> Unit,
    onNudgeOffset: (Long) -> Unit,
    onResetOffset: () -> Unit,
    onResync: () -> Unit,
    onAiSync: () -> Unit,
    onSelectTrackMode: (TvOverlayTrackMode) -> Unit,
    onImportSecondarySubtitle: () -> Unit,
    onJumpTvToCue: (ScoredCue) -> Unit,
    onTapWordInCue: (WordCardEntity, ScoredCue) -> Unit,
    onImportEpisodeSubtitleFile: () -> Unit,
) {
    val listState = rememberLazyListState()
    var manuallySelectedCueIndex by remember { mutableIntStateOf(-1) }

    val activeIdx = if (isActiveForEpisode) state.activePrimaryCueIndex else -1
    val inspectedIdx = if (activeIdx >= 0) activeIdx else manuallySelectedCueIndex

    LaunchedEffect(activeIdx, isActiveForEpisode) {
        if (isActiveForEpisode && activeIdx in scoredCues.indices) {
            manuallySelectedCueIndex = activeIdx
            val targetScroll = (activeIdx - 2).coerceAtLeast(0)
            listState.animateScrollToItem(targetScroll)
        }
    }

    val (dotColor, statusHeadline) = when {
        !isActiveForEpisode -> WashiMuted to "TV Subtitles Off"
        state.phase == TvSyncPhase.LOCKED -> JadeSuccess to "Showing on TV · ${formatCueTimestamp(state.effectiveDisplayMs)}"
        state.phase == TvSyncPhase.PAUSED -> WashiMuted to "TV Paused · ${formatCueTimestamp(state.effectiveDisplayMs)}"
        state.phase == TvSyncPhase.ERROR -> CrimsonAgain to "Can't reach TV (check Settings)"
        else -> AmberAccent to "Listening to TV… (or tap a line below)"
    }

    val transLabel = when (state.translationTrackLang.lowercase(Locale.US)) {
        "de" -> "German"
        "es" -> "Spanish"
        "fr" -> "French"
        else -> "English"
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Clean Top Player Card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = SumiSurface,
            border = BorderStroke(1.dp, dotColor.copy(alpha = 0.50f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Row 1: Calm Status + Audio Pulse + Stop
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(dotColor),
                        )
                        Text(
                            text = statusHeadline,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = WashiForeground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isActiveForEpisode && state.phase != TvSyncPhase.PAUSED && state.phase != TvSyncPhase.ERROR) {
                            val level = (state.rawRms / 1800f).coerceIn(0.08f, 1f)
                            Box(
                                modifier = Modifier
                                    .width(34.dp)
                                    .height(5.dp)
                                    .clip(CircleShape)
                                    .background(SumiElevated),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(level)
                                        .background(if (state.speechProb >= 0.35f) JadeSuccess else AmberAccent),
                                )
                            }
                        }
                    }

                    if (isActiveForEpisode) {
                        Surface(
                            onClick = onStopSync,
                            shape = RoundedCornerShape(10.dp),
                            color = CrimsonAgain.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, CrimsonAgain.copy(alpha = 0.45f)),
                        ) {
                            Text(
                                text = "Stop",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = CrimsonAgain,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    } else {
                        Button(
                            onClick = onStartSync,
                            colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Text("Start", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                // Row 2: Simple 4-Pill Track Choice (What appears on the TV)
                val trackPills = listOf(
                    TvOverlayTrackMode.PRIMARY to "Japanese",
                    TvOverlayTrackMode.PRIMARY_AUTO_HIDE to "Smart",
                    TvOverlayTrackMode.TRANSLATION to transLabel,
                    TvOverlayTrackMode.DUAL to "Both",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((mode, label) in trackPills) {
                        val selected = state.overlayTrackMode == mode
                        Surface(
                            onClick = { onSelectTrackMode(mode) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) VermilionPrimary.copy(alpha = 0.22f) else SumiElevated,
                            border = BorderStroke(
                                1.dp,
                                if (selected) VermilionPrimary else SumiBorder,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) WashiForeground else WashiMuted,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                            )
                        }
                    }
                }

                // Row 3: Minimal Timing Nudge (−0.5s / +0.5s) + Re-sync / Optional AI Match
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SimpleActionPill(label = "−0.5s", onClick = { onNudgeOffset(-500L) })
                        if (state.userOffsetMs != 0L) {
                            val sign = if (state.userOffsetMs > 0) "+" else ""
                            SimpleActionPill(
                                label = String.format(Locale.US, "%s%.1fs", sign, state.userOffsetMs / 1000.0),
                                highlight = true,
                                onClick = onResetOffset,
                            )
                        }
                        SimpleActionPill(label = "+0.5s", onClick = { onNudgeOffset(500L) })
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if ((state.overlayTrackMode == TvOverlayTrackMode.TRANSLATION ||
                                state.overlayTrackMode == TvOverlayTrackMode.DUAL) &&
                            state.secondaryCueCount == 0
                        ) {
                            if (trackLoading) {
                                Text(
                                    text = "Fetching $transLabel…",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = WashiMuted,
                                )
                            } else {
                                SimpleActionPill(
                                    label = "Load .srt",
                                    onClick = onImportSecondarySubtitle,
                                )
                            }
                        }

                        if (hasGeminiKey && isActiveForEpisode && state.phase == TvSyncPhase.SEARCHING) {
                            Surface(
                                onClick = onAiSync,
                                shape = RoundedCornerShape(8.dp),
                                color = VermilionPrimary.copy(alpha = 0.18f),
                                border = BorderStroke(1.dp, VermilionPrimary.copy(alpha = 0.55f)),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (state.aiLockBusy) {
                                        CircularProgressIndicator(
                                            strokeWidth = 1.6.dp,
                                            color = VermilionPrimary,
                                            modifier = Modifier.size(12.dp),
                                        )
                                    } else {
                                        Icon(
                                            Icons.Outlined.AutoAwesome,
                                            contentDescription = null,
                                            tint = VermilionPrimary,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                    Text(
                                        text = "Match Now",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }

                        SimpleActionPill(label = "Re-sync", onClick = onResync)
                    }
                }

                val importantNotice = state.errorMessage ?: trackNotice
                if (!importantNotice.isNullOrBlank()) {
                    Text(
                        text = importantNotice,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.errorMessage != null) CrimsonAgain else WashiMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Clean Live Script List
        if (scoredCues.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = SumiSurface,
                border = BorderStroke(1.dp, SumiBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Loading subtitle timeline…",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = "Import a timed .srt or .ass file if this episode has no timestamps yet.",
                        style = MaterialTheme.typography.labelMedium,
                        color = WashiMuted,
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton(
                        onClick = onImportEpisodeSubtitleFile,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, SumiBorder),
                    ) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import .srt / .ass")
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                itemsIndexed(scoredCues, key = { idx, c -> "${episodeId}_${idx}_${c.startMs}" }) { index, cue ->
                    val isLiveLine = isActiveForEpisode && index == activeIdx
                    val isExpandedForWords = isLiveLine || index == inspectedIdx

                    val secondaryMatchText = remember(secondaryCues, cue.startMs, cue.endMs) {
                        findBestMatchingSecondaryCueText(secondaryCues, cue.startMs, cue.endMs)
                    }
                    val displayTranslation = secondaryMatchText?.takeIf { it.isNotBlank() }
                        ?: cue.translationEn.takeIf { it.isNotBlank() }

                    // Subtle inline color tinting for unknown/learning words — zero box clutter!
                    val styledDialogue = remember(cue.text, cue.tokens) {
                        buildAnnotatedString {
                            append(cue.text)
                            for (tok in cue.tokens) {
                                val start = tok.startOffset.coerceIn(0, cue.text.length)
                                val end = (tok.startOffset + tok.length).coerceIn(start, cue.text.length)
                                if (end > start) {
                                    when (tok.familiarity) {
                                        WordFamiliarity.UNKNOWN -> addStyle(
                                            SpanStyle(color = VermilionPrimary, fontWeight = FontWeight.SemiBold),
                                            start,
                                            end,
                                        )
                                        WordFamiliarity.FRAGILE -> addStyle(
                                            SpanStyle(color = AmberAccent),
                                            start,
                                            end,
                                        )
                                        WordFamiliarity.MATURE -> Unit
                                    }
                                }
                            }
                        }
                    }

                    Surface(
                        onClick = {
                            manuallySelectedCueIndex = index
                            onJumpTvToCue(cue)
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = if (isLiveLine) JadeSuccess.copy(alpha = 0.10f) else SumiSurface.copy(alpha = 0.72f),
                        border = BorderStroke(
                            width = if (isLiveLine) 1.5.dp else 0.8.dp,
                            color = if (isLiveLine) JadeSuccess else SumiBorder.copy(alpha = 0.65f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Text(
                                    text = if (isLiveLine) "▶ ${formatCueTimestamp(cue.startMs)}" else formatCueTimestamp(cue.startMs),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (isLiveLine) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isLiveLine) JadeSuccess else WashiMuted,
                                    modifier = Modifier.padding(top = 3.dp),
                                )

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = styledDialogue,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (isLiveLine) FontWeight.Medium else FontWeight.Normal,
                                        color = WashiForeground,
                                    )
                                    if (!displayTranslation.isNullOrBlank()) {
                                        Text(
                                            text = displayTranslation,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = WashiMuted,
                                        )
                                    }
                                }
                            }

                            // Tappable vocabulary pills ONLY on the active / tapped line
                            if (isExpandedForWords) {
                                val lineCards = remember(cue.tokens, cue.text, episodeWords) {
                                    if (cue.tokens.isNotEmpty()) {
                                        cue.tokens
                                            .distinctBy { it.word }
                                            .sortedBy {
                                                when (it.familiarity) {
                                                    WordFamiliarity.UNKNOWN -> 0
                                                    WordFamiliarity.FRAGILE -> 1
                                                    WordFamiliarity.MATURE -> 2
                                                }
                                            }
                                            .map { it.card to it.familiarity }
                                    } else {
                                        episodeWords
                                            .filter { it.word.isNotBlank() && cue.text.contains(it.word) }
                                            .take(6)
                                            .map { card ->
                                                val fam = when {
                                                    card.knownSource == "prior" || card.srsLevel >= 3 -> WordFamiliarity.MATURE
                                                    card.knownSource == "learned" || card.state == "learning" -> WordFamiliarity.FRAGILE
                                                    else -> WordFamiliarity.UNKNOWN
                                                }
                                                card to fam
                                            }
                                    }
                                }

                                if (lineCards.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.padding(top = 2.dp),
                                    ) {
                                        for ((card, fam) in lineCards) {
                                            val borderCol = when (fam) {
                                                WordFamiliarity.UNKNOWN -> VermilionPrimary.copy(alpha = 0.7f)
                                                WordFamiliarity.FRAGILE -> AmberAccent.copy(alpha = 0.65f)
                                                WordFamiliarity.MATURE -> SumiBorder
                                            }
                                            Surface(
                                                onClick = { onTapWordInCue(card, cue) },
                                                shape = RoundedCornerShape(8.dp),
                                                color = SumiElevated,
                                                border = BorderStroke(1.dp, borderCol),
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    Text(
                                                        text = card.word,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                    )
                                                    if (!card.reading.isNullOrBlank() && card.reading != card.word) {
                                                        Text(
                                                            text = card.reading,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = WashiMuted,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SimpleActionPill(
    label: String,
    highlight: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (highlight) AmberAccent.copy(alpha = 0.16f) else SumiElevated,
        border = BorderStroke(1.dp, if (highlight) AmberAccent.copy(alpha = 0.55f) else SumiBorder),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (highlight) AmberAccent else WashiForeground,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun LiveCueWordMiningDialog(
    card: WordCardEntity,
    cue: ScoredCue,
    canAttachLiveTvAudio: Boolean,
    lastMinedResult: LastMinedResult?,
    onSpeakTts: () -> Unit,
    onPlaySavedClip: (String) -> Unit,
    onMineWithAudio: () -> Unit,
    onMineWithoutAudio: () -> Unit,
    onMarkKnown: () -> Unit,
    onUndoMine: (LastMinedResult) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SumiSurface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (!card.reading.isNullOrBlank() && card.reading != card.word) {
                        Text(
                            text = card.reading,
                            style = MaterialTheme.typography.labelMedium,
                            color = VermilionPrimary,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = card.word,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        if (!card.level.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = SumiElevated,
                            ) {
                                Text(
                                    text = card.level.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = onSpeakTts) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = "Play pronunciation",
                        tint = WashiForeground,
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = card.meaning,
                    style = MaterialTheme.typography.titleMedium,
                    color = WashiForeground,
                )
                if (card.partOfSpeech.isNotBlank()) {
                    Text(
                        text = card.partOfSpeech,
                        style = MaterialTheme.typography.labelMedium,
                        color = WashiMuted,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = SumiBackground.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, SumiBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        HighlightedSentenceText(
                            sentence = cue.text,
                            targetWord = card.word,
                        )
                        if (cue.translationEn.isNotBlank()) {
                            Text(
                                text = cue.translationEn,
                                style = MaterialTheme.typography.bodySmall,
                                color = WashiMuted,
                            )
                        }
                    }
                }

                if (lastMinedResult != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = JadeSuccess.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = if (!lastMinedResult.savedAudioPath.isNullOrBlank()) {
                                    "✓ Saved to SRS with TV audio clip!"
                                } else {
                                    "✓ Saved to SRS!"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = JadeSuccess,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!lastMinedResult.savedAudioPath.isNullOrBlank()) {
                                    OutlinedButton(
                                        onClick = { onPlaySavedClip(lastMinedResult.savedAudioPath) },
                                        border = BorderStroke(1.dp, JadeSuccess),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Icon(
                                            Icons.Outlined.PlayArrow,
                                            contentDescription = null,
                                            tint = JadeSuccess,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("Play Clip", style = MaterialTheme.typography.labelMedium, color = JadeSuccess)
                                    }
                                }
                                TextButton(onClick = { onUndoMine(lastMinedResult) }) {
                                    Text("Undo", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                } else {
                    if (canAttachLiveTvAudio) {
                        Button(
                            onClick = onMineWithAudio,
                            colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        ) {
                            Icon(Icons.Outlined.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Save Word + TV Audio", fontWeight = FontWeight.SemiBold)
                        }
                    }

                    OutlinedButton(
                        onClick = onMineWithoutAudio,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(
                            1.dp,
                            if (canAttachLiveTvAudio) SumiBorder else VermilionPrimary.copy(alpha = 0.75f),
                        ),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                    ) {
                        Text(
                            text = if (canAttachLiveTvAudio) "Save Word Only" else "Save to SRS",
                            fontWeight = FontWeight.SemiBold,
                            color = WashiForeground,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        },
        dismissButton = {
            if (lastMinedResult == null && card.knownSource != "prior") {
                TextButton(onClick = onMarkKnown) {
                    Text("Mark Known", color = JadeSuccess)
                }
            }
        },
    )
}

private fun formatCueTimestamp(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

private fun findBestMatchingSecondaryCueText(
    secondaryCues: List<RawTimedCue>,
    startMs: Long,
    endMs: Long,
): String? {
    if (secondaryCues.isEmpty()) return null
    val windowStart = (startMs - 550L).coerceAtLeast(0L)
    val windowEnd = endMs + 550L

    var low = 0
    var high = secondaryCues.lastIndex
    var firstCandidate = secondaryCues.size
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (secondaryCues[mid].endMs >= windowStart) {
            firstCandidate = mid
            high = mid - 1
        } else {
            low = mid + 1
        }
    }

    var bestCue: RawTimedCue? = null
    var bestOverlap = Long.MIN_VALUE
    var idx = firstCandidate
    while (idx < secondaryCues.size) {
        val sec = secondaryCues[idx]
        if (sec.startMs > windowEnd) break
        val overlap = minOf(endMs, sec.endMs) - maxOf(startMs, sec.startMs)
        if (overlap > bestOverlap && overlap >= -450L) {
            bestOverlap = overlap
            bestCue = sec
        }
        idx++
    }
    return bestCue?.text
}

@Composable
private fun WatchBingoBoardView(
    episodeWords: List<WordCardEntity>,
    onClose: () -> Unit,
    onHapticWin: () -> Unit,
) {
    var boardSeed by remember { mutableIntStateOf(0) }
    var showReading by remember { mutableStateOf(true) }
    var showMeaning by remember { mutableStateOf(false) }

    val candidatePool = remember(episodeWords) {
        val studiedFirst = episodeWords.filter { it.knownSource == "learned" || it.state == "learning" }
        val rest = episodeWords.filter { it.knownSource != "learned" && it.state != "learning" }
        (studiedFirst + rest).distinctBy { it.word }
    }

    val boardWords = remember(candidatePool, boardSeed) {
        if (candidatePool.isEmpty()) emptyList()
        else {
            val shuffled = candidatePool.shuffled(kotlin.random.Random(System.currentTimeMillis() + boardSeed))
            val eight = buildList {
                while (size < 8) {
                    addAll(shuffled.take(8 - size))
                }
            }
            eight
        }
    }

    val hits = remember(boardWords) {
        mutableStateListOf(false, false, false, false, true, false, false, false, false)
    }

    val winningLines = remember {
        listOf(
            listOf(0, 1, 2),
            listOf(3, 4, 5),
            listOf(6, 7, 8),
            listOf(0, 3, 6),
            listOf(1, 4, 7),
            listOf(2, 5, 8),
            listOf(0, 4, 8),
            listOf(2, 4, 6),
        )
    }
    val completedLines = winningLines.filter { line -> line.all { hits[it] } }
    val winningIndices = completedLines.flatten().toSet()

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = SumiSurface,
            border = BorderStroke(1.dp, if (completedLines.isNotEmpty()) JadeSuccess else SumiBorder),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (completedLines.isNotEmpty()) "🎉 BINGO! (${completedLines.size} line${if (completedLines.size > 1) "s" else ""})" else "Watch Mode · Live Anime Bingo",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (completedLines.isNotEmpty()) JadeSuccess else WashiForeground,
                    )
                    TextButton(onClick = onClose) {
                        Text("Word List")
                    }
                }
                Text(
                    text = "Listen for these words while watching the episode and tap each tile as you spot it.",
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { showReading = !showReading },
                border = BorderStroke(1.dp, if (showReading) VermilionPrimary else SumiBorder),
                modifier = Modifier.weight(1f),
            ) {
                Text(if (showReading) "かな ON" else "かな OFF", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = { showMeaning = !showMeaning },
                border = BorderStroke(1.dp, if (showMeaning) VermilionPrimary else SumiBorder),
                modifier = Modifier.weight(1f),
            ) {
                Text(if (showMeaning) "Meaning ON" else "Meaning OFF", style = MaterialTheme.typography.labelMedium)
            }
            OutlinedButton(
                onClick = { boardSeed++ },
                border = BorderStroke(1.dp, SumiBorder),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Shuffle", modifier = Modifier.size(16.dp))
            }
        }

        Column(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (row in 0 until 3) {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (col in 0 until 3) {
                        val idx = row * 3 + col
                        val isCenter = idx == 4
                        val card = if (idx < 4) boardWords.getOrNull(idx) else boardWords.getOrNull(idx - 1)
                        val isHit = hits[idx]
                        val isWinning = idx in winningIndices

                        Surface(
                            onClick = {
                                if (!isCenter) {
                                    val prevLines = winningLines.count { l -> l.all { hits[it] } }
                                    hits[idx] = !hits[idx]
                                    val newLines = winningLines.count { l -> l.all { hits[it] } }
                                    if (newLines > prevLines) onHapticWin()
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            color = when {
                                isWinning -> JadeSuccess.copy(alpha = 0.22f)
                                isHit -> VermilionPrimary.copy(alpha = 0.18f)
                                else -> SumiSurface
                            },
                            border = BorderStroke(
                                1.5.dp,
                                when {
                                    isWinning -> JadeSuccess
                                    isHit -> VermilionPrimary
                                    else -> SumiBorder
                                },
                            ),
                            modifier = Modifier.weight(1f).fillMaxSize(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(8.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                if (isCenter) {
                                    Text("★", style = MaterialTheme.typography.headlineMedium, color = AmberAccent)
                                    Text("FREE", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                                } else if (card != null) {
                                    if (showReading && !card.reading.isNullOrBlank() && card.reading != card.word) {
                                        Text(
                                            text = card.reading,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = VermilionPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = card.word,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (showMeaning) {
                                        Text(
                                            text = card.meaning,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = WashiMuted,
                                            textAlign = TextAlign.Center,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
