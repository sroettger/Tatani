package app.tatani.android.watch

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class VoiceInputPhase {
    IDLE,
    LISTENING,
    PROCESSING,
    ERROR,
}

/**
 * Main-thread lifecycle manager for Android's on-device `SpeechRecognizer` powering the 1-tap
 * Push-to-Talk voice follow-up button in Watch Companion Mode.
 */
class SpeechRecognizerManager(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    private val _phase = MutableStateFlow(VoiceInputPhase.IDLE)
    val phase: StateFlow<VoiceInputPhase> = _phase.asStateFlow()

    private val _partialText = MutableStateFlow("")
    val partialText: StateFlow<String> = _partialText.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private var onFinalResultCallback: ((String) -> Unit)? = null

    fun isAvailable(): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    fun startListening(
        localeTag: String = Locale.getDefault().toLanguageTag(),
        onFinalTranscript: (String) -> Unit,
    ) {
        mainHandler.post {
            destroyInternal()
            if (!isAvailable()) {
                _phase.value = VoiceInputPhase.ERROR
                _errorMessage.value = "Voice recognition unavailable on this tablet — type your question below."
                return@post
            }

            onFinalResultCallback = onFinalTranscript
            _partialText.value = ""
            _errorMessage.value = null
            _phase.value = VoiceInputPhase.LISTENING

            val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
            if (sr == null) {
                _phase.value = VoiceInputPhase.ERROR
                _errorMessage.value = "Couldn't initialize microphone recognizer."
                return@post
            }
            recognizer = sr

            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _phase.value = VoiceInputPhase.LISTENING
                }

                override fun onBeginningOfSpeech() {
                    _phase.value = VoiceInputPhase.LISTENING
                }

                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    _phase.value = VoiceInputPhase.PROCESSING
                }

                override fun onError(error: Int) {
                    // If partial speech was already captured before silence timeout, submit it!
                    val captured = _partialText.value.trim()
                    if (captured.isNotEmpty() &&
                        (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)
                    ) {
                        val cb = onFinalResultCallback
                        onFinalResultCallback = null
                        _phase.value = VoiceInputPhase.IDLE
                        cb?.invoke(captured)
                        return
                    }
                    _phase.value = VoiceInputPhase.ERROR
                    _errorMessage.value = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch any speech — tap Ask to try again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required for voice questions."
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network unavailable — type your question below."
                        else -> "Voice input stopped — tap Ask to try again."
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                        .ifEmpty { _partialText.value.trim() }

                    val cb = onFinalResultCallback
                    onFinalResultCallback = null
                    _phase.value = VoiceInputPhase.IDLE
                    _partialText.value = ""
                    if (text.isNotEmpty()) {
                        cb?.invoke(text)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        _partialText.value = partial
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            runCatching { sr.startListening(intent) }.onFailure {
                _phase.value = VoiceInputPhase.ERROR
                _errorMessage.value = "Couldn't start voice recognition."
            }
        }
    }

    fun finishListeningAndSubmit() {
        mainHandler.post {
            if (_phase.value == VoiceInputPhase.LISTENING) {
                _phase.value = VoiceInputPhase.PROCESSING
                runCatching { recognizer?.stopListening() }
            }
        }
    }

    fun cancel() {
        mainHandler.post {
            onFinalResultCallback = null
            _partialText.value = ""
            _errorMessage.value = null
            _phase.value = VoiceInputPhase.IDLE
            destroyInternal()
        }
    }

    fun shutdown() {
        mainHandler.post {
            onFinalResultCallback = null
            destroyInternal()
        }
    }

    private fun destroyInternal() {
        val sr = recognizer
        recognizer = null
        if (sr != null) {
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
    }
}
