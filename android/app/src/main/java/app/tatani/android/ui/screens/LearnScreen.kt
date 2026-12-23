package app.tatani.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FastForward
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tatani.android.data.local.WordCardEntity
import app.tatani.android.domain.SrsEngine
import app.tatani.android.ui.TataniViewModel
import app.tatani.android.ui.components.HighlightedSentenceText
import app.tatani.android.ui.theme.CrimsonAgain
import app.tatani.android.ui.theme.JadeSuccess
import app.tatani.android.ui.theme.SumiBackground
import app.tatani.android.ui.theme.SumiBorder
import app.tatani.android.ui.theme.SumiElevated
import app.tatani.android.ui.theme.SumiSurface
import app.tatani.android.ui.theme.VermilionPrimary
import app.tatani.android.ui.theme.WashiForeground
import app.tatani.android.ui.theme.WashiMuted
import java.io.File

private enum class LearnPhase { ENCODE, DRILL, DONE }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LearnScreen(
    viewModel: TataniViewModel,
    episodeId: String?,
    onBack: () -> Unit,
    onGoSprint: () -> Unit,
    onGoLibrary: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val deckCards by viewModel.deckCards.collectAsState()
    val nextLearnTarget by viewModel.nextLearnTarget.collectAsState()
    val session by viewModel.session.collectAsState()

    val targetEpId = episodeId ?: nextLearnTarget?.episodeId
    val skippedInSession = remember { mutableStateListOf<String>() }

    val availableUnlearned = remember(deckCards, targetEpId, session?.userLevel, skippedInSession.size) {
        val skippedSet = skippedInSession.toHashSet()
        val userRank = SrsEngine.jlptRank(session?.userLevel)
        deckCards.filter { c ->
            if (c.word in skippedSet) return@filter false
            val matchesEp = targetEpId == null || c.primaryEpisodeId == targetEpId ||
                viewModel.repository.decodeContexts(c).any { it.episodeId == targetEpId }
            val below = userRank in 1..50 && SrsEngine.jlptRank(c.level) < userRank
            matchesEp && SrsEngine.isUnlearnedCandidate(
                hasExistingState = c.hasServerState,
                state = c.state,
                preference = c.preference,
                knownSource = c.knownSource,
                srsDueAtEpochMs = c.srsDueAtEpochMs,
                isBelowUserLevel = below,
            )
        }.sortedByDescending { c ->
            c.frequency * 10 + (7 - SrsEngine.jlptRank(c.level).coerceAtMost(7)).coerceAtLeast(0)
        }
    }

    val episodeDeckWords = remember(deckCards, targetEpId) {
        if (targetEpId == null) emptyList()
        else deckCards.filter { c ->
            c.primaryEpisodeId == targetEpId ||
                viewModel.repository.decodeContexts(c).any { it.episodeId == targetEpId }
        }
    }

    val distractorPool = remember(episodeDeckWords, deckCards) {
        val source = if (episodeDeckWords.size >= 8) episodeDeckWords else deckCards
        source.map { SrsEngine.DistractorCandidate(it.word, it.meaning, it.partOfSpeech) }
    }

    var phase by remember { mutableStateOf(LearnPhase.ENCODE) }
    val batch = remember { mutableStateListOf<WordCardEntity>() }
    var encodeIdx by remember { mutableIntStateOf(0) }
    val drillQueue = remember { mutableStateListOf<WordCardEntity>() }
    val drillHits = remember { mutableStateMapOf<String, Int>() }
    val graduatedInBatch = remember { mutableStateListOf<WordCardEntity>() }
    val activeSpacerWords = remember { mutableStateMapOf<String, Boolean>() }
    var spacerCursor by remember { mutableIntStateOf(0) }
    var drillRevealed by remember { mutableStateOf(false) }
    var drillReadingPeeked by remember { mutableStateOf(false) }
    var wrongBlitzIdx by remember { mutableStateOf<Int?>(null) }
    var graduatedCount by remember { mutableIntStateOf(0) }
    var confirmExitDrill by remember { mutableStateOf(false) }

    val activeDrillInProgress = phase == LearnPhase.DRILL && drillQueue.isNotEmpty()
    BackHandler(enabled = activeDrillInProgress) {
        confirmExitDrill = true
    }

    LaunchedEffect(availableUnlearned, phase) {
        if (batch.isEmpty() && availableUnlearned.isNotEmpty() && phase == LearnPhase.ENCODE) {
            batch.addAll(availableUnlearned.take(SrsEngine.LEARN_BATCH_SIZE))
            encodeIdx = 0
        }
    }

    val encodeCard = batch.getOrNull(encodeIdx)
    val drillCard = drillQueue.firstOrNull()
    val activeCard = when (phase) {
        LearnPhase.ENCODE -> encodeCard
        LearnPhase.DRILL -> drillCard
        LearnPhase.DONE -> null
    }
    val activeContext = remember(activeCard?.word, activeCard?.contextsJson) {
        if (activeCard == null) null
        else {
            val all = viewModel.repository.decodeContexts(activeCard)
            all.firstOrNull { it.episodeId == targetEpId && !it.audioClipPath.isNullOrBlank() }
                ?: all.firstOrNull { it.episodeId == targetEpId }
                ?: SrsEngine.pickContextualSentence(all, 0)
        }
    }
    val tvClipPath = remember(activeContext?.audioClipPath) {
        activeContext?.audioClipPath?.takeIf { it.isNotBlank() && File(it).exists() }
    }
    LaunchedEffect(activeCard?.word, phase) {
        viewModel.clipAudioPlayer.stop()
    }

    fun startDrillPhase() {
        if (batch.isEmpty()) {
            phase = LearnPhase.DONE
            return
        }
        phase = LearnPhase.DRILL
        drillQueue.clear()
        drillQueue.addAll(batch)
        drillHits.clear()
        graduatedInBatch.clear()
        activeSpacerWords.clear()
        spacerCursor = 0
        drillRevealed = false
        drillReadingPeeked = false
        wrongBlitzIdx = null
        graduatedCount = 0
    }

    fun onAlreadyKnow() {
        val card = encodeCard ?: return
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (card.word !in skippedInSession) {
            skippedInSession.add(card.word)
        }
        viewModel.markPriorKnown(card)
        val excluded = (batch.map { it.word } + skippedInSession).toHashSet()
        val replacement = availableUnlearned.firstOrNull { it.word !in excluded }
        batch.removeAt(encodeIdx)
        if (replacement != null) {
            batch.add(encodeIdx, replacement)
        } else if (encodeIdx >= batch.size) {
            startDrillPhase()
        }
    }

    fun onGotItEncode() {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (encodeIdx + 1 < batch.size) {
            encodeIdx++
        } else {
            startDrillPhase()
        }
    }

    fun onDrillGrade(recalled: Boolean) {
        val head = drillQueue.removeFirstOrNull() ?: return
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        drillRevealed = false
        drillReadingPeeked = false
        wrongBlitzIdx = null

        // 1-pass working-memory spacer card: exits immediately after its single turn
        if (activeSpacerWords.remove(head.word) == true) {
            if (drillQueue.isEmpty()) {
                phase = LearnPhase.DONE
            }
            return
        }

        val prevHits = drillHits[head.word] ?: 0
        val step = SrsEngine.computeLearnDrillStep(prevHits = prevHits, recalled = recalled)
        drillHits[head.word] = step.nextHits

        if (step.graduated) {
            viewModel.gradeCard(head, true)
            graduatedInBatch += head
            graduatedCount++
            // Clear any leftover spacers if all real batch words have now graduated
            if (drillQueue.all { activeSpacerWords[it.word] == true }) {
                drillQueue.clear()
                activeSpacerWords.clear()
                phase = LearnPhase.DONE
            }
            return
        }

        // Prevent tail working-memory collapse: ensure >= 2 intervening retrievals before head re-appears
        if (drillQueue.size < SrsEngine.LEARN_MIN_INTERVENING_CARDS) {
            val spacerPool = if (graduatedInBatch.isNotEmpty()) {
                graduatedInBatch.toList()
            } else {
                deckCards.filter { it.srsDueAtEpochMs != null }
            }
            val queuedWords = drillQueue.mapTo(HashSet()) { it.word }
            val (spacers, nextCur) = SrsEngine.selectSpacerItems(
                currentQueueSize = drillQueue.size,
                targetWord = head.word,
                queuedWords = queuedWords,
                pool = spacerPool,
                cursor = spacerCursor,
                wordOf = { it.word },
            )
            spacerCursor = nextCur
            for (sp in spacers) {
                activeSpacerWords[sp.word] = true
                drillQueue.add(sp)
            }
        }

        val idx = if (drillQueue.isNotEmpty()) {
            step.targetGap.coerceAtMost(drillQueue.size).coerceAtLeast(1)
        } else {
            0
        }
        drillQueue.add(idx, head)
    }

    val progressFraction = when (phase) {
        LearnPhase.ENCODE -> (encodeIdx.toFloat() / (batch.size.coerceAtLeast(1) * 2f))
        LearnPhase.DRILL -> 0.5f + (graduatedCount.toFloat() / (batch.size.coerceAtLeast(1) * 2f))
        LearnPhase.DONE -> 1f
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Header + Progress
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        if (activeDrillInProgress) confirmExitDrill = true else onBack()
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
                Text(
                    text = when (phase) {
                        LearnPhase.ENCODE -> "Step 1/2 · Contextual Encoding"
                        LearnPhase.DRILL -> "Step 2/2 · Short-Lag Recall ($graduatedCount/${batch.size})"
                        LearnPhase.DONE -> if (graduatedCount > 0) "Batch Graduated" else "Batch Complete"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )
                TextButton(
                    onClick = {
                        if (activeDrillInProgress) confirmExitDrill = true else onGoSprint()
                    }
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Bolt,
                        contentDescription = null,
                        tint = VermilionPrimary,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.size(4.dp))
                    Text("Sprint", style = MaterialTheme.typography.labelMedium)
                }
            }
            LinearProgressIndicator(
                progress = { progressFraction },
                color = VermilionPrimary,
                trackColor = SumiElevated,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        when {
            batch.isEmpty() && phase != LearnPhase.DONE -> {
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
                        Text("No unlearned words ready", style = MaterialTheme.typography.headlineMedium)
                        Text(
                            "Open an anime episode in your library and fetch subtitles to extract new contextual vocabulary.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = WashiMuted,
                            textAlign = TextAlign.Center,
                        )
                        Button(
                            onClick = onGoLibrary,
                            colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                        ) {
                            Text("Open Anime Library")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            phase == LearnPhase.DONE -> {
                val nextCount = availableUnlearned.size.coerceAtMost(SrsEngine.LEARN_BATCH_SIZE)
                val userRank = SrsEngine.jlptRank(session?.userLevel)
                val epTotal = episodeDeckWords.size
                val epKnown = remember(episodeDeckWords, userRank) {
                    episodeDeckWords.count { c ->
                        val below = userRank in 1..50 && SrsEngine.jlptRank(c.level) < userRank
                        !SrsEngine.isUnlearnedCandidate(
                            hasExistingState = c.hasServerState,
                            state = c.state,
                            preference = c.preference,
                            knownSource = c.knownSource,
                            srsDueAtEpochMs = c.srsDueAtEpochMs,
                            isBelowUserLevel = below,
                        )
                    }
                }
                val epCoverage = SrsEngine.computeComprehensionPercent(epKnown, epTotal)
                val isWatchReady = epTotal > 0 && epCoverage >= SrsEngine.WATCH_READY_COVERAGE_PCT

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = SumiSurface),
                    border = BorderStroke(1.dp, SumiBorder),
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = if (graduatedCount > 0) "Batch graduated to SRS" else "All words marked known",
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = when (graduatedCount) {
                                0 -> "Skipped known vocabulary — no SRS drills needed for this batch."
                                1 -> "1 word encoded and scheduled for ${SrsEngine.INITIAL_CONSOLIDATION_HOURS}h consolidation, then daily Sprint reviews."
                                else -> "$graduatedCount words encoded and scheduled for ${SrsEngine.INITIAL_CONSOLIDATION_HOURS}h consolidation, then daily Sprint reviews."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = WashiMuted,
                            textAlign = TextAlign.Center,
                        )

                        if (epTotal > 0) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = SumiElevated,
                                border = BorderStroke(
                                    1.dp,
                                    if (isWatchReady) JadeSuccess.copy(alpha = 0.55f) else SumiBorder,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = if (isWatchReady) "🎬 Watch-Ready Unlocked!" else "Episode Comprehension",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isWatchReady) JadeSuccess else WashiForeground,
                                        )
                                        Text(
                                            text = "$epCoverage% ($epKnown/$epTotal)",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isWatchReady) JadeSuccess else VermilionPrimary,
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { (epCoverage / 100f).coerceIn(0f, 1f) },
                                        color = if (isWatchReady) JadeSuccess else VermilionPrimary,
                                        trackColor = SumiSurface,
                                        modifier = Modifier.fillMaxWidth().height(6.dp),
                                    )
                                    Text(
                                        text = if (isWatchReady) {
                                            "85%+ coverage reached — watch the episode now or play Watch Bingo!"
                                        } else {
                                            "Reach ${SrsEngine.WATCH_READY_COVERAGE_PCT}% vocabulary coverage for smooth episode comprehension."
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = WashiMuted,
                                    )
                                }
                            }
                        }

                        if (nextCount > 0) {
                            Button(
                                onClick = {
                                    batch.clear()
                                    encodeIdx = 0
                                    graduatedCount = 0
                                    phase = LearnPhase.ENCODE
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                            ) {
                                Text("Learn next $nextCount words", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        OutlinedButton(
                            onClick = onGoSprint,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                        ) {
                            Text("Back to Sprint")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            phase == LearnPhase.ENCODE && encodeCard != null -> {
                val kanjiList = remember(encodeCard.word) {
                    SrsEngine.extractKanjiCharacters(encodeCard.word)
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(vertical = 12.dp),
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = SumiSurface),
                    border = BorderStroke(1.dp, SumiBorder),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(22.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${encodeIdx + 1} / ${batch.size}",
                                style = MaterialTheme.typography.labelMedium,
                                color = WashiMuted,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (tvClipPath != null) {
                                    Surface(
                                        onClick = { viewModel.clipAudioPlayer.playFile(tvClipPath) },
                                        shape = RoundedCornerShape(10.dp),
                                        color = JadeSuccess.copy(alpha = 0.16f),
                                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.55f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Icon(
                                                Icons.Outlined.GraphicEq,
                                                contentDescription = "Play mined TV audio clip",
                                                tint = JadeSuccess,
                                                modifier = Modifier.size(15.dp),
                                            )
                                            Text(
                                                text = "TV Clip",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = JadeSuccess,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    onClick = {
                                        viewModel.tts.speak(
                                            encodeCard.reading ?: encodeCard.word,
                                            session?.learningLanguage ?: "ja"
                                        )
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = SumiElevated,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.VolumeUp,
                                            contentDescription = "Audio",
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text("Audio", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }

                        // Guided Errorless Encoding: Reading + Kanji + Meaning + Breakdown
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                        ) {
                            if (!encodeCard.reading.isNullOrBlank() && encodeCard.reading != encodeCard.word) {
                                Text(
                                    text = encodeCard.reading,
                                    fontSize = 21.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = VermilionPrimary,
                                )
                            }
                            Text(
                                text = encodeCard.word,
                                style = MaterialTheme.typography.displayLarge,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = encodeCard.meaning,
                                style = MaterialTheme.typography.headlineMedium,
                                textAlign = TextAlign.Center,
                            )
                            if (encodeCard.partOfSpeech.isNotBlank()) {
                                Text(
                                    text = encodeCard.partOfSpeech,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = WashiMuted,
                                )
                            }
                            if (kanjiList.size > 1) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (ch in kanjiList) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = SumiElevated,
                                            border = BorderStroke(1.dp, SumiBorder),
                                        ) {
                                            Text(
                                                text = ch,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Anime Scene Context Sentence + Translation
                        if (activeContext != null) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = SumiBackground.copy(alpha = 0.65f),
                                border = BorderStroke(1.dp, SumiBorder),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (activeContext.animeTitle.isNotBlank()) {
                                        Text(
                                            text = "${activeContext.animeTitle} · Ep ${activeContext.episodeNumber}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = WashiMuted,
                                        )
                                    }
                                    HighlightedSentenceText(
                                        sentence = activeContext.jp,
                                        targetWord = encodeCard.word,
                                    )
                                    if (activeContext.en.isNotBlank()) {
                                        Text(
                                            text = activeContext.en,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = WashiMuted,
                                        )
                                    }
                                }
                            }
                        } else {
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = ::onAlreadyKnow,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, SumiBorder),
                        modifier = Modifier
                            .weight(0.42f)
                            .height(62.dp),
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Outlined.FastForward, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("Known", fontWeight = FontWeight.SemiBold)
                            }
                            Text("Skip SRS", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                        }
                    }

                    Button(
                        onClick = ::onGotItEncode,
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                        modifier = Modifier
                            .weight(0.58f)
                            .height(62.dp),
                    ) {
                        Text(
                            text = if (encodeIdx + 1 < batch.size) "Got it — Next" else "Start Recall Drill",
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.size(6.dp))
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            }

            phase == LearnPhase.DRILL && drillCard != null -> {
                val isSpacer = activeSpacerWords[drillCard.word] == true
                val hits = if (isSpacer) 0 else (drillHits[drillCard.word] ?: 0)
                val blitzChoices = remember(drillCard.word, hits, distractorPool, drillQueue.size, graduatedCount) {
                    if (hits == 0) {
                        SrsEngine.buildMeaningChoices(
                            targetWord = drillCard.word,
                            targetMeaning = drillCard.meaning,
                            targetPos = drillCard.partOfSpeech,
                            pool = distractorPool,
                            seed = drillQueue.size + graduatedCount,
                        )
                    } else {
                        emptyList()
                    }
                }
                val isBlitzMode = hits == 0 && blitzChoices.size == 4
                val hasDistinctReading = !drillCard.reading.isNullOrBlank() && drillCard.reading != drillCard.word
                // Keep kana reading visible on Hit 1 (Blitz) & Hit 2 (Sound Recall), fading on Hit 3 (Kanji Recall)
                val showDrillReading = hasDistinctReading && (drillRevealed || drillReadingPeeked || hits < 2)
                val reqHits = SrsEngine.LEARN_GRADUATION_RECALLS

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(vertical = 12.dp)
                        .clickable(enabled = !isBlitzMode && !drillRevealed) {
                            drillRevealed = true
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        },
                    shape = RoundedCornerShape(22.dp),
                    colors = CardDefaults.cardColors(containerColor = SumiSurface),
                    border = BorderStroke(1.dp, SumiBorder),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(22.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    isSpacer -> "Quick Spacer · Clears working memory"
                                    isBlitzMode -> "Speed Blitz · Pick meaning (1/$reqHits)"
                                    hits < 2 -> "Sound Recall · Word + Kana → Meaning (${hits + 1}/$reqHits)"
                                    else -> "Final Recall · Kanji → Meaning ($reqHits/$reqHits)"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = WashiMuted,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (tvClipPath != null) {
                                    Surface(
                                        onClick = { viewModel.clipAudioPlayer.playFile(tvClipPath) },
                                        shape = RoundedCornerShape(10.dp),
                                        color = JadeSuccess.copy(alpha = 0.16f),
                                        border = BorderStroke(1.dp, JadeSuccess.copy(alpha = 0.55f)),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Icon(
                                                Icons.Outlined.GraphicEq,
                                                contentDescription = "Play mined TV audio clip",
                                                tint = JadeSuccess,
                                                modifier = Modifier.size(15.dp),
                                            )
                                            Text(
                                                text = "TV Clip",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = JadeSuccess,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                    }
                                }
                                Surface(
                                    onClick = {
                                        viewModel.tts.speak(
                                            drillCard.reading ?: drillCard.word,
                                            session?.learningLanguage ?: "ja"
                                        )
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = SumiElevated,
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.VolumeUp,
                                            contentDescription = "Audio",
                                            modifier = Modifier.size(15.dp),
                                        )
                                        Text("Audio", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                                .verticalScroll(rememberScrollState()),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                if (showDrillReading) {
                                    Text(
                                        text = drillCard.reading!!,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = VermilionPrimary,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                } else if (!drillRevealed && hasDistinctReading) {
                                    Surface(
                                        onClick = {
                                            drillReadingPeeked = true
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        },
                                        shape = RoundedCornerShape(50),
                                        color = SumiElevated,
                                        border = BorderStroke(1.dp, SumiBorder),
                                    ) {
                                        Text(
                                            text = "かな · Peek reading",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = WashiMuted,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                }
                                Text(
                                    text = drillCard.word,
                                    style = MaterialTheme.typography.displayLarge,
                                    textAlign = TextAlign.Center,
                                )
                            }

                            if (activeContext != null) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = SumiBackground.copy(alpha = 0.65f),
                                    border = BorderStroke(1.dp, SumiBorder),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        HighlightedSentenceText(
                                            sentence = activeContext.jp,
                                            targetWord = drillCard.word,
                                        )
                                        if (drillRevealed && activeContext.en.isNotBlank()) {
                                            Text(
                                                text = activeContext.en,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = WashiMuted,
                                            )
                                        }
                                    }
                                }
                            }

                            if (isBlitzMode) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    blitzChoices.forEachIndexed { idx, choice ->
                                        val isWrongSelected = wrongBlitzIdx == idx
                                        val showAnswerColors = wrongBlitzIdx != null
                                        val borderColor = when {
                                            showAnswerColors && choice.isCorrect -> JadeSuccess
                                            isWrongSelected -> CrimsonAgain
                                            else -> SumiBorder
                                        }
                                        val bgColor = when {
                                            showAnswerColors && choice.isCorrect -> JadeSuccess.copy(alpha = 0.18f)
                                            isWrongSelected -> CrimsonAgain.copy(alpha = 0.16f)
                                            else -> SumiElevated
                                        }
                                        Surface(
                                            onClick = {
                                                if (wrongBlitzIdx != null) return@Surface
                                                if (choice.isCorrect) {
                                                    onDrillGrade(true)
                                                } else {
                                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    wrongBlitzIdx = idx
                                                    drillRevealed = true
                                                }
                                            },
                                            shape = RoundedCornerShape(12.dp),
                                            color = bgColor,
                                            border = BorderStroke(1.dp, borderColor),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = choice.meaning,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Medium,
                                                color = WashiForeground,
                                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                            )
                                        }
                                    }
                                }
                            } else if (drillRevealed) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = drillCard.meaning,
                                        style = MaterialTheme.typography.headlineMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    if (drillCard.partOfSpeech.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = SumiElevated,
                                        ) {
                                            Text(
                                                text = drillCard.partOfSpeech,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = WashiMuted,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Text(
                            text = when {
                                isBlitzMode && wrongBlitzIdx == null -> "Tap the matching meaning, or tap I don't know"
                                isBlitzMode -> "Review the correct meaning in green, then continue"
                                !drillRevealed -> "Recall English meaning · Tap card to reveal"
                                else -> ""
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = WashiMuted,
                        )
                    }
                }

                if (isBlitzMode) {
                    if (wrongBlitzIdx != null) {
                        Button(
                            onClick = { onDrillGrade(false) },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
                            modifier = Modifier.fillMaxWidth().height(60.dp),
                        ) {
                            Text(
                                text = if (isSpacer) "Got it — Continue" else "Got it — Re-queue",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                wrongBlitzIdx = -1
                                drillRevealed = true
                            },
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, SumiBorder),
                            modifier = Modifier.fillMaxWidth().height(60.dp),
                        ) {
                            Text(
                                text = "I don't know",
                                color = WashiMuted,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                } else if (!drillRevealed) {
                    Button(
                        onClick = {
                            drillRevealed = true
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        },
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SumiElevated,
                            contentColor = WashiForeground,
                        ),
                        modifier = Modifier.fillMaxWidth().height(64.dp),
                    ) {
                        Text("Tap to Reveal", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    val nextHitNum = hits + 1
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onDrillGrade(false) },
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, CrimsonAgain.copy(alpha = 0.55f)),
                            modifier = Modifier.weight(1f).height(64.dp),
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = null, tint = CrimsonAgain, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(4.dp))
                            Text("Show again", color = CrimsonAgain, fontWeight = FontWeight.SemiBold)
                        }

                        Button(
                            onClick = { onDrillGrade(true) },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = JadeSuccess),
                            modifier = Modifier.weight(1f).height(64.dp),
                        ) {
                            Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(4.dp))
                            Text(
                                text = if (nextHitNum >= reqHits) {
                                    "Graduate ($nextHitNum/$reqHits)"
                                } else {
                                    "Recalled ($nextHitNum/$reqHits)"
                                },
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmExitDrill) {
        AlertDialog(
            onDismissRequest = { confirmExitDrill = false },
            containerColor = SumiSurface,
            title = { Text("Leave recall drill?") },
            text = {
                Text(
                    "Words still in this drill haven't graduated to SRS yet ($graduatedCount/${batch.size} graduated).",
                    color = WashiMuted,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmExitDrill = false
                        onBack()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CrimsonAgain),
                ) {
                    Text("Leave drill")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExitDrill = false }) {
                    Text("Keep drilling")
                }
            },
        )
    }
}
