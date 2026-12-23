package app.tatani.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
    isSyncCurrentlyActive: Boolean = false,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val savedIp by sessionStore.tvSyncIp.collectAsState()
    val savedFontPx by sessionStore.tvOverlayFontSizePx.collectAsState()
    val savedYOffsetPx by sessionStore.tvOverlayYOffsetPx.collectAsState()
    val savedBgAlpha by sessionStore.tvOverlayBgAlpha.collectAsState()
    val savedTransLang by sessionStore.tvTranslationLang.collectAsState()
    val savedGeminiKey by sessionStore.tvGeminiApiKey.collectAsState()

    var ipInput by remember(savedIp) { mutableStateOf(savedIp) }
    var fontSlider by remember(savedFontPx) { mutableFloatStateOf(savedFontPx.toFloat()) }
    var yOffsetSlider by remember(savedYOffsetPx) { mutableFloatStateOf(savedYOffsetPx.toFloat()) }
    var bgAlphaSlider by remember(savedBgAlpha) { mutableFloatStateOf(savedBgAlpha.toFloat()) }
    var selectedTransLang by remember(savedTransLang) { mutableStateOf(savedTransLang) }
    var geminiKeyInput by remember(savedGeminiKey) { mutableStateOf(savedGeminiKey) }
    var showGeminiKey by remember { mutableStateOf(false) }

    var probing by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<TvDaemonProbeResult?>(null) }

    fun persistAll() {
        sessionStore.setTvSyncIp(ipInput.trim().ifEmpty { SessionStore.DEFAULT_TV_IP })
        sessionStore.setTvOverlayStyle(
            fontSizePx = fontSlider.roundToInt(),
            yOffsetPx = yOffsetSlider.roundToInt(),
            bgAlpha = bgAlphaSlider.roundToInt(),
        )
        sessionStore.setTvTranslationLang(selectedTransLang)
        sessionStore.setTvGeminiApiKey(geminiKeyInput)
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
                Text("Samsung TV Live Sync")
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = "Streams live HDMI audio over LAN (:8892) to lock subtitle timestamps offline and renders crisp antialiased subtitles on your TV's X11 overlay (:8895).",
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
                )

                OutlinedTextField(
                    value = ipInput,
                    onValueChange = { ipInput = it },
                    label = { Text("Samsung TV LAN IP") },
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
                            val fPx = fontSlider.roundToInt()
                            val yPx = yOffsetSlider.roundToInt()
                            val alpha = bgAlphaSlider.roundToInt()
                            val res = TvSyncProtocols.probeTvDaemons(
                                tvIp = targetIp,
                                fontSizePx = fPx,
                                yOffsetPx = yPx,
                                bgAlpha = alpha,
                                showPreviewOnTv = !isSyncCurrentlyActive,
                            )
                            probeResult = res
                            probing = false
                            if (res.overlayReachable && !isSyncCurrentlyActive) {
                                delay(2600L)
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
                        Text("Testing :8895 & :8892…")
                    } else {
                        Text(
                            text = if (isSyncCurrentlyActive) "Test TV Connection" else "Test Connection & Preview on TV",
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "TV X11 Overlay Style",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(
                        onClick = {
                            fontSlider = 52f
                            yOffsetSlider = 24f
                            bgAlphaSlider = 145f
                            sessionStore.setTvOverlayStyle(52, 24, 145)
                        }
                    ) {
                        Text("Reset Defaults", style = MaterialTheme.typography.labelMedium)
                    }
                }

                // Font size slider (24..96 px)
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
                        valueRange = 24f..96f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                // Bottom Y Offset slider (0..180 px)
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
                        valueRange = 0f..180f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                // Backdrop pill opacity slider (0..235)
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Backdrop Pill Opacity", style = MaterialTheme.typography.labelMedium, color = WashiMuted)
                        val alphaInt = bgAlphaSlider.roundToInt()
                        Text(
                            text = if (alphaInt == 0) "0 (Outline only)" else "$alphaInt / 235",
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
                        valueRange = 0f..235f,
                        colors = SliderDefaults.colors(
                            thumbColor = VermilionPrimary,
                            activeTrackColor = VermilionPrimary,
                        ),
                    )
                }

                HorizontalDivider(color = SumiBorder)

                Text(
                    text = "TV Translation Track Language",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Used when TV Overlay Track is set to \"TV: Translation\" or \"TV: Dual\" so you can show English/German on the TV while keeping Japanese clickable on your phone.",
                    style = MaterialTheme.typography.labelMedium,
                    color = WashiMuted,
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
                    text = "Optional Instant AI Lock (Gemini 2.5 Flash)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Offline speech-rhythm sync always runs with zero API calls. Adding an optional Gemini API key unlocks ~8s instant cross-language lock (JP audio → EN/DE/JP cues) and the manual \"✦ AI Sync\" button.",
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
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
