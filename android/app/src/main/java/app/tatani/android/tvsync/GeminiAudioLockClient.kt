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

/**
 * Optional instant cross-language audio-to-subtitle timestamp lock using `gemini-2.5-flash`.
 * Sends ~10 seconds of 16 kHz mono WAV audio alongside the numbered episode cue list, snapping
 * playback time across languages (e.g. Japanese audio <-> English / German / Japanese subtitles)
 * before handing maintenance back to the zero-API local speech-rhythm correlator.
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

    suspend fun matchAudioClipToTimeline(
        apiKey: String,
        wavBytes: ByteArray,
        cues: List<RawTimedCue>,
        clipDurationSec: Double,
    ): Result<GeminiAudioLockResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanKey = apiKey.trim()
            if (cleanKey.isEmpty()) error("Gemini API key is not set.")
            if (cues.isEmpty()) error("No subtitle cues loaded.")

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

            val req = Request.Builder()
                .url(GEMINI_FLASH_URL)
                .header("x-goog-api-key", cleanKey)
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException("Gemini AI Sync HTTP ${resp.code}: ${raw.take(160)}")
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
                parsed
            }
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
        private const val GEMINI_FLASH_URL =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
    }
}
