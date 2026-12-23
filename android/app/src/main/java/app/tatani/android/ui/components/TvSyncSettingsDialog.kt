package app.tatani.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.tatani.android.data.remote.SessionStore
import app.tatani.android.tvsync.TvDaemonProbeResult
import app.tatani.android.tvsync.TvSyncEngine
import app.tatani.android.tvsync.TvSyncProtocols
import app.tatani.android.ui.theme.AmberAccent
import app.tatani.android.ui.theme.CrimsonAgain
import app.tatani.android.ui.theme.JadeSuccess
import app.tatani.android.ui.theme.SumiBorder
import app.tatani.android.ui.theme.SumiElevated
import app.tatani.android.ui.theme.SumiSurface
import app.tatani.android.ui.theme.VermilionPrimary
import app.tatani.android.ui.theme.WashiForeground
import app.tatani.android.ui.theme.WashiMuted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvSyncSettingsDialog(
    sessionStore: SessionStore,
    tvSyncEngine: TvSyncEngine,
    isSyncCurrentlyActive: Boolean = false,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val savedIp by sessionStore.tvSyncIp.collectAsState()
    val savedFontPx by sessionStore.tvOverlayFontSizePx.collectAsState()
    val savedYOffsetPx by sessionStore.tvOverlayYOffsetPx.collectAsState()
    val savedBgAlpha by sessionStore.tvOverlayBgAlpha.collectAsState()
    val savedHoldMs by sessionStore.tvSubtitleHoldMs.collectAsState()
    val savedTransLang by sessionStore.tvTranslationLang.collectAsState()
    val savedGeminiKey by sessionStore.tvGeminiApiKey.collectAsState()
    val savedGeminiModel by sessionStore.tvGeminiModel.collectAsState()
    val cachedModels by sessionStore.tvGeminiCachedModels.collectAsState()

    var ipInput by remember(savedIp) { mutableStateOf(savedIp) }
    var fontSlider by remember(savedFontPx) { mutableFloatStateOf(savedFontPx.toFloat()) }
    var yOffsetSlider by remember(savedYOffsetPx) { mutableFloatStateOf(savedYOffsetPx.toFloat()) }
    var bgAlphaSlider by remember(savedBgAlpha) { mutableFloatStateOf(savedBgAlpha.toFloat()) }
    var selectedHoldMs by remember(savedHoldMs) { mutableLongStateOf(savedHoldMs) }
    var selectedTransLang by remember(savedTransLang) { mutableStateOf(savedTransLang) }
    var geminiKeyInput by remember(savedGeminiKey) { mutableStateOf(savedGeminiKey) }
    var selectedModelId by remember(savedGeminiModel) { mutableStateOf(savedGeminiModel) }
    var showGeminiKey by remember { mutableStateOf(false) }

    var probing by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<TvDaemonProbeResult?>(null) }
    var previewClearJob by remember { mutableStateOf<Job?>(null) }

    var fetchingModels by remember { mutableStateOf(false) }
    var modelFetchError by remember { mutableStateOf<String?>(null) }
    var modelFetchCount by remember { mutableStateOf<Int?>(null) }
    var modelMenuExpanded by remember { mutableStateOf(false) }

    fun persistAll() {
        sessionStore.setTvSyncIp(ipInput.trim().ifEmpty { SessionStore.DEFAULT_TV_IP })
        sessionStore.setTvOverlayStyle(
            fontSizePx = fontSlider.roundToInt(),
            yOffsetPx = yOffsetSlider.roundToInt(),
            bgAlpha = bgAlphaSlider.roundToInt(),
        )
        sessionStore.setTvSubtitleHoldMs(selectedHoldMs)
        sessionStore.setTvTranslationLang(selectedTransLang)
        sessionStore.setTvGeminiApiKey(geminiKeyInput)
        sessionStore.setTvGeminiModel(selectedModelId)
    }

    fun sendStylePreviewToTvIfSafe() {
        if (isSyncCurrentlyActive) return
        val targetIp = ipInput.trim().ifEmpty { SessionStore.DEFAULT_TV_IP }
        val fPx = fontSlider.roundToInt()
        val yPx = yOffsetSlider.roundToInt()
        val alpha = bgAlphaSlider.roundToInt()
        previewClearJob?.cancel()
        previewClearJob = scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    DatagramSocket().use { sock ->
                        val payload = TvSyncProtocols.formatOverlayShowCommand(
                            sizePx = fPx,
                            yOffset = yPx,
                            bgAlpha = alpha,
                            text = "字幕プレビュー · Tatani TV Subtitles",
                        )
                        sock.send(
                            DatagramPacket(
                                payload,
                                payload.size,
                                InetAddress.getByName(targetIp),
                                TvSyncProtocols.OVERLAY_PORT,
                            )
                        )
                    }
                }
            }
            delay(4_500L)
            if (!isSyncCurrentlyActive) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        DatagramSocket().use { sock ->
                            val clear = "CLEAR".toByteArray(StandardCharsets.US_ASCII)
                            sock.send(
                                DatagramPacket(
                                    clear,
                                    clear.size,
                                    InetAddress.getByName(targetIp),
                                    TvSyncProtocols.OVERLAY_PORT,
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    fun triggerFetchModels() {
        val cleanKey = geminiKeyInput.trim()
        if (cleanKey.isEmpty() || fetchingModels) return
        sessionStore.setTvGeminiApiKey(cleanKey)
        scope.launch {
            fetchingModels = true
            modelFetchError = null
            val res = tvSyncEngine.fetchAvailableGeminiModels(cleanKey)
            fetchingModels = false
            res.onSuccess { options ->
                val ids = options.map { it.id }
                sessionStore.setTvGeminiCachedModels(ids)
                modelFetchCount = ids.size
                val chosen = if (selectedModelId in ids) selectedModelId else ids.first()
                selectedModelId = chosen
                sessionStore.setTvGeminiModel(chosen)
            }.onFailure { err ->
                modelFetchError = err.message ?: "Couldn't fetch Gemini models."
            }
        }
    }

    // Auto-fetch models if a key was already saved and the model list hasn't been loaded yet
    LaunchedEffect(Unit) {
        if (geminiKeyInput.isNotBlank() && cachedModels.isEmpty()) {
            triggerFetchModels()
        }
    }

    AlertDialog(
        onDismissRequest = {
            persistAll()
            onDismiss()
        },
        containerColor = SumiSurface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Tv,
                    contentDescription = null,
                    tint = VermilionPrimary,
                    modifier = Modifier.size(22.dp),
                )
                Text("TV Subtitles Setup")
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = ipInput,
                    onValueChange = { ipInput = it },
                    label = { Text("TV Local IP Address") },
                    placeholder = { Text(SessionStore.DEFAULT_TV_IP) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedButton(
                    onClick = {
                        persistAll()
                        scope.launch {
                            probing = true
                            probeResult = null
                            val targetIp = ipInput.trim().ifEmpty { SessionStore.DEFAULT_TV_IP }
                            val res = TvSyncProtocols.probeTvDaemons(
                                tvIp = targetIp,
                                fontSizePx = fontSlider.roundToInt(),
                                yOffsetPx = yOffsetSlider.roundToInt(),
                                bgAlpha = bgAlphaSlider.roundToInt(),
                                showPreviewOnTv = false,
                            )
                            probeResult = res
                            probing = false
                            if (res.overlayReachable && !isSyncCurrentlyActive) {
                                sendStylePreviewToTvIfSafe()
                            }
                        }
                    },
                    enabled = !probing,
                    border = BorderStroke(1.dp, VermilionPrimary.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (probing) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = VermilionPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Checking TV…")
                    } else {
                        Text(
                            text = if (isSyncCurrentlyActive) "Check TV Connection" else "Test Connection & Preview on TV",
                            color = WashiForeground,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                val probe = probeResult
                if (probe != null) {
                    val allGood = probe.overlayReachable && probe.audioReachable
                    val partial = probe.overlayReachable || probe.audioReachable
                    val tone = when {
                        allGood -> JadeSuccess
                        partial -> AmberAccent
                        else -> CrimsonAgain
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SumiElevated,
                        border = BorderStroke(1.dp, tone.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (allGood) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                                contentDescription = null,
                                tint = tone,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = probe.summary,
                                style = MaterialTheme.typography.labelMedium,
                                color = WashiForeground,
                            )
                        }
                    }
                }

                HorizontalDivider(color = SumiBorder)

                // Subtitle Hold / Reading Duration
                Text(
                    text = "Subtitle Hold Time",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Keeps lines on the TV after speech ends so short lines never vanish before you finish reading (never overlaps the next line).",
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val holdOptions = listOf(
                        1_500L to "+1.5s",
                        SessionStore.DEFAULT_TV_HOLD_MS to "+3s",
                        5_000L to "+5s",
                        SessionStore.HOLD_UNTIL_NEXT_LINE_MS to "Until next line",
                    )
                    for ((ms, label) in holdOptions) {
                        FilterChip(
                            selected = selectedHoldMs == ms,
                            onClick = {
                                selectedHoldMs = ms
                                sessionStore.setTvSubtitleHoldMs(ms)
                            },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = VermilionPrimary.copy(alpha = 0.22f),
                                selectedLabelColor = WashiForeground,
                            ),
                        )
                    }
                }

                HorizontalDivider(color = SumiBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "TV Subtitle Appearance",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = {
                            fontSlider = 52f
                            yOffsetSlider = 24f
                            bgAlphaSlider = 145f
                            sessionStore.setTvOverlayStyle(52, 24, 145)
                            if (probeResult?.overlayReachable == true) sendStylePreviewToTvIfSafe()
                        }
                    ) {
                        Text("Reset", style = MaterialTheme.typography.labelMedium)
                    }
                }

                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Font Size", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                        Text(
                            "${fontSlider.roundToInt()} px",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Slider(
                        value = fontSlider,
                        onValueChange = {
                            fontSlider = it
                            sessionStore.setTvOverlayStyle(
                                it.roundToInt(),
                                yOffsetSlider.roundToInt(),
                                bgAlphaSlider.roundToInt(),
                            )
                        },
                        onValueChangeFinished = {
                            if (probeResult?.overlayReachable == true) sendStylePreviewToTvIfSafe()
                        },
                        valueRange = 24f..96f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Height From Bottom", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                        Text(
                            "${yOffsetSlider.roundToInt()} px",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Slider(
                        value = yOffsetSlider,
                        onValueChange = {
                            yOffsetSlider = it
                            sessionStore.setTvOverlayStyle(
                                fontSlider.roundToInt(),
                                it.roundToInt(),
                                bgAlphaSlider.roundToInt(),
                            )
                        },
                        onValueChangeFinished = {
                            if (probeResult?.overlayReachable == true) sendStylePreviewToTvIfSafe()
                        },
                        valueRange = 0f..180f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Backdrop Opacity", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                        val alphaInt = bgAlphaSlider.roundToInt()
                        Text(
                            text = if (alphaInt == 0) "Outline only" else "${(alphaInt * 100) / 235}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Slider(
                        value = bgAlphaSlider,
                        onValueChange = {
                            bgAlphaSlider = it
                            sessionStore.setTvOverlayStyle(
                                fontSlider.roundToInt(),
                                yOffsetSlider.roundToInt(),
                                it.roundToInt(),
                            )
                        },
                        onValueChangeFinished = {
                            if (probeResult?.overlayReachable == true) sendStylePreviewToTvIfSafe()
                        },
                        valueRange = 0f..235f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                HorizontalDivider(color = SumiBorder)

                Text(
                    text = "TV Translation Language",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val langs = listOf(
                        "en" to "English",
                        "de" to "Deutsch",
                        "es" to "Español",
                        "fr" to "Français",
                    )
                    for ((code, label) in langs) {
                        FilterChip(
                            selected = selectedTransLang == code,
                            onClick = {
                                selectedTransLang = code
                                sessionStore.setTvTranslationLang(code)
                            },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = VermilionPrimary.copy(alpha = 0.22f),
                                selectedLabelColor = WashiForeground,
                            ),
                        )
                    }
                }

                HorizontalDivider(color = SumiBorder)

                Text(
                    text = "Optional AI Instant Sync",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Local audio sync works offline with zero API calls. Add a Gemini API key if you also want faster ~8s cross-language audio matching.",
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )
                OutlinedTextField(
                    value = geminiKeyInput,
                    onValueChange = { geminiKeyInput = it },
                    label = { Text("Gemini API Key (optional)") },
                    placeholder = { Text("AIza…") },
                    singleLine = true,
                    visualTransformation = if (showGeminiKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showGeminiKey = !showGeminiKey }) {
                            Icon(
                                imageVector = if (showGeminiKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (showGeminiKey) "Hide key" else "Show key",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = ::triggerFetchModels,
                        enabled = geminiKeyInput.isNotBlank() && !fetchingModels,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (fetchingModels) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = VermilionPrimary,
                                modifier = Modifier.size(15.dp),
                            )
                        } else {
                            Icon(
                                Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (fetchingModels) "Fetching available models…" else "Fetch Available Models",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (!modelFetchError.isNullOrBlank()) {
                    Text(
                        text = modelFetchError!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = CrimsonAgain,
                    )
                } else if (modelFetchCount != null) {
                    Text(
                        text = "Found $modelFetchCount active models — choose one below:",
                        style = MaterialTheme.typography.labelMedium,
                        color = JadeSuccess,
                    )
                }

                val availableModels = remember(cachedModels, selectedModelId) {
                    if (selectedModelId.isNotBlank() && selectedModelId !in cachedModels) {
                        listOf(selectedModelId) + cachedModels
                    } else {
                        cachedModels
                    }
                }

                if (availableModels.isNotEmpty()) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            onClick = { modelMenuExpanded = true },
                            shape = RoundedCornerShape(12.dp),
                            color = SumiElevated,
                            border = BorderStroke(1.dp, SumiBorder),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Selected Model",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = WashiMuted,
                                    )
                                    Text(
                                        text = selectedModelId.ifBlank { availableModels.first() },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                Icon(
                                    imageVector = Icons.Outlined.ArrowDropDown,
                                    contentDescription = "Choose model",
                                    tint = WashiForeground,
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = modelMenuExpanded,
                            onDismissRequest = { modelMenuExpanded = false },
                        ) {
                            for (modelId in availableModels) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = modelId,
                                            fontWeight = if (modelId == selectedModelId) FontWeight.Bold else FontWeight.Normal,
                                            color = if (modelId == selectedModelId) JadeSuccess else WashiForeground,
                                        )
                                    },
                                    onClick = {
                                        selectedModelId = modelId
                                        sessionStore.setTvGeminiModel(modelId)
                                        modelMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    persistAll()
                    onDismiss()
                },
                colors = ButtonDefaults.buttonColors(containerColor = VermilionPrimary),
            ) {
                Text("Done")
            }
        },
    )
}
