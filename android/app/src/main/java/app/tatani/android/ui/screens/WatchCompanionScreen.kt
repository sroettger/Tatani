package app.tatani.android.ui.screens

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.CastConnected
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.domain.SrsEngine
import app.tatani.android.tvsync.TvOverlayTrackMode
import app.tatani.android.tvsync.TvSyncPhase
import app.tatani.android.tvsync.TvSyncUiState
import app.tatani.android.ui.ExplainPanelState
import app.tatani.android.ui.WatchCompanionViewModel
import app.tatani.android.ui.theme.AmberAccent
import app.tatani.android.ui.theme.CrimsonAgain
import app.tatani.android.ui.theme.JadeSuccess
import app.tatani.android.ui.theme.VermilionPrimary
import app.tatani.android.ui.theme.WashiForeground
import app.tatani.android.ui.theme.WashiMuted
import app.tatani.android.watch.AnnotatedCueSegment
import app.tatani.android.watch.CueWordToken
import app.tatani.android.watch.LineDisplayMode
import app.tatani.android.watch.LookaheadAlert
import app.tatani.android.watch.LookaheadPhase
import app.tatani.android.watch.RawTimedCue
import app.tatani.android.watch.ScoredCue
import app.tatani.android.watch.VoiceInputPhase
import app.tatani.android.watch.WatchComprehensionEngine
import app.tatani.android.watch.WordFamiliarity
import app.tatani.android.watch.cast.CastConnectionPhase
import app.tatani.android.watch.cast.ClockSourceMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val WatchCinemaBg = Color(0xFF07080B)
private val WatchPanelBg = Color(0xFF10131B)
private val WatchPanelElevated = Color(0xFF181D29)
private val WatchSubtleBorder = Color(0xFF23293A)
private val WatchDimText = Color(0xFF677086)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WatchCompanionScreen(
    episodeId: String,
    onBack: () -> Unit,
    watchViewModel: WatchCompanionViewModel = viewModel(),
) {
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // Keep phone/tablet screen awake for the entire Watch Companion session
    DisposableEffect(view, context) {
        val prevKeepOn = view.keepScreenOn
        view.keepScreenOn = true
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            view.keepScreenOn = prevKeepOn
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    LaunchedEffect(episodeId) {
        watchViewModel.bindEpisode(episodeId)
    }

    val episodeMeta by watchViewModel.episodeMeta.collectAsState()
    val scoredCues by watchViewModel.scoredTimeline.collectAsState()
    val alignedSecondaryCues by watchViewModel.alignedSecondaryTvCues.collectAsState()
    val justLearnedWords by watchViewModel.justLearnedWords.collectAsState()
    val castState by watchViewModel.castState.collectAsState()
    val tvSyncState by watchViewModel.tvSyncState.collectAsState()
    val tvTrackLoading by watchViewModel.tvTrackLoading.collectAsState()
    val tvTrackNotice by watchViewModel.tvTrackNotice.collectAsState()
    val tvTranslationLang by watchViewModel.sessionStore.tvTranslationLang.collectAsState()
    val tvGeminiKey by watchViewModel.sessionStore.tvGeminiApiKey.collectAsState()
    val clockSnapshot by watchViewModel.clockSnapshot.collectAsState()
    val forceManualClock by watchViewModel.forceManualClock.collectAsState()
    val maturityDays by watchViewModel.maturityThresholdDays.collectAsState()
    val autoPauseTv by watchViewModel.autoPauseTv.collectAsState()
    val loadingCues by watchViewModel.loadingCues.collectAsState()
    val cuesError by watchViewModel.cuesError.collectAsState()
    val forcedRevealIdx by watchViewModel.forcedRevealCueIndex.collectAsState()
    val expandedKnownCueIndices by watchViewModel.expandedKnownCueIndices.collectAsState()
    val playingPreviewCueIndex by watchViewModel.playingPreviewCueIndex.collectAsState()
    val selectedWordCard by watchViewModel.selectedWordCard.collectAsState()
    val selectedWordCue by watchViewModel.selectedWordCue.collectAsState()
    val lastSavedClipPath by watchViewModel.lastSavedClipPath.collectAsState()
    val undoMutation by watchViewModel.undoMutation.collectAsState()
    val dismissedLookaheadKeys by watchViewModel.dismissedLookaheadKeys.collectAsState()
    val missedFeedback by watchViewModel.missedFeedback.collectAsState()
    val explainState by watchViewModel.explainState.collectAsState()
    val voicePhase by watchViewModel.voicePhase.collectAsState()
    val voicePartial by watchViewModel.voicePartialText.collectAsState()
    val voiceError by watchViewModel.voiceError.collectAsState()

    val isTvActiveForThisEpisode = tvSyncState.active && tvSyncState.episodeId == episodeId
    val isTvVoiceDriving = isTvActiveForThisEpisode && !tvSyncState.usingCastClock && !forceManualClock
    val canControlCastMedia = !forceManualClock && castState.canControlMedia

    var castDialogOpen by remember { mutableStateOf(false) }
    var transcriptDialogOpen by remember { mutableStateOf(false) }
    var maturityDialogOpen by remember { mutableStateOf(false) }

    // Frame-accurate 60 fps interpolated clock
    var nowElapsedMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(clockSnapshot) {
        nowElapsedMs = SystemClock.elapsedRealtime()
        if (clockSnapshot.isPlaying) {
            while (isActive) {
                withFrameNanos {
                    nowElapsedMs = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    val rawVideoMs = clockSnapshot.computeRawVideoMs(nowElapsedMs)
    val effectiveCueMs = clockSnapshot.computeEffectiveCueMs(nowElapsedMs)

    LaunchedEffect(effectiveCueMs / 100L) {
        watchViewModel.onPlaybackFrameTick(effectiveCueMs)
    }

    // Auto-clear missed lookahead toast after 4s
    LaunchedEffect(missedFeedback) {
        if (missedFeedback != null) {
            delay(4_000L)
            watchViewModel.clearMissedFeedback()
        }
    }

    // Auto-clear undo banner after 6s
    LaunchedEffect(undoMutation) {
        if (undoMutation != null) {
            delay(6_000L)
            watchViewModel.dismissUndoBanner()
        }
    }

    val subtitleFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?.trimStart('\uFEFF')
                        ?.trim()
                        .orEmpty()
                }.getOrDefault("")
            }
            if (content.isNotBlank()) {
                watchViewModel.importLocalSubtitles(content)
            }
        }
    }

    val secondarySubtitleFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?.trimStart('\uFEFF')
                        ?.trim()
                        .orEmpty()
                }.getOrDefault("")
            }
            if (content.isNotBlank()) {
                watchViewModel.importSecondaryTvSubtitleFile(content)
            }
        }
    }

    var pendingVoiceEffectiveMs by remember { mutableLongStateOf(0L) }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            watchViewModel.onVoiceQuestionButtonTapped(pendingVoiceEffectiveMs)
        }
    }

    fun launchPushToTalk() {
        val hasMicPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMicPerm) {
            watchViewModel.onVoiceQuestionButtonTapped(effectiveCueMs)
        } else {
            pendingVoiceEffectiveMs = effectiveCueMs
            if (autoPauseTv) {
                watchViewModel.pausePlaybackImmediate()
            }
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val recentOrActiveIndex = remember(scoredCues, effectiveCueMs) {
        WatchComprehensionEngine.findMostRecentOrActiveCueIndex(scoredCues, effectiveCueMs)
    }

    // Precompute O(1) direct English translation map across all cues
    val translationsByCueIndex = remember(scoredCues, alignedSecondaryCues) {
        if (scoredCues.isEmpty()) emptyMap()
        else {
            val out = HashMap<Int, String>(scoredCues.size)
            for (cue in scoredCues) {
                val direct = cue.translationEn.takeIf { it.isNotBlank() }
                    ?: findMatchingAlignedTranslation(cue, alignedSecondaryCues)
                if (!direct.isNullOrBlank()) {
                    out[cue.cueIndex] = direct
                }
            }
            out
        }
    }

    val lookaheadAlert: LookaheadAlert? = remember(
        scoredCues,
        effectiveCueMs / 200L,
        justLearnedWords,
        dismissedLookaheadKeys,
    ) {
        WatchComprehensionEngine.scanLookaheadAlert(
            cues = scoredCues,
            timeMs = effectiveCueMs,
            justLearnedWords = justLearnedWords,
            dismissedEventKeys = dismissedLookaheadKeys,
        )
    }

    val episodeEndMs = remember(scoredCues, clockSnapshot.durationMs) {
        val lastCueEnd = scoredCues.lastOrNull()?.endMs ?: 0L
        maxOf(clockSnapshot.durationMs ?: 0L, lastCueEnd, 1_440_000L)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchCinemaBg)
            .systemBarsPadding(),
    ) {
        val isLandscapeTablet = maxWidth >= 700.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = if (isLandscapeTablet) 20.dp else 12.dp, vertical = 8.dp),
        ) {
            // 1. Clean, Decluttered Top Header (with 1-tap Auto-pause Toggle!)
            WatchTopHudBar(
                episodeTitle = episodeMeta?.let { "${it.animeTitle} · Ep ${it.episodeNumber}" } ?: "Watch Companion",
                effectiveCueMs = effectiveCueMs,
                subtitleOffsetMs = clockSnapshot.subtitleOffsetMs,
                autoPauseTv = autoPauseTv,
                showAutoPausePill = castState.isConnected || isLandscapeTablet,
                castConnected = castState.isConnected,
                castConnecting = castState.phase == CastConnectionPhase.CONNECTING,
                syncLabel = when {
                    castState.isConnected && clockSnapshot.autoDrmFallback -> "DRM Manual"
                    castState.isConnected && !forceManualClock ->
                        castState.deviceName ?: "Cast"
                    isTvVoiceDriving -> when (tvSyncState.phase) {
                        TvSyncPhase.LOCKED -> "TV Synced"
                        TvSyncPhase.PAUSED -> "TV Paused"
                        TvSyncPhase.SEARCHING -> "Syncing…"
                        else -> "Sync"
                    }
                    else -> "Sync & Cast"
                },
                isLiveSynced = (castState.isConnected && !forceManualClock && clockSnapshot.mode == ClockSourceMode.CAST_LIVE) ||
                    (isTvVoiceDriving && tvSyncState.phase == TvSyncPhase.LOCKED),
                onBack = onBack,
                onToggleAutoPause = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    watchViewModel.setAutoPauseTv(!autoPauseTv)
                },
                onOpenTranscriptSync = { transcriptDialogOpen = true },
                onOpenSyncSettings = {
                    watchViewModel.startCastDiscovery()
                    castDialogOpen = true
                },
            )

            // 1b. Clean 1-Row TV Screen Subtitles Mode Selector (Off | Smart EN | English | JP + EN | Japanese)
            TvScreenSubtitlesBar(
                isTvActive = isTvActiveForThisEpisode,
                tvState = tvSyncState,
                translationLang = tvTranslationLang,
                hasSecondaryCues = alignedSecondaryCues.isNotEmpty(),
                trackLoading = tvTrackLoading,
                trackNotice = tvTrackNotice,
                hasGeminiKey = tvGeminiKey.isNotBlank(),
                onSelectMode = { mode ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    watchViewModel.selectTvScreenMode(mode)
                },
                onResyncVoice = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    watchViewModel.resyncTvVoice()
                },
                onTriggerAiMatch = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    watchViewModel.triggerTvAiLockNow()
                },
                onImportTranslationSrt = {
                    secondarySubtitleFileLauncher.launch("*/*")
                },
                modifier = Modifier.padding(top = 6.dp),
            )

            // 2. "Just Learned" Lookahead Heads-Up Banner (5-7s pre-speech + speaking grade)
            AnimatedVisibility(
                visible = lookaheadAlert != null,
                enter = slideInVertically { -it / 2 } + fadeIn(),
                exit = slideOutVertically { -it / 2 } + fadeOut(),
            ) {
                val alert = lookaheadAlert
                if (alert != null) {
                    LookaheadHeadsUpBanner(
                        alert = alert,
                        onCaught = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            watchViewModel.gradeLookahead(alert, caught = true)
                        },
                        onMissed = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            watchViewModel.gradeLookahead(alert, caught = false)
                        },
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }

            // Brief reveal pill when learner taps "Missed" on a Lookahead banner
            AnimatedVisibility(visible = missedFeedback != null) {
                val fb = missedFeedback
                if (fb != null) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WatchPanelElevated,
                        border = BorderStroke(1.dp, VermilionPrimary.copy(alpha = 0.6f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = buildString {
                                    append(fb.word)
                                    if (!fb.reading.isNullOrBlank() && fb.reading != fb.word) {
                                        append(" (${fb.reading})")
                                    }
                                    append(" — ")
                                    append(fb.meaning)
                                    append(" · Re-queued 4h")
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = WashiForeground,
                                modifier = Modifier.weight(1f),
                            )
                            if (undoMutation != null) {
                                TextButton(onClick = {
                                    watchViewModel.clearMissedFeedback()
                                    watchViewModel.undoLastWordMutation()
                                }) {
                                    Text("Undo", color = AmberAccent)
                                }
                            }
                        }
                    }
                }
            }

            // 3. Main Area: Persistent Rolling Dialogue Feed (+ Split-Screen Explain Drawer on Tablet)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(if (isLandscapeTablet && explainState.isOpen) 0.54f else 1f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (scoredCues.isEmpty()) {
                            EmptyOrLoadingTimelineCard(
                                loading = loadingCues,
                                error = cuesError,
                                onAutoSync = { watchViewModel.loadEpisodeCues(forceRefresh = true) },
                                onImportFile = { subtitleFileLauncher.launch("*/*") },
                            )
                        } else {
                            RollingDialogueFeed(
                                episodeId = episodeId,
                                allCues = scoredCues,
                                recentOrActiveIndex = recentOrActiveIndex,
                                forcedRevealIdx = forcedRevealIdx,
                                expandedKnownIndices = expandedKnownCueIndices,
                                playingPreviewCueIndex = playingPreviewCueIndex,
                                translationsByCueIndex = translationsByCueIndex,
                                maturityDays = maturityDays,
                                lookaheadWord = lookaheadAlert?.word,
                                isLandscapeTablet = isLandscapeTablet,
                                isWaitingForTvVoice = isTvVoiceDriving && tvSyncState.phase == TvSyncPhase.SEARCHING,
                                onToggleExpandKnownCue = { idx ->
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    watchViewModel.toggleKnownCueExpanded(idx)
                                },
                                onPlayCueAudioOnPhone = { cue ->
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    watchViewModel.playLineAudioOnPhone(cue)
                                },
                                onExplainCue = { cue ->
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    watchViewModel.triggerExplain(
                                        effectiveCueMs = effectiveCueMs,
                                        targetCueIndex = cue.cueIndex,
                                    )
                                },
                                onQuickLearnWord = { token, cue ->
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    watchViewModel.quickLearnWordFromCue(token, cue)
                                },
                                onInspectWord = { token, cue ->
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    watchViewModel.openWordPopover(
                                        token = token,
                                        cue = cue,
                                        pausePlayback = autoPauseTv,
                                    )
                                },
                                onOpenTranscriptSync = { transcriptDialogOpen = true },
                            )
                        }
                    }

                    // Compact Undo Toast above bottom bar
                    val pendingUndo = undoMutation
                    if (pendingUndo != null && missedFeedback == null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = WatchPanelElevated,
                            border = BorderStroke(1.dp, WatchSubtleBorder),
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .padding(top = 4.dp, bottom = 4.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = pendingUndo.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = WashiForeground,
                                )
                                TextButton(onClick = { watchViewModel.undoLastWordMutation() }) {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.Undo,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                        tint = AmberAccent,
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("Undo", color = AmberAccent)
                                }
                            }
                        }
                    }

                    // Manual Clock Scrubber Bar ONLY when running in pure Local Manual Fallback
                    if (clockSnapshot.mode == ClockSourceMode.LOCAL_MANUAL &&
                        !isTvVoiceDriving &&
                        scoredCues.isNotEmpty()
                    ) {
                        ManualClockScrubberBar(
                            effectiveCueMs = effectiveCueMs,
                            episodeEndMs = episodeEndMs,
                            autoDrmFallback = clockSnapshot.autoDrmFallback,
                            onScrubToEffectiveMs = { targetEffective ->
                                val rawTarget = (targetEffective - clockSnapshot.subtitleOffsetMs).coerceAtLeast(0L)
                                watchViewModel.seekToRawVideoMs(rawTarget)
                            },
                            onJumpDeltaMs = { delta ->
                                watchViewModel.seekToRawVideoMs((rawVideoMs + delta).coerceAtLeast(0L))
                            },
                            onOpenSyncLinePicker = { transcriptDialogOpen = true },
                        )
                    }

                    // Portrait Explain Drawer (below feed on phone)
                    if (!isLandscapeTablet && explainState.isOpen) {
                        ExplainAndVoicePanel(
                            explainState = explainState,
                            voicePhase = voicePhase,
                            voicePartialText = voicePartial,
                            voiceError = voiceError,
                            showResumeTvCta = canControlCastMedia && !clockSnapshot.isPlaying,
                            onResumeTv = { watchViewModel.closeExplainPanel(resumePlayback = true) },
                            onCloseOnly = { watchViewModel.closeExplainPanel(resumePlayback = false) },
                            onTapWord = { watchViewModel.openWordCardDirect(it, cue = explainState.targetCue) },
                            onPushToTalk = { launchPushToTalk() },
                            onSubmitTypedQuestion = { q ->
                                watchViewModel.triggerExplain(effectiveCueMs, customQuestion = q)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 310.dp)
                                .padding(top = 6.dp),
                        )
                    }
                }

                // Right-Side Docked Split-Screen Explain & Voice Q&A Panel on Landscape Tablets
                if (isLandscapeTablet && explainState.isOpen) {
                    ExplainAndVoicePanel(
                        explainState = explainState,
                        voicePhase = voicePhase,
                        voicePartialText = voicePartial,
                        voiceError = voiceError,
                        showResumeTvCta = canControlCastMedia && !clockSnapshot.isPlaying,
                        onResumeTv = { watchViewModel.closeExplainPanel(resumePlayback = true) },
                        onCloseOnly = { watchViewModel.closeExplainPanel(resumePlayback = false) },
                        onTapWord = { watchViewModel.openWordCardDirect(it, cue = explainState.targetCue) },
                        onPushToTalk = { launchPushToTalk() },
                        onSubmitTypedQuestion = { q ->
                            watchViewModel.triggerExplain(effectiveCueMs, customQuestion = q)
                        },
                        modifier = Modifier
                            .weight(0.46f)
                            .fillMaxHeight(),
                    )
                }
            }

            // 4. Clean, Focused Bottom Bar (Adapts to Chromecast Control vs Co-Watching / TV Voice Sync)
            WatchBottomCommandDeck(
                enabled = scoredCues.isNotEmpty(),
                canControlTvPlayback = canControlCastMedia || (!isTvVoiceDriving && clockSnapshot.mode == ClockSourceMode.LOCAL_MANUAL),
                isPlaying = clockSnapshot.isPlaying,
                voicePhase = voicePhase,
                isLandscapeTablet = isLandscapeTablet,
                onReplayTvOrHearPhone = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (canControlCastMedia || (!isTvVoiceDriving && clockSnapshot.mode == ClockSourceMode.LOCAL_MANUAL)) {
                        watchViewModel.replayCurrentOrLastLine(effectiveCueMs)
                    } else {
                        val lastSpoken = scoredCues.getOrNull(recentOrActiveIndex.coerceAtLeast(0))
                        if (lastSpoken != null) {
                            watchViewModel.playLineAudioOnPhone(lastSpoken)
                        }
                    }
                },
                onTogglePlayPause = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    watchViewModel.togglePlayPause()
                },
                onExplain = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    watchViewModel.triggerExplain(effectiveCueMs)
                },
                onVoiceAsk = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    launchPushToTalk()
                },
            )
        }
    }

    // Word Inspection & 1-Tap "Forgot / Re-queue in Tatani" (+ Live TV Audio Clip Mining!) Modal Card
    val inspectedCard = selectedWordCard
    if (inspectedCard != null) {
        val activeCueContext = selectedWordCue
        val canAttachTvAudio = watchViewModel.canAttachLiveTvAudio(activeCueContext)
        WordQuickActionDialog(
            card = inspectedCard,
            cue = activeCueContext,
            canAttachLiveTvAudio = canAttachTvAudio,
            savedClipPath = lastSavedClipPath,
            maturityDays = maturityDays,
            userLevel = watchViewModel.sessionStore.session.value?.userLevel,
            onSpeak = {
                watchViewModel.tts.speak(inspectedCard.reading?.ifBlank { inspectedCard.word } ?: inspectedCard.word)
            },
            onPlaySavedClip = { path ->
                watchViewModel.clipAudioPlayer.playFile(path)
            },
            onMineWithTvAudio = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                watchViewModel.markForgotInTatani(
                    card = inspectedCard,
                    cue = activeCueContext,
                    includeTvAudio = true,
                )
                watchViewModel.dismissWordPopover()
            },
            onForgotRequeue = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                watchViewModel.markForgotInTatani(
                    card = inspectedCard,
                    cue = activeCueContext,
                    includeTvAudio = false,
                )
                watchViewModel.dismissWordPopover()
            },
            onMarkKnown = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                watchViewModel.markKnownInTatani(inspectedCard)
                watchViewModel.dismissWordPopover()
            },
            onDismiss = { watchViewModel.dismissWordPopover() },
        )
    }

    // Unified Sync, Auto-Pause, Offset, Maturity & Chromecast LAN Discovery Modal
    if (castDialogOpen) {
        CastConnectionDialog(
            watchViewModel = watchViewModel,
            onOpenMaturityPicker = {
                watchViewModel.stopCastDiscovery()
                castDialogOpen = false
                maturityDialogOpen = true
            },
            onOpenTranscriptSync = {
                watchViewModel.stopCastDiscovery()
                castDialogOpen = false
                transcriptDialogOpen = true
            },
            onDismiss = {
                watchViewModel.stopCastDiscovery()
                castDialogOpen = false
            },
        )
    }

    // Episode Transcript "Sync to This Line" & Local Subtitle File Importer Modal
    if (transcriptDialogOpen) {
        TranscriptSyncDialog(
            cues = scoredCues,
            activeOrRecentIdx = recentOrActiveIndex,
            isCastLive = clockSnapshot.mode == ClockSourceMode.CAST_LIVE && !forceManualClock && castState.isConnected,
            isTvVoiceLive = isTvVoiceDriving,
            onSyncToCue = { cue ->
                watchViewModel.syncToCueLine(cue)
                transcriptDialogOpen = false
            },
            onImportFile = {
                transcriptDialogOpen = false
                subtitleFileLauncher.launch("*/*")
            },
            onDismiss = { transcriptDialogOpen = false },
        )
    }

    // Comprehension Maturity Threshold Picker
    if (maturityDialogOpen) {
        MaturityThresholdDialog(
            currentDays = maturityDays,
            onSelectDays = { days ->
                watchViewModel.setMaturityThresholdDays(days)
                maturityDialogOpen = false
            },
            onDismiss = { maturityDialogOpen = false },
        )
    }
}

