package app.tatani.android.tvsync

import app.tatani.android.watch.RawTimedCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
data class GeminiAudioLockResponse(
    @SerialName("cue_index") val cueIndex: Int = -1,
    @SerialName("timestamp_at_clip_end_sec") val timestampAtClipEndSec: Double = -1.0,
    val confidence: Double = 0.0,
)

data class GeminiModelOption(
    val id: String,
    val displayName: String,
)

/**
 * Optional instant cross-language audio-to-subtitle timestamp lock using live Gemini models
 * discovered dynamically from `GET /v1beta/models` (so retired model IDs never break AI Sync).
 */
class GeminiAudioLockClient(
    httpClient: OkHttpClient? = null,
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val http: OkHttpClient = httpClient ?: OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /**
     * Queries Google's live `/v1beta/models` catalog for the user's API key, returning active
     * `gemini-*` models supporting `generateContent`, ranked with newest Flash models first.
     */
    suspend fun fetchAvailableModels(apiKey: String): Result<List<GeminiModelOption>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) error("Enter your Gemini API key first.")

            val collected = LinkedHashMap<String, GeminiModelOption>()
            var pageToken: String? = null
            var pages = 0

            while (pages < 4) {
                pages++
                val url = if (pageToken.isNullOrBlank()) {
                    "$MODELS_BASE_URL?pageSize=100"
                } else {
                    "$MODELS_BASE_URL?pageSize=100&pageToken=$pageToken"
                }
                val req = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", cleanKey)
                    .get()
                    .build()

                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}: ${raw.take(160)}")
                    }
                    val root = json.parseToJsonElement(raw).jsonObject
                    val modelsArr = root["models"]?.jsonArray
                    if (modelsArr != null) {
                        for (el in modelsArr) {
                            val obj = el.jsonObject
                            val rawName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                            val id = rawName.removePrefix("models/").trim()
                            if (!isEligibleMultimodalGeminiModel(id)) continue

                            val methods = obj["supportedGenerationMethods"]?.jsonArray
                                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                                .orEmpty()
                            if ("generateContent" !in methods) continue

                            val display = obj["displayName"]?.jsonPrimitive?.contentOrNull?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?: id
                            collected[id] = GeminiModelOption(id = id, displayName = display)
                        }
                    }
                    pageToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                if (pageToken == null) break
            }

            if (collected.isEmpty()) {
                error("No generateContent-capable Gemini models returned for this API key.")
            }

            collected.values.sortedWith(
                compareByDescending<GeminiModelOption> { rankModelForAudioSync(it.id) }
                    .thenByDescending { it.id }
            )
        }
    }

    suspend fun matchAudioClipToTimeline(
        apiKey: String,
        modelId: String = "",
        wavBytes: ByteArray,
        cues: List<RawTimedCue>,
        clipDurationSec: Double,
        onResolvedModel: (String) -> Unit = {},
    ): Result<GeminiAudioLockResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) error("Gemini API key is not set.")
            if (cues.isEmpty()) error("No subtitle cues loaded.")

            var targetModel = modelId.trim().removePrefix("models/")
            if (targetModel.isEmpty()) {
                val discovered = fetchAvailableModels(cleanKey).getOrThrow()
                targetModel = discovered.first().id
                onResolvedModel(targetModel)
            }

            val cueTranscript = buildCueTranscriptForPrompt(cues)
            val base64Wav = Base64.getEncoder().encodeToString(wavBytes)

            val prompt = """
                You are synchronizing live anime TV audio (~${String.format(Locale.US, "%.1f", clipDurationSec)}s clip) to the numbered subtitle timeline below.
                The audio language (usually Japanese) may differ from the subtitle language (Japanese, English, German, Spanish, or French).
                Listen to the spoken dialogue, meaning, names, exclamations, and speech/pause cadence in the audio clip, identify the exact matching dialogue cue(s) in the list, and estimate the exact episode timestamp in seconds at the VERY END of this audio clip.

                Return strict JSON ONLY matching this schema:
                {"cue_index": <integer index of the last cue heard or -1 if no match>, "timestamp_at_clip_end_sec": <float seconds at the very end of the audio clip>, "confidence": <float 0.0 to 1.0>}

                SUBTITLE CUES ([index | startSec-endSec] text):
                $cueTranscript
            """.trimIndent()

            val bodyJson = buildJsonObject {
                put(
                    "contents",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put(
                                    "parts",
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put(
                                                    "inline_data",
                                                    buildJsonObject {
                                                        put("mime_type", "audio/wav")
                                                        put("data", base64Wav)
                                                    }
                                                )
                                            }
                                        )
                                        add(buildJsonObject { put("text", prompt) })
                                    }
                                )
                            }
                        )
                    }
                )
                put(
                    "generationConfig",
                    buildJsonObject {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.1)
                        put("maxOutputTokens", 180)
                    }
                )
            }.toString()

            try {
                executeGenerateContent(cleanKey, targetModel, bodyJson, cues)
            } catch (notFound: ModelNotFoundHttpException) {
                // Selected model was retired — auto-discover live models and retry once!
                val fallbackModel = fetchAvailableModels(cleanKey).getOrNull()
                    ?.firstOrNull { !it.id.equals(targetModel, ignoreCase = true) }
                    ?.id
                    ?: throw notFound
                onResolvedModel(fallbackModel)
                executeGenerateContent(cleanKey, fallbackModel, bodyJson, cues)
            }
        }
    }

    private class ModelNotFoundHttpException(message: String) : IOException(message)

    private fun executeGenerateContent(
        apiKey: String,
        modelId: String,
        bodyJson: String,
        cues: List<RawTimedCue>,
    ): GeminiAudioLockResponse {
        val req = Request.Builder()
            .url("$MODELS_BASE_URL/$modelId:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(bodyJson.toRequestBody(jsonMedia))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 404) {
                throw ModelNotFoundHttpException("Model '$modelId' is no longer available (HTTP 404).")
            }
            if (!resp.isSuccessful) {
                throw IOException("AI Sync ($modelId) HTTP ${resp.code}: ${raw.take(160)}")
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val textPart = root["candidates"]?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("parts")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("text")?.jsonPrimitive?.contentOrNull
                ?: error("Empty Gemini response")

            val cleanedJson = textPart
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
            val parsed = json.decodeFromString<GeminiAudioLockResponse>(cleanedJson)
            val maxEpisodeSec = (cues.maxOf { it.endMs } / 1000.0) + 90.0
            if (parsed.timestampAtClipEndSec < 0.0 || parsed.timestampAtClipEndSec > maxEpisodeSec) {
                error("AI timestamp out of episode range (${parsed.timestampAtClipEndSec}s)")
            }
            return parsed
        }
    }

    internal fun buildCueTranscriptForPrompt(cues: List<RawTimedCue>, maxChars: Int = 65_000): String {
        val sb = StringBuilder(minOf(maxChars, cues.size * 48))
        for ((idx, c) in cues.withIndex()) {
            val sSec = String.format(Locale.US, "%.1f", c.startMs / 1000.0)
            val eSec = String.format(Locale.US, "%.1f", c.endMs / 1000.0)
            val oneLine = c.text.replace('\n', ' ').trim()
            if (oneLine.isEmpty()) continue
            val line = "[$idx | $sSec-$eSec] $oneLine\n"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString()
    }

    companion object {
        private const val MODELS_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private val VERSION_RE = Regex("""^gemini-(\d+)(?:\.(\d+))?""")

        internal fun isEligibleMultimodalGeminiModel(id: String): Boolean {
            val lower = id.lowercase(Locale.US)
            if (!lower.startsWith("gemini-")) return false
            if (lower.startsWith("gemini-1.") ||
                lower.startsWith("gemini-2.0") ||
                lower.startsWith("gemini-2.5")
            ) {
                return false
            }
            val excludedTokens = listOf(
                "embedding",
                "imagen",
                "veo",
                "-tts",
                "aqa",
                "robotics",
                "computer-use",
                "image-generation",
                "live",
                "transcribe",
                "decision",
            )
            return excludedTokens.none { it in lower }
        }

        internal fun rankModelForAudioSync(id: String): Int {
            val lower = id.lowercase(Locale.US)
            val match = VERSION_RE.find(lower)
            val major = match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val minor = match?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
            val genScore = major * 100 + minor * 10
            val tierScore = when {
                "flash" in lower && "lite" !in lower -> 40
                "flash-lite" in lower -> 35
                "pro" in lower -> 20
                else -> 10
            }
            val aliasPenalty = if ("latest" in lower || "001" in lower || "002" in lower) -2 else 0
            return genScore + tierScore + aliasPenalty
        }
    }
}