@Composable
private fun WatchTopHudBar(
    episodeTitle: String,
    effectiveCueMs: Long,
    subtitleOffsetMs: Long,
    autoPauseTv: Boolean,
    showAutoPausePill: Boolean,
    castConnected: Boolean,
    castConnecting: Boolean,
    syncLabel: String,
    isLiveSynced: Boolean,
    onBack: () -> Unit,
    onToggleAutoPause: () -> Unit,
    onOpenTranscriptSync: () -> Unit,
    onOpenSyncSettings: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(
                    Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = WashiMuted,
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = episodeTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = WashiForeground.copy(alpha = 0.90f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = buildString {
                    append(formatTimestamp(effectiveCueMs))
                    if (subtitleOffsetMs != 0L) {
                        append(" (${formatSignedOffset(subtitleOffsetMs)})")
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (subtitleOffsetMs == 0L) WatchDimText else AmberAccent,
                fontWeight = FontWeight.SemiBold,
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // 1-Tap Auto-Pause TV Toggle (Solo vs Co-Watching!)
            if (showAutoPausePill) {
                Surface(
                    onClick = onToggleAutoPause,
                    shape = RoundedCornerShape(10.dp),
                    color = if (autoPauseTv) WatchPanelElevated else WatchPanelBg,
                    border = BorderStroke(
                        1.dp,
                        if (autoPauseTv) AmberAccent.copy(alpha = 0.55f) else WatchSubtleBorder,
                    ),
                ) {
                    Text(
                        text = if (autoPauseTv) "Auto-pause: ON" else "Auto-pause: OFF",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (autoPauseTv) AmberAccent else WashiMuted,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                    )
                }
            }

            IconButton(
                onClick = onOpenTranscriptSync,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.FormatListBulleted,
                    contentDescription = "Align Subtitles to Transcript",
                    tint = WashiMuted,
                    modifier = Modifier.size(18.dp),
                )
            }

            // Unified Sync & Cast Setup Pill
            Surface(
                onClick = onOpenSyncSettings,
                shape = RoundedCornerShape(10.dp),
                color = WatchPanelBg,
                border = BorderStroke(
                    1.dp,
                    if (isLiveSynced) JadeSuccess.copy(alpha = 0.55f) else WatchSubtleBorder,
                ),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (castConnecting) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = AmberAccent,
                            modifier = Modifier.size(13.dp),
                        )
                    } else {
                        Icon(
                            imageVector = when {
                                castConnected -> Icons.Outlined.CastConnected
                                isLiveSynced -> Icons.Outlined.Tv
                                else -> Icons.Outlined.Tune
                            },
                            contentDescription = null,
                            tint = if (isLiveSynced) JadeSuccess else WashiMuted,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Text(
                        text = syncLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isLiveSynced) JadeSuccess else WashiForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvScreenSubtitlesBar(
    isTvActive: Boolean,
    tvState: TvSyncUiState,
    translationLang: String,
    hasSecondaryCues: Boolean,
    trackLoading: Boolean,
    trackNotice: String?,
    hasGeminiKey: Boolean,
    onSelectMode: (TvOverlayTrackMode) -> Unit,
    onResyncVoice: () -> Unit,
    onTriggerAiMatch: () -> Unit,
    onImportTranslationSrt: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectedMode = if (isTvActive) tvState.overlayTrackMode else TvOverlayTrackMode.OFF
    val translationLabel = when (translationLang.trim().lowercase()) {
        "en" -> "English"
        "de" -> "German"
        "es" -> "Spanish"
        "fr" -> "French"
        else -> translationLang.uppercase()
    }
    val modeOptions = remember(translationLabel) {
        listOf(
            TvOverlayTrackMode.OFF to "Off",
            TvOverlayTrackMode.PRIMARY_AUTO_HIDE to "Smart EN",
            TvOverlayTrackMode.TRANSLATION to translationLabel,
            TvOverlayTrackMode.DUAL to "JP + EN",
            TvOverlayTrackMode.PRIMARY to "Japanese",
        )
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = WatchPanelBg,
            border = BorderStroke(
                1.dp,
                if (isTvActive) JadeSuccess.copy(alpha = 0.42f) else WatchSubtleBorder,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(end = 2.dp, top = 4.dp, bottom = 4.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Tv,
                            contentDescription = null,
                            tint = if (isTvActive) JadeSuccess else WashiMuted,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "TV:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isTvActive) WashiForeground else WashiMuted,
                        )
                    }

                    for ((mode, label) in modeOptions) {
                        val isSelected = selectedMode == mode
                        Surface(
                            onClick = { onSelectMode(mode) },
                            shape = RoundedCornerShape(8.dp),
                            color = when {
                                isSelected && mode == TvOverlayTrackMode.OFF -> WatchPanelElevated
                                isSelected -> VermilionPrimary.copy(alpha = 0.24f)
                                else -> Color.Transparent
                            },
                            border = BorderStroke(
                                1.dp,
                                when {
                                    isSelected && mode == TvOverlayTrackMode.OFF -> WatchSubtleBorder
                                    isSelected -> VermilionPrimary.copy(alpha = 0.80f)
                                    else -> WatchSubtleBorder.copy(alpha = 0.7f)
                                },
                            ),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                color = if (isSelected) WashiForeground else WashiMuted,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            )
                        }
                    }
                }

                if (isTvActive) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(start = 6.dp),
                    ) {
                        if (trackLoading) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = AmberAccent,
                                modifier = Modifier.size(13.dp),
                            )
                        }

                        if (!tvState.usingCastClock) {
                            if (hasGeminiKey && tvState.phase == TvSyncPhase.SEARCHING && !tvState.aiLockBusy) {
                                Surface(
                                    onClick = onTriggerAiMatch,
                                    shape = RoundedCornerShape(8.dp),
                                    color = AmberAccent.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, AmberAccent.copy(alpha = 0.55f)),
                                ) {
                                    Text(
                                        text = "Match",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AmberAccent,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            Surface(
                                onClick = onResyncVoice,
                                shape = RoundedCornerShape(8.dp),
                                color = WatchPanelElevated,
                                border = BorderStroke(1.dp, WatchSubtleBorder),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.Refresh,
                                        contentDescription = "Re-sync TV voice",
                                        tint = WashiMuted,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = "Re-sync",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WashiForeground,
                                    )
                                }
                            }
                        }

                        val needsSecondary = selectedMode != TvOverlayTrackMode.PRIMARY &&
                            selectedMode != TvOverlayTrackMode.OFF
                        if (needsSecondary && !hasSecondaryCues && !trackLoading) {
                            Surface(
                                onClick = onImportTranslationSrt,
                                shape = RoundedCornerShape(8.dp),
                                color = WatchPanelElevated,
                                border = BorderStroke(1.dp, AmberAccent.copy(alpha = 0.5f)),
                            ) {
                                Text(
                                    text = "Load .srt",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AmberAccent,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!trackNotice.isNullOrBlank()) {
            Text(
                text = trackNotice,
                style = MaterialTheme.typography.labelSmall,
                color = AmberAccent,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
    }
}

/**
 * Persistent Rolling Dialogue Stream:
 * - Never wipes unknown words off the screen when the next line starts!
 * - Spoken lines stack chronologically with the newest line anchored comfortably at the bottom.
 * - Lines where all words are mature (`>= maturityDays`) appear as slim 1-line whisper rows
 *   (expandable on tap if misheard).
 * - Lines containing unknown/fragile words render as full Focus Cards with furigana, direct English
 *   translation, `🔊` 60s DVR phone audio replay, `✨` line explain, and 1-tap `+ Learn` word pills.
 * - Touching or scrolling upward automatically freezes the phone feed while the TV keeps playing!
 */
@Composable
private fun RollingDialogueFeed(
    episodeId: String,
    allCues: List<ScoredCue>,
    recentOrActiveIndex: Int,
    forcedRevealIdx: Int?,
    expandedKnownIndices: Set<Int>,
    playingPreviewCueIndex: Int?,
    translationsByCueIndex: Map<Int, String>,
    maturityDays: Int,
    lookaheadWord: String?,
    isLandscapeTablet: Boolean,
    isWaitingForTvVoice: Boolean,
    onToggleExpandKnownCue: (Int) -> Unit,
    onPlayCueAudioOnPhone: (ScoredCue) -> Unit,
    onExplainCue: (ScoredCue) -> Unit,
    onQuickLearnWord: (CueWordToken, ScoredCue) -> Unit,
    onInspectWord: (CueWordToken, ScoredCue) -> Unit,
    onOpenTranscriptSync: () -> Unit,
) {
    val spokenCount = (recentOrActiveIndex + 1).coerceIn(0, allCues.size)
    val spokenCues = remember(allCues, spokenCount) {
        if (spokenCount <= 0) emptyList() else allCues.subList(0, spokenCount)
    }

    val listState = rememberLazyListState()
    var isFollowingLive by remember(episodeId) { mutableStateOf(true) }
    var frozenAtCount by remember(episodeId) { mutableIntStateOf(0) }
    var programmaticScroll by remember { mutableStateOf(false) }

    // Detect manual user scroll away from the bottom -> automatically freeze feed without pausing TV!
    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(
                listState.isScrollInProgress,
                listState.canScrollForward,
                listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1,
            )
        }.collect { (scrolling, canForward, lastVisibleIdx) ->
            if (scrolling && !programmaticScroll) {
                val total = listState.layoutInfo.totalItemsCount
                if (total > 0 && lastVisibleIdx >= 0 && lastVisibleIdx < total - 2) {
                    if (isFollowingLive) {
                        isFollowingLive = false
                        frozenAtCount = total
                    }
                } else if (!canForward && total > 0) {
                    isFollowingLive = true
                }
            }
        }
    }

    // Smoothly auto-scroll to newest spoken line when following live
    LaunchedEffect(spokenCues.size, isFollowingLive) {
        if (isFollowingLive && spokenCues.isNotEmpty()) {
            programmaticScroll = true
            runCatching {
                listState.animateScrollToItem(spokenCues.lastIndex)
            }
            programmaticScroll = false
        }
    }

    // Scroll directly to replayed line when user hits ↺ Replay
    LaunchedEffect(forcedRevealIdx) {
        if (forcedRevealIdx != null && forcedRevealIdx in spokenCues.indices) {
            programmaticScroll = true
            runCatching {
                listState.animateScrollToItem(forcedRevealIdx)
            }
            programmaticScroll = false
        }
    }

    if (spokenCues.isEmpty()) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text(
                text = if (isWaitingForTvVoice) {
                    "Listening to TV dialogue to lock timestamps automatically…"
                } else {
                    "Waiting for first dialogue line…"
                },
                style = MaterialTheme.typography.bodyLarge,
                color = WashiMuted,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = onOpenTranscriptSync) {
                Text("Or pick the current line manually →", color = AmberAccent)
            }
        }
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
            contentPadding = PaddingValues(top = 6.dp, bottom = if (!isFollowingLive) 48.dp else 6.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(spokenCues, key = { it.cueIndex }) { cue ->
                val isLatest = cue.cueIndex == spokenCues.lastIndex
                val isReplayed = cue.cueIndex == forcedRevealIdx
                val isExpandedKnown = cue.cueIndex in expandedKnownIndices
                val showFullCard = maturityDays <= 0 || cue.hasBlockingWords || isReplayed || isExpandedKnown

                if (!showFullCard) {
                    WhisperKnownCueRow(
                        cue = cue,
                        isLatest = isLatest,
                        onExpand = {
                            if (cue.cueIndex < spokenCues.lastIndex - 1 && isFollowingLive) {
                                isFollowingLive = false
                                frozenAtCount = spokenCues.size
                            }
                            onToggleExpandKnownCue(cue.cueIndex)
                        },
                    )
                } else {
                    FocusDialogueCard(
                        cue = cue,
                        directTranslation = translationsByCueIndex[cue.cueIndex],
                        isLatest = isLatest,
                        isReplayed = isReplayed,
                        isExpandedKnown = isExpandedKnown,
                        isPlayingAudio = playingPreviewCueIndex == cue.cueIndex,
                        lookaheadWord = lookaheadWord,
                        isLandscapeTablet = isLandscapeTablet,
                        onCollapseKnown = if (isExpandedKnown && !cue.hasBlockingWords) {
                            { onToggleExpandKnownCue(cue.cueIndex) }
                        } else {
                            null
                        },
                        onPlayAudio = { onPlayCueAudioOnPhone(cue) },
                        onExplain = {
                            if (cue.cueIndex < spokenCues.lastIndex - 1 && isFollowingLive) {
                                isFollowingLive = false
                                frozenAtCount = spokenCues.size
                            }
                            onExplainCue(cue)
                        },
                        onQuickLearnWord = { tok ->
                            if (cue.cueIndex < spokenCues.lastIndex - 1 && isFollowingLive) {
                                isFollowingLive = false
                                frozenAtCount = spokenCues.size
                            }
                            onQuickLearnWord(tok, cue)
                        },
                        onInspectWord = { tok ->
                            if (cue.cueIndex < spokenCues.lastIndex - 1 && isFollowingLive) {
                                isFollowingLive = false
                                frozenAtCount = spokenCues.size
                            }
                            onInspectWord(tok, cue)
                        },
                    )
                }
            }
        }

        // Co-Watching Floating "Back to Live" Pill when user scrolled back to inspect an earlier word!
        if (!isFollowingLive) {
            val newLinesCount = (spokenCues.size - frozenAtCount).coerceAtLeast(0)
            Surface(
                onClick = {
                    isFollowingLive = true
                    scopeScrollToBottom(listState, spokenCues.lastIndex)
                },
                shape = RoundedCornerShape(999.dp),
                color = VermilionPrimary,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 6.dp, bottom = 6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.Outlined.ArrowDownward,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = if (newLinesCount > 0) "Back to Live (+$newLinesCount)" else "Back to Live",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
            }
        }
    }
}

private fun scopeScrollToBottom(
    listState: androidx.compose.foundation.lazy.LazyListState,
    lastIndex: Int,
) {
    // State change `isFollowingLive = true` triggers the LaunchedEffect animateScrollToItem(lastIndex)
    if (lastIndex < 0) return
}

@Composable
private fun WhisperKnownCueRow(
    cue: ScoredCue,
    isLatest: Boolean,
    onExpand: () -> Unit,
) {
    Surface(
        onClick = onExpand,
        shape = RoundedCornerShape(10.dp),
        color = if (isLatest) WatchPanelBg.copy(alpha = 0.72f) else Color.Transparent,
        border = BorderStroke(
            1.dp,
            if (isLatest) JadeSuccess.copy(alpha = 0.25f) else WatchSubtleBorder.copy(alpha = 0.45f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = formatTimestamp(cue.startMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = WatchDimText,
                )
                Text(
                    text = cue.text.replace('\n', ' '),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isLatest) WashiForeground.copy(alpha = 0.78f) else WashiMuted.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = "Tap to peek",
                style = MaterialTheme.typography.labelSmall,
                color = WatchDimText,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FocusDialogueCard(
    cue: ScoredCue,
    directTranslation: String?,
    isLatest: Boolean,
    isReplayed: Boolean,
    isExpandedKnown: Boolean,
    isPlayingAudio: Boolean,
    lookaheadWord: String?,
    isLandscapeTablet: Boolean,
    onCollapseKnown: (() -> Unit)?,
    onPlayAudio: () -> Unit,
    onExplain: () -> Unit,
    onQuickLearnWord: (CueWordToken) -> Unit,
    onInspectWord: (CueWordToken) -> Unit,
) {
    val segments = remember(cue, lookaheadWord) {
        WatchComprehensionEngine.buildAnnotatedSegments(
            cue = cue,
            displayMode = LineDisplayMode.FORCED_REVEAL,
            lookaheadWord = lookaheadWord,
        )
    }
    val distinctFocusTokens = remember(cue.tokens, isExpandedKnown, isReplayed) {
        val unique = cue.tokens.distinctBy { it.word }
        if (isExpandedKnown || isReplayed) {
            unique
        } else {
            unique.filter { it.familiarity != WordFamiliarity.MATURE }
        }
    }
    val jpFontSize = if (isLandscapeTablet) 23.sp else 19.sp

    val borderColor = when {
        isReplayed -> AmberAccent.copy(alpha = 0.85f)
        isLatest -> VermilionPrimary.copy(alpha = 0.72f)
        else -> WatchSubtleBorder
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isLatest) WatchPanelElevated else WatchPanelBg,
        border = BorderStroke(if (isLatest || isReplayed) 1.3.dp else 1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Card Header: Timestamp + Status + 🔊 On-Phone Audio Clip Replay + ✨ Explain
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = formatTimestamp(cue.startMs),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isLatest) VermilionPrimary else WatchDimText,
                    )
                    if (isReplayed) {
                        Text(
                            text = "· ↺ Replayed",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = AmberAccent,
                        )
                    } else if (isLatest) {
                        Text(
                            text = "· Now",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = VermilionPrimary,
                        )
                    }
                    if (onCollapseKnown != null) {
                        Text(
                            text = "· Hide",
                            style = MaterialTheme.typography.labelSmall,
                            color = WatchDimText,
                            modifier = Modifier.clickable(onClick = onCollapseKnown),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Surface(
                        onClick = onPlayAudio,
                        shape = RoundedCornerShape(8.dp),
                        color = if (isPlayingAudio) JadeSuccess.copy(alpha = 0.20f) else WatchCinemaBg,
                        border = BorderStroke(
                            1.dp,
                            if (isPlayingAudio) JadeSuccess.copy(alpha = 0.65f) else WatchSubtleBorder,
                        ),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.VolumeUp,
                                contentDescription = "Hear line on phone",
                                tint = if (isPlayingAudio) JadeSuccess else WashiMuted,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = if (isPlayingAudio) "Playing" else "Clip",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isPlayingAudio) JadeSuccess else WashiMuted,
                            )
                        }
                    }

                    Surface(
                        onClick = onExplain,
                        shape = RoundedCornerShape(8.dp),
                        color = WatchCinemaBg,
                        border = BorderStroke(1.dp, WatchSubtleBorder),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.Outlined.AutoAwesome,
                                contentDescription = "Explain line",
                                tint = AmberAccent,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "Explain",
                                style = MaterialTheme.typography.labelSmall,
                                color = WashiForeground,
                            )
                        }
                    }
                }
            }

            // Japanese Dialogue with Furigana on Unknown / Fragile Spans
            FlowRow(
                horizontalArrangement = Arrangement.Start,
                verticalArrangement = Arrangement.Bottom,
                modifier = Modifier.fillMaxWidth(),
            ) {
                for (seg in segments) {
                    when (seg) {
                        is AnnotatedCueSegment.PlainText -> {
                            for (part in seg.text.split('\n')) {
                                if (part.isNotEmpty()) {
                                    Text(
                                        text = part,
                                        fontSize = jpFontSize,
                                        lineHeight = (jpFontSize.value + 7f).sp,
                                        color = WashiForeground,
                                        modifier = Modifier.align(Alignment.Bottom),
                                    )
                                }
                            }
                        }

                        is AnnotatedCueSegment.WordSpan -> {
                            val tok = seg.token
                            val accent = when (tok.familiarity) {
                                WordFamiliarity.UNKNOWN -> VermilionPrimary
                                WordFamiliarity.FRAGILE -> AmberAccent
                                WordFamiliarity.MATURE -> JadeSuccess
                            }
                            if (seg.showInlineAnnotation) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .padding(horizontal = 2.dp)
                                        .background(
                                            color = if (seg.isLookaheadHighlight) {
                                                JadeSuccess.copy(alpha = 0.16f)
                                            } else {
                                                accent.copy(alpha = 0.11f)
                                            },
                                            shape = RoundedCornerShape(7.dp),
                                        )
                                        .clickable { onInspectWord(tok) }
                                        .padding(horizontal = 5.dp, vertical = 1.dp)
                                        .align(Alignment.Bottom),
                                ) {
                                    if (!tok.furigana.isNullOrBlank()) {
                                        Text(
                                            text = tok.furigana,
                                            fontSize = 11.sp,
                                            lineHeight = 13.sp,
                                            color = accent,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    Text(
                                        text = tok.surface,
                                        fontSize = jpFontSize,
                                        lineHeight = (jpFontSize.value + 4f).sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = WashiForeground,
                                    )
                                }
                            } else {
                                Text(
                                    text = tok.surface,
                                    fontSize = jpFontSize,
                                    lineHeight = (jpFontSize.value + 7f).sp,
                                    color = if (seg.isLookaheadHighlight) JadeSuccess else WashiForeground,
                                    fontWeight = if (seg.isLookaheadHighlight) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier
                                        .clickable { onInspectWord(tok) }
                                        .padding(horizontal = 1.dp)
                                        .align(Alignment.Bottom),
                                )
                            }
                        }
                    }
                }
            }

            // Direct English Sentence Translation (Always visible on Focus Cards for 1-second comprehension!)
            if (!directTranslation.isNullOrBlank()) {
                Text(
                    text = directTranslation.replace('\n', ' '),
                    style = MaterialTheme.typography.bodyMedium,
                    color = WashiMuted,
                )
            }

            // Inline 1-Tap Vocabulary Strip (Read word meaning & tap + Learn with zero popups!)
            if (distinctFocusTokens.isNotEmpty()) {
                HorizontalDivider(color = WatchSubtleBorder.copy(alpha = 0.7f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tok in distinctFocusTokens) {
                        val hasAudioClip = remember(tok.card.contextsJson) {
                            tok.card.contextsJson.contains("audio_clip_path")
                        }
                        val dotColor = when (tok.familiarity) {
                            WordFamiliarity.UNKNOWN -> VermilionPrimary
                            WordFamiliarity.FRAGILE -> AmberAccent
                            WordFamiliarity.MATURE -> JadeSuccess
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onInspectWord(tok) }
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .background(dotColor, CircleShape)
                                )
                                Text(
                                    text = tok.word,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = WashiForeground,
                                )
                                if (!tok.card.reading.isNullOrBlank() && tok.card.reading != tok.word) {
                                    Text(
                                        text = tok.card.reading,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = AmberAccent,
                                    )
                                }
                                Text(
                                    text = "· ${tok.shortGloss.ifBlank { tok.fullMeaning }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = WashiMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            when (tok.familiarity) {
                                WordFamiliarity.UNKNOWN -> {
                                    Surface(
                                        onClick = { onQuickLearnWord(tok) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = VermilionPrimary,
                                    ) {
                                        Text(
                                            text = "+ Learn",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }

                                WordFamiliarity.FRAGILE -> {
                                    Surface(
                                        onClick = { onInspectWord(tok) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = JadeSuccess.copy(alpha = 0.16f),
                                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.45f)),
                                    ) {
                                        Text(
                                            text = if (hasAudioClip) "✓ Queued · 🎬" else "✓ Learning",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = JadeSuccess,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }

                                WordFamiliarity.MATURE -> {
                                    Surface(
                                        onClick = { onQuickLearnWord(tok) },
                                        shape = RoundedCornerShape(8.dp),
                                        color = WatchCinemaBg,
                                        border = BorderStroke(1.dp, WatchSubtleBorder),
                                    ) {
                                        Text(
                                            text = "Forgot",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = AmberAccent,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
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

@Composable
private fun LookaheadHeadsUpBanner(
    alert: LookaheadAlert,
    onCaught: () -> Unit,
    onMissed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSpeaking = alert.phase == LookaheadPhase.SPEAKING
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = WatchPanelElevated,
        border = BorderStroke(
            1.2.dp,
            if (isSpeaking) JadeSuccess.copy(alpha = 0.75f) else AmberAccent.copy(alpha = 0.45f),
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = (if (isSpeaking) JadeSuccess else AmberAccent).copy(alpha = 0.16f),
                ) {
                    Text(
                        text = if (isSpeaking) "⚡ NOW" else "⏳ IN ${alert.secondsUntilSpoken}s",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (isSpeaking) JadeSuccess else AmberAccent,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = alert.word,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = WashiForeground,
                )
            }

            if (isSpeaking) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = onCaught,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JadeSuccess.copy(alpha = 0.22f),
                            contentColor = JadeSuccess,
                        ),
                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.65f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("Caught", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onMissed,
                        border = BorderStroke(1.dp, VermilionPrimary.copy(alpha = 0.65f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.height(34.dp),
                    ) {
                        Text("Missed", style = MaterialTheme.typography.labelMedium, color = VermilionPrimary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun WatchBottomCommandDeck(
    enabled: Boolean,
    canControlTvPlayback: Boolean,
    isPlaying: Boolean,
    voicePhase: VoiceInputPhase,
    isLandscapeTablet: Boolean,
    onReplayTvOrHearPhone: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onExplain: () -> Unit,
    onVoiceAsk: () -> Unit,
) {
    val deckHeight = if (isLandscapeTablet) 58.dp else 50.dp
    val isListening = voicePhase == VoiceInputPhase.LISTENING

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 1. Replay on TV (when Cast controls media) OR Hear Last Line on Phone (when Co-Watching / TV Voice Sync!)
        Button(
            onClick = onReplayTvOrHearPhone,
            enabled = enabled,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = WatchPanelElevated,
                contentColor = WashiForeground,
            ),
            border = BorderStroke(1.2.dp, AmberAccent.copy(alpha = 0.65f)),
            contentPadding = PaddingValues(horizontal = 12.dp),
            modifier = Modifier
                .height(deckHeight)
                .weight(1.45f),
        ) {
            Icon(
                imageVector = if (canControlTvPlayback) Icons.Outlined.Replay else Icons.AutoMirrored.Outlined.VolumeUp,
                contentDescription = null,
                tint = AmberAccent,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (canControlTvPlayback) "Replay Line" else "Hear Line",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
            )
        }

        // 2. Explicit TV Play / Pause (only shown when we control Cast or Local Manual Clock)
        if (canControlTvPlayback) {
            OutlinedButton(
                onClick = onTogglePlayPause,
                enabled = enabled,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, WatchSubtleBorder),
                colors = ButtonDefaults.outlinedButtonColors(containerColor = WatchPanelBg),
                contentPadding = PaddingValues(horizontal = 10.dp),
                modifier = Modifier
                    .height(deckHeight)
                    .weight(0.85f),
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                    contentDescription = if (isPlaying) "Pause TV" else "Play TV",
                    tint = WashiForeground,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        // 3. Explain Nuance (respects Auto-pause toggle!)
        Button(
            onClick = onExplain,
            enabled = enabled,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
            contentPadding = PaddingValues(horizontal = 12.dp),
            modifier = Modifier
                .height(deckHeight)
                .weight(1.35f),
        ) {
            Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                text = "Explain",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                maxLines = 1,
            )
        }

        // 4. Compact Push-to-Talk Voice Question
        Button(
            onClick = onVoiceAsk,
            enabled = enabled,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isListening) CrimsonAgain else WatchPanelElevated,
                contentColor = WashiForeground,
            ),
            border = BorderStroke(
                1.dp,
                if (isListening) WashiForeground else WatchSubtleBorder,
            ),
            contentPadding = PaddingValues(horizontal = 10.dp),
            modifier = Modifier
                .height(deckHeight)
                .weight(0.85f),
        ) {
            Icon(
                Icons.Outlined.Mic,
                contentDescription = "Ask voice question",
                tint = if (isListening) Color.White else JadeSuccess,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExplainAndVoicePanel(
    explainState: ExplainPanelState,
    voicePhase: VoiceInputPhase,
    voicePartialText: String,
    voiceError: String?,
    showResumeTvCta: Boolean,
    onResumeTv: () -> Unit,
    onCloseOnly: () -> Unit,
    onTapWord: (WordCardEntity) -> Unit,
    onPushToTalk: () -> Unit,
    onSubmitTypedQuestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var typedFollowUp by remember { mutableStateOf("") }
    val allWords = remember(explainState.contextCues) {
        explainState.contextCues.flatMap { it.tokens }.distinctBy { it.word }
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = WatchPanelBg,
        border = BorderStroke(1.dp, WatchSubtleBorder),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (explainState.askedQuestion != null) "Voice Q&A" else "Line Breakdown",
                    style = MaterialTheme.typography.titleMedium,
                    color = WashiForeground,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showResumeTvCta) {
                        Button(
                            onClick = onResumeTv,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = JadeSuccess,
                                contentColor = Color.Black,
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Resume TV", fontWeight = FontWeight.Bold)
                        }
                    }
                    IconButton(onClick = onCloseOnly, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close", tint = WashiMuted)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (voicePhase == VoiceInputPhase.LISTENING || voicePhase == VoiceInputPhase.PROCESSING) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = CrimsonAgain.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, CrimsonAgain.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (voicePhase == VoiceInputPhase.LISTENING) {
                                        "🎙 Listening… ask about this line"
                                    } else {
                                        "Transcribing…"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = CrimsonAgain,
                                    fontWeight = FontWeight.Bold,
                                )
                                if (voicePartialText.isNotBlank()) {
                                    Text(
                                        text = "\"$voicePartialText\"",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = WashiForeground,
                                    )
                                }
                            }
                            if (voicePhase == VoiceInputPhase.LISTENING) {
                                TextButton(onClick = onPushToTalk) {
                                    Text("Done", color = WashiForeground, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                } else if (!voiceError.isNullOrBlank()) {
                    Text(
                        text = voiceError,
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberAccent,
                    )
                }

                // Tier 1 (0 ms Local): Context Lines + Translations
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WatchPanelElevated,
                    border = BorderStroke(1.dp, WatchSubtleBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((idx, c) in explainState.contextCues.withIndex()) {
                            val isTarget = idx == explainState.contextCues.lastIndex
                            Text(
                                text = if (isTarget) "▶ ${c.text}" else c.text,
                                style = if (isTarget) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
                                color = if (isTarget) WashiForeground else WashiMuted,
                                fontWeight = if (isTarget) FontWeight.Bold else FontWeight.Normal,
                            )
                            if (c.translationEn.isNotBlank()) {
                                Text(
                                    text = c.translationEn,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = JadeSuccess,
                                )
                            }
                        }
                    }
                }

                if (allWords.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (tok in allWords) {
                            val dotColor = when (tok.familiarity) {
                                WordFamiliarity.MATURE -> JadeSuccess
                                WordFamiliarity.FRAGILE -> AmberAccent
                                WordFamiliarity.UNKNOWN -> VermilionPrimary
                            }
                            Surface(
                                onClick = { onTapWord(tok.card) },
                                shape = RoundedCornerShape(9.dp),
                                color = WatchPanelElevated,
                                border = BorderStroke(1.dp, dotColor.copy(alpha = 0.45f)),
                            ) {
                                Text(
                                    text = buildString {
                                        append(tok.word)
                                        if (!tok.card.reading.isNullOrBlank() && tok.card.reading != tok.word) {
                                            append(" (${tok.card.reading})")
                                        }
                                        if (tok.shortGloss.isNotBlank()) {
                                            append(" · ${tok.shortGloss}")
                                        }
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = WashiForeground,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }

                if (!explainState.askedQuestion.isNullOrBlank()) {
                    Text(
                        text = "Q: \"${explainState.askedQuestion}\"",
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberAccent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                if (explainState.aiStreamText.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WatchCinemaBg,
                        border = BorderStroke(1.dp, VermilionPrimary.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = explainState.aiStreamText.trim(),
                            style = MaterialTheme.typography.bodyLarge,
                            color = WashiForeground,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                } else if (explainState.isStreaming) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = VermilionPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Streaming context nuance…",
                            style = MaterialTheme.typography.labelMedium,
                            color = WashiMuted,
                        )
                    }
                }

                if (!explainState.streamError.isNullOrBlank()) {
                    Text(
                        text = explainState.streamError,
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberAccent,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = typedFollowUp,
                    onValueChange = { typedFollowUp = it },
                    placeholder = { Text("Ask follow-up…", style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        val q = typedFollowUp.trim()
                        if (q.isNotEmpty()) {
                            typedFollowUp = ""
                            onSubmitTypedQuestion(q)
                        }
                    },
                    enabled = typedFollowUp.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send", tint = VermilionPrimary)
                }
                IconButton(onClick = onPushToTalk) {
                    Icon(
                        Icons.Outlined.Mic,
                        contentDescription = "Voice follow-up",
                        tint = if (voicePhase == VoiceInputPhase.LISTENING) CrimsonAgain else JadeSuccess,
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualClockScrubberBar(
    effectiveCueMs: Long,
    episodeEndMs: Long,
    autoDrmFallback: Boolean,
    onScrubToEffectiveMs: (Long) -> Unit,
    onJumpDeltaMs: (Long) -> Unit,
    onOpenSyncLinePicker: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = WatchPanelBg,
        border = BorderStroke(1.dp, WatchSubtleBorder),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (autoDrmFallback) "DRM Clock" else "Manual Clock",
                style = MaterialTheme.typography.labelMedium,
                color = AmberAccent,
                fontWeight = FontWeight.SemiBold,
            )
            TextButton(onClick = { onJumpDeltaMs(-5_000L) }) {
                Text("−5s", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
            }
            Slider(
                value = effectiveCueMs.toFloat().coerceIn(0f, episodeEndMs.toFloat()),
                onValueChange = { onScrubToEffectiveMs(it.toLong()) },
                valueRange = 0f..episodeEndMs.toFloat().coerceAtLeast(1_000f),
                colors = SliderDefaults.colors(
                    thumbColor = AmberAccent,
                    activeTrackColor = AmberAccent,
                    inactiveTrackColor = WatchPanelElevated,
                ),
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onJumpDeltaMs(5_000L) }) {
                Text("+5s", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
            }
            TextButton(onClick = onOpenSyncLinePicker) {
                Text("Sync Line", style = MaterialTheme.typography.labelMedium, color = JadeSuccess)
            }
        }
    }
}

@Composable
private fun EmptyOrLoadingTimelineCard(
    loading: Boolean,
    error: String?,
    onAutoSync: () -> Unit,
    onImportFile: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = WatchPanelBg,
        border = BorderStroke(1.dp, WatchSubtleBorder),
        modifier = Modifier.width(460.dp),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (loading) {
                CircularProgressIndicator(color = VermilionPrimary, strokeWidth = 2.5.dp)
                Text(
                    text = "Preparing timed subtitle timeline…",
                    style = MaterialTheme.typography.titleMedium,
                    color = WashiForeground,
                )
                Text(
                    text = "Aligning dialogue timestamps against your Tatani SRS deck.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = WashiMuted,
                    textAlign = TextAlign.Center,
                )
            } else {
                Text(
                    text = "Load Episode Subtitle Timeline",
                    style = MaterialTheme.typography.titleMedium,
                    color = WashiForeground,
                )
                Text(
                    text = error ?: "Auto-fetch timed subtitles or import a local .srt / .ass file matching your stream.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (error != null) AmberAccent else WashiMuted,
                    textAlign = TextAlign.Center,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onAutoSync,
                        colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) {
                        Text("Auto-Fetch Timeline", fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onImportFile,
                        border = BorderStroke(1.dp, WatchSubtleBorder),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) {
                        Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import .srt/.ass")
                    }
                }
            }
        }
    }
}

@Composable
private fun WordQuickActionDialog(
    card: WordCardEntity,
    cue: ScoredCue?,
    canAttachLiveTvAudio: Boolean,
    savedClipPath: String?,
    maturityDays: Int,
    userLevel: String?,
    onSpeak: () -> Unit,
    onPlaySavedClip: (String) -> Unit,
    onMineWithTvAudio: () -> Unit,
    onForgotRequeue: () -> Unit,
    onMarkKnown: () -> Unit,
    onDismiss: () -> Unit,
) {
    val familiarity = WatchComprehensionEngine.classifyCardFamiliarity(
        card = card,
        userLevelRank = SrsEngine.jlptRank(userLevel),
        maturityThresholdDays = maturityDays,
    )
    val statusText = when {
        card.knownSource == "prior" -> "Marked Prior Known"
        card.state == "learning" -> "In 4h Consolidation / Learning"
        card.state == "known" -> {
            val days = SrsEngine.SRS_INTERVALS_DAYS[card.srsLevel.coerceIn(0, SrsEngine.SRS_INTERVALS_DAYS.lastIndex)]
            "SRS Interval: ${days}d (${if (familiarity == WordFamiliarity.MATURE) "Mature" else "Building"})"
        }
        else -> "Unlearned in Tatani"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = WatchPanelBg,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (!card.reading.isNullOrBlank() && card.reading != card.word) {
                        Text(card.reading, style = MaterialTheme.typography.bodyMedium, color = AmberAccent)
                    }
                    Text(card.word, style = MaterialTheme.typography.headlineMedium, color = WashiForeground)
                }
                IconButton(onClick = onSpeak) {
                    Icon(
                        Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = "Pronounce word",
                        tint = JadeSuccess,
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!card.level.isNullOrBlank()) {
                        Surface(shape = RoundedCornerShape(6.dp), color = WatchPanelElevated) {
                            Text(
                                text = card.level.uppercase(),
                                style = MaterialTheme.typography.labelMedium,
                                color = WashiMuted,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = WashiMuted,
                    )
                }

                if (cue != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = WatchPanelElevated,
                        border = BorderStroke(1.dp, WatchSubtleBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = cue.text.replace('\n', ' '),
                            style = MaterialTheme.typography.bodyMedium,
                            color = WashiMuted,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }

                if (!savedClipPath.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = { onPlaySavedClip(savedClipPath) },
                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.6f)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            tint = JadeSuccess,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Play Saved TV Audio Clip", color = JadeSuccess)
                    }
                }

                if (canAttachLiveTvAudio) {
                    Button(
                        onClick = onMineWithTvAudio,
                        colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            Icons.Outlined.GraphicEq,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Save Word + Live TV Audio Clip", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        confirmButton = {
            if (canAttachLiveTvAudio) {
                OutlinedButton(
                    onClick = onForgotRequeue,
                    border = BorderStroke(1.dp, WatchSubtleBorder),
                ) {
                    Text("Re-queue (No Audio)", color = WashiForeground)
                }
            } else {
                Button(
                    onClick = onForgotRequeue,
                    colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                ) {
                    Text("Forgot · Re-queue in Tatani", fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (familiarity == WordFamiliarity.UNKNOWN) {
                    TextButton(onClick = onMarkKnown) {
                        Text("Already Know", color = JadeSuccess)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close", color = WashiMuted)
                }
            }
        },
    )
}

@Composable
private fun CastConnectionDialog(
    watchViewModel: WatchCompanionViewModel,
    onOpenMaturityPicker: () -> Unit,
    onOpenTranscriptSync: () -> Unit,
    onDismiss: () -> Unit,
) {
    val castState by watchViewModel.castState.collectAsState()
    val devices by watchViewModel.discoveredDevices.collectAsState()
    val scanning by watchViewModel.castScanning.collectAsState()
    val forceManual by watchViewModel.forceManualClock.collectAsState()
    val autoPauseTv by watchViewModel.autoPauseTv.collectAsState()
    val maturityDays by watchViewModel.maturityThresholdDays.collectAsState()
    val clock by watchViewModel.clockSnapshot.collectAsState()

    val savedDevice = remember { watchViewModel.sessionStore.getLastCastDevice() }
    var manualHost by remember { mutableStateOf(savedDevice?.host.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = WatchPanelBg,
        title = { Text("Sync, Cast & Watch Preferences") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Auto-pause TV Toggle (Solo vs Co-Watching)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Auto-pause TV on Explain / Inspect", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Turn OFF when watching together so you can look up words while the TV keeps playing.",
                            style = MaterialTheme.typography.labelMedium,
                            color = WashiMuted,
                        )
                    }
                    Switch(
                        checked = autoPauseTv,
                        onCheckedChange = { watchViewModel.setAutoPauseTv(it) },
                    )
                }

                // 2. Subtitle Timing Offset Nudge (-0.5s / +0.5s)
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = WatchPanelElevated,
                    border = BorderStroke(1.dp, WatchSubtleBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text("Timing Offset", fontWeight = FontWeight.SemiBold)
                            Text(
                                text = formatSignedOffset(clock.subtitleOffsetMs),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (clock.subtitleOffsetMs == 0L) WashiMuted else AmberAccent,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = { watchViewModel.nudgeSubtitleOffset(-500L) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("−0.5s")
                            }
                            if (clock.subtitleOffsetMs != 0L) {
                                TextButton(onClick = { watchViewModel.resetSubtitleOffset() }) {
                                    Text("0.0s", color = AmberAccent)
                                }
                            }
                            OutlinedButton(
                                onClick = { watchViewModel.nudgeSubtitleOffset(500L) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("+0.5s")
                            }
                        }
                    }
                }

                // 3. Quick links: Maturity Auto-Hide Threshold & Align to Dialogue Line
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onOpenMaturityPicker,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (maturityDays <= 0) "Auto-hide: Off" else "Hide ≥${maturityDays}d",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenTranscriptSync,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Pick Spoken Line", style = MaterialTheme.typography.labelMedium)
                    }
                }

                HorizontalDivider(color = WatchSubtleBorder)

                // 4. Chromecast LAN Connection
                if (castState.isConnected) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WatchPanelElevated,
                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = castState.deviceName ?: castState.host ?: "Connected",
                                    fontWeight = FontWeight.Bold,
                                    color = JadeSuccess,
                                )
                                Text(
                                    text = buildString {
                                        append(castState.appDisplayName ?: "Idle / Home Screen")
                                        append(" · ")
                                        append(castState.playerState)
                                        if (castState.drmTimeHidden) {
                                            append(" (DRM hides time — using Manual Clock)")
                                        }
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = WashiMuted,
                                )
                            }
                            TextButton(onClick = { watchViewModel.disconnectCast() }) {
                                Text("Disconnect", color = CrimsonAgain)
                            }
                        }
                    }
                } else if (!castState.errorMessage.isNullOrBlank()) {
                    Text(
                        text = castState.errorMessage!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberAccent,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Chromecasts on Wi-Fi",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (scanning) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    }
                }

                if (devices.isEmpty()) {
                    Text(
                        text = if (scanning) {
                            "Scanning LAN for _googlecast._tcp devices…"
                        } else {
                            "No Chromecast found via mDNS — enter its LAN IP below (or use TV Voice Sync)."
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = WashiMuted,
                    )
                } else {
                    for (dev in devices) {
                        Surface(
                            onClick = {
                                watchViewModel.connectToCast(dev.host, dev.port, dev.friendlyName)
                                onDismiss()
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = WatchPanelElevated,
                            border = BorderStroke(1.dp, WatchSubtleBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(dev.friendlyName, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = buildString {
                                            append(dev.modelName)
                                            if (!dev.receiverApp.isNullOrBlank()) {
                                                append(" · ${dev.receiverApp}")
                                            }
                                            append(" (${dev.host})")
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = WashiMuted,
                                    )
                                }
                                Text("Connect", color = JadeSuccess, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = manualHost,
                        onValueChange = { manualHost = it },
                        label = { Text("Direct Chromecast LAN IP") },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            watchViewModel.connectToCast(manualHost.trim(), 8009, manualHost.trim())
                            onDismiss()
                        },
                        enabled = manualHost.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                    ) {
                        Text("Connect")
                    }
                }

                HorizontalDivider(color = WatchSubtleBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Manual Local-Clock Scrubber", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Override live TV/Cast sync with manual play/pause & scrubber",
                            style = MaterialTheme.typography.labelMedium,
                            color = WashiMuted,
                        )
                    }
                    Switch(
                        checked = forceManual,
                        onCheckedChange = { watchViewModel.setForceManualClock(it) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        },
    )
}

@Composable
private fun TranscriptSyncDialog(
    cues: List<ScoredCue>,
    activeOrRecentIdx: Int,
    isCastLive: Boolean,
    isTvVoiceLive: Boolean = false,
    onSyncToCue: (ScoredCue) -> Unit,
    onImportFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = WatchPanelBg,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Align Subtitles to Dialogue")
                TextButton(onClick = onImportFile) {
                    Icon(Icons.Outlined.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Import .srt/.ass")
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when {
                        isCastLive ->
                            "Tap the line currently being spoken on your TV to lock Chromecast sync offset immediately."
                        isTvVoiceLive ->
                            "Tap the line currently being spoken on your TV to lock TV Voice Sync directly to it."
                        else ->
                            "Tap the line currently being spoken on your TV to jump the Manual Clock directly to it."
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(cues, key = { it.cueIndex }) { cue ->
                        val isCurrent = cue.cueIndex == activeOrRecentIdx
                        Surface(
                            onClick = { onSyncToCue(cue) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (isCurrent) VermilionPrimary.copy(alpha = 0.18f) else WatchPanelElevated,
                            border = BorderStroke(
                                1.dp,
                                if (isCurrent) VermilionPrimary else WatchSubtleBorder,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${formatTimestamp(cue.startMs)}  ${cue.text.replace('\n', ' ')}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = WashiForeground,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                Text(
                                    text = "Sync Here",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = JadeSuccess,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MaturityThresholdDialog(
    currentDays: Int,
    onSelectDays: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf(
        14 to "≥ 14 days (Recommended)",
        7 to "≥ 7 days",
        30 to "≥ 30 days (Strict)",
        1 to "≥ 1 day (Any Known)",
        0 to "Always Show Subtitles",
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = WatchPanelBg,
        title = { Text("Comprehension Auto-Hide Threshold") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Hide subtitle lines automatically when every content word in the line has reached at least this SRS maturity interval:",
                    style = MaterialTheme.typography.bodyMedium,
                    color = WashiMuted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((days, label) in options) {
                        FilterChip(
                            selected = currentDays == days,
                            onClick = { onSelectDays(days) },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = VermilionPrimary.copy(alpha = 0.24f),
                                selectedLabelColor = WashiForeground,
                            ),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
    )
}

private fun findMatchingAlignedTranslation(
    cue: ScoredCue,
    alignedSecondaryCues: List<RawTimedCue>,
): String? {
    if (alignedSecondaryCues.isEmpty()) return null
    val windowStart = cue.startMs - 800L
    val windowEnd = cue.endMs + 800L
    var low = 0
    var high = alignedSecondaryCues.lastIndex
    var firstIdx = alignedSecondaryCues.size
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (alignedSecondaryCues[mid].endMs >= windowStart) {
            firstIdx = mid
            high = mid - 1
        } else {
            low = mid + 1
        }
    }

    var bestCue: RawTimedCue? = null
    var bestOverlap = Long.MIN_VALUE
    var idx = firstIdx
    while (idx < alignedSecondaryCues.size) {
        val sec = alignedSecondaryCues[idx]
        if (sec.startMs > windowEnd) break
        val overlap = minOf(cue.endMs, sec.endMs) - maxOf(cue.startMs, sec.startMs)
        if (overlap > bestOverlap && overlap >= -450L) {
            bestOverlap = overlap
            bestCue = sec
        }
        idx++
    }
    return bestCue?.text
}

private fun formatTimestamp(ms: Long): String {
    val clampedSec = (ms.coerceAtLeast(0L) / 1000L)
    val mins = clampedSec / 60L
    val secs = clampedSec % 60L
    return String.format(Locale.US, "%02d:%02d", mins, secs)
}

private fun formatSignedOffset(offsetMs: Long): String {
    if (offsetMs == 0L) return "±0.0s"
    val sec = offsetMs / 1000.0
    val sign = if (sec > 0) "+" else ""
    return String.format(Locale.US, "%s%.1fs", sign, sec)
}
