package com.example.search

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

/**
 * Supported speech-to-text language profiles tuned for Indian multilingual gallery queries.
 */
enum class VoiceLanguageMode(
    val chipLabel: String,
    val localeTag: String,
    val additionalLocales: List<String>,
    val hintExample: String
) {
    HINGLISH(
        chipLabel = "Hinglish",
        localeTag = "en-IN",
        additionalLocales = listOf("en-IN", "hi-IN"),
        hintExample = "Try saying “wo thand mai chicken” or “bharat ka saadi wala photo”"
    ),
    HINDI(
        chipLabel = "हिन्दी",
        localeTag = "hi-IN",
        additionalLocales = listOf("hi-IN", "en-IN"),
        hintExample = "बोलिए “वो ठंड में चिकन” या “भारत की शादी वाला फोटो”"
    ),
    ENGLISH(
        chipLabel = "English",
        localeTag = "en-US",
        additionalLocales = listOf("en-US", "en-IN"),
        hintExample = "Try saying “Mom at the beach in 2024” or “MH 12 DE 1433”"
    )
}

enum class VoiceSessionPhase {
    IDLE,
    PREPARING,
    LISTENING,
    PROCESSING,
    ERROR,
    UNAVAILABLE
}

data class VoiceSearchState(
    val isOverlayVisible: Boolean = false,
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val languageMode: VoiceLanguageMode = VoiceLanguageMode.HINGLISH,
    val partialTranscript: String = "",
    val finalTranscript: String = "",
    val alternateTranscripts: List<String> = emptyList(),
    val rmsLevel: Float = 0f,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val isOfflineEngine: Boolean = false,
    val isPermissionDenied: Boolean = false
) {
    val liveDisplayText: String
        get() = partialTranscript.ifBlank { finalTranscript }

    val isListeningOrPreparing: Boolean
        get() = phase == VoiceSessionPhase.PREPARING || phase == VoiceSessionPhase.LISTENING
}

/**
 * Callbacks emitted by the underlying speech recognition engine on the main thread.
 */
interface VoiceEngineCallbacks {
    fun onReadyForSpeech(isOffline: Boolean)
    fun onBeginningOfSpeech()
    fun onRmsChanged(rmsdB: Float)
    fun onPartialResults(partialText: String)
    fun onEndOfSpeech()
    fun onFinalResults(results: List<String>)
    fun onError(errorCode: Int, allowFallbackRetry: Boolean)
}

/**
 * Abstraction over Android [SpeechRecognizer] so production uses real on-device / system
 * recognition while unit & Robolectric UI tests can drive deterministic streaming speech events.
 */
interface VoiceRecognitionEngine {
    fun isAvailable(): Boolean
    fun isOnDeviceAvailable(): Boolean
    fun startListening(languageMode: VoiceLanguageMode, preferOffline: Boolean, callbacks: VoiceEngineCallbacks)
    fun stopListening()
    fun cancel()
    fun destroy()
}

/**
 * Real Android [SpeechRecognizer] engine configured for immediate partial transcripts (`EXTRA_PARTIAL_RESULTS`)
 * and multilingual Hinglish (`en-IN` + `hi-IN`), Hindi (`hi-IN`), and English (`en-US`) recognition.
 */
class AndroidSpeechRecognitionEngine(private val appContext: Context) : VoiceRecognitionEngine {

    private var recognizer: SpeechRecognizer? = null
    private var usingOnDevice: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun isOnDeviceAvailable(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) }.getOrDefault(false)
    }

    override fun isAvailable(): Boolean {
        return isOnDeviceAvailable() ||
            runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)
    }

    override fun startListening(
        languageMode: VoiceLanguageMode,
        preferOffline: Boolean,
        callbacks: VoiceEngineCallbacks
    ) {
        runOnMain {
            destroyInternal()
            val canUseOnDevice = preferOffline && isOnDeviceAvailable()
            val created: SpeechRecognizer? = if (canUseOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    usingOnDevice = true
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                }.getOrNull()
            } else null

            val activeRecognizer = created ?: run {
                usingOnDevice = false
                if (runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)) {
                    runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
                } else {
                    null
                }
            }

            if (activeRecognizer == null) {
                callbacks.onError(SpeechRecognizer.ERROR_CLIENT, allowFallbackRetry = false)
                return@runOnMain
            }

            recognizer = activeRecognizer
            activeRecognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    callbacks.onReadyForSpeech(usingOnDevice)
                }

                override fun onBeginningOfSpeech() {
                    callbacks.onBeginningOfSpeech()
                }

                override fun onRmsChanged(rmsdB: Float) {
                    callbacks.onRmsChanged(rmsdB)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    callbacks.onEndOfSpeech()
                }

                override fun onError(error: Int) {
                    val canFallback = usingOnDevice && (
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                        )
                    callbacks.onError(error, allowFallbackRetry = canFallback)
                }

                override fun onResults(results: Bundle?) {
                    val list = results
                        ?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                        ?.map { it.trim() }
                        ?.filter { it.isNotBlank() }
                        .orEmpty()
                    callbacks.onFinalResults(list)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(RecognizerIntent.EXTRA_RESULTS)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        callbacks.onPartialResults(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = buildRecognizerIntent(languageMode, usingOnDevice)
            runCatching {
                activeRecognizer.startListening(intent)
            }.onFailure {
                callbacks.onError(SpeechRecognizer.ERROR_CLIENT, allowFallbackRetry = usingOnDevice)
            }
        }
    }

    override fun stopListening() {
        runOnMain {
            runCatching { recognizer?.stopListening() }
        }
    }

    override fun cancel() {
        runOnMain {
            runCatching { recognizer?.cancel() }
        }
    }

    override fun destroy() {
        runOnMain { destroyInternal() }
    }

    private fun destroyInternal() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val EXTRA_ADDITIONAL_LANGUAGES = "android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES"

        fun buildRecognizerIntent(languageMode: VoiceLanguageMode, preferOffline: Boolean): Intent {
            return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageMode.localeTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageMode.localeTag)
                putExtra(EXTRA_ADDITIONAL_LANGUAGES, languageMode.additionalLocales.toTypedArray())
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            }
        }
    }
}

/**
 * Stateful controller coordinating floating voice search sessions, immediate partial transcript
 * streaming, Hinglish/Hindi/English language switching, safe error recovery, and auto-submission.
 */
class VoiceSearchController(
    private val engine: VoiceRecognitionEngine,
    private val onPartialQuery: (String) -> Unit = {},
    private val onCommitQuery: (String) -> Unit
) {
    private val _state = MutableStateFlow(
        VoiceSearchState(isOfflineEngine = engine.isOnDeviceAvailable())
    )
    val state: StateFlow<VoiceSearchState> = _state.asStateFlow()

    private var retriedBusyOnce = false
    private var retriedFallbackOnce = false
    private var sessionGeneration: Long = 0L

    fun openAndStartListening(languageMode: VoiceLanguageMode = _state.value.languageMode) {
        retriedBusyOnce = false
        retriedFallbackOnce = false
        if (!engine.isAvailable()) {
            _state.update {
                it.copy(
                    isOverlayVisible = true,
                    phase = VoiceSessionPhase.UNAVAILABLE,
                    languageMode = languageMode,
                    partialTranscript = "",
                    finalTranscript = "",
                    alternateTranscripts = emptyList(),
                    rmsLevel = 0f,
                    statusMessage = "Voice recognition unavailable on this device",
                    errorMessage = "No Android speech service was found. Tap an example below or type in Search.",
                    isPermissionDenied = false
                )
            }
            return
        }
        startSessionInternal(languageMode = languageMode, preferOffline = true)
    }

    fun onPermissionDenied() {
        sessionGeneration++
        engine.cancel()
        _state.update {
            it.copy(
                isOverlayVisible = true,
                phase = VoiceSessionPhase.ERROR,
                rmsLevel = 0f,
                statusMessage = "Microphone permission needed",
                errorMessage = "Allow microphone access so you can search memories by speaking.",
                isPermissionDenied = true
            )
        }
    }

    fun selectLanguageMode(mode: VoiceLanguageMode) {
        val current = _state.value
        if (current.languageMode == mode && current.isListeningOrPreparing) return
        _state.update { it.copy(languageMode = mode, errorMessage = null) }
        if (current.isOverlayVisible && current.phase != VoiceSessionPhase.UNAVAILABLE && !current.isPermissionDenied) {
            retriedBusyOnce = false
            retriedFallbackOnce = false
            startSessionInternal(languageMode = mode, preferOffline = true)
        }
    }

    fun stopAndCommitIfPossible() {
        val current = _state.value
        val captured = normalizeSpokenQuery(current.partialTranscript.ifBlank { current.finalTranscript })
        engine.stopListening()
        if (captured.isNotBlank()) {
            commitSpokenQuery(captured, current.alternateTranscripts)
        } else {
            _state.update {
                it.copy(
                    phase = VoiceSessionPhase.PROCESSING,
                    rmsLevel = 0f,
                    statusMessage = "Finishing up…"
                )
            }
        }
    }

    fun commitManualOrAlternateQuery(query: String) {
        val normalized = normalizeSpokenQuery(query)
        if (normalized.isBlank()) return
        sessionGeneration++
        engine.cancel()
        commitSpokenQuery(normalized, emptyList())
    }

    fun dismiss() {
        sessionGeneration++
        engine.cancel()
        _state.update {
            it.copy(
                isOverlayVisible = false,
                phase = VoiceSessionPhase.IDLE,
                rmsLevel = 0f,
                errorMessage = null
            )
        }
    }

    fun destroy() {
        sessionGeneration++
        engine.destroy()
    }

    private fun startSessionInternal(languageMode: VoiceLanguageMode, preferOffline: Boolean) {
        val gen = ++sessionGeneration
        _state.update {
            it.copy(
                isOverlayVisible = true,
                phase = VoiceSessionPhase.PREPARING,
                languageMode = languageMode,
                partialTranscript = "",
                finalTranscript = "",
                alternateTranscripts = emptyList(),
                rmsLevel = 0f,
                statusMessage = "Starting microphone…",
                errorMessage = null,
                isPermissionDenied = false
            )
        }

        val callbacks = object : VoiceEngineCallbacks {
            override fun onReadyForSpeech(isOffline: Boolean) {
                if (gen != sessionGeneration) return
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        isOfflineEngine = isOffline,
                        statusMessage = if (isOffline) "Listening offline…" else "Listening… speak naturally",
                        errorMessage = null
                    )
                }
            }

            override fun onBeginningOfSpeech() {
                if (gen != sessionGeneration) return
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        statusMessage = "Hearing your voice…"
                    )
                }
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (gen != sessionGeneration) return
                // Android SpeechRecognizer typically reports rmsdB in roughly [-2f, 10f]
                val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                _state.update { current ->
                    if (current.phase == VoiceSessionPhase.LISTENING) {
                        val smoothed = (current.rmsLevel * 0.35f + normalized * 0.65f).coerceIn(0f, 1f)
                        current.copy(rmsLevel = smoothed)
                    } else current
                }
            }

            override fun onPartialResults(partialText: String) {
                if (gen != sessionGeneration) return
                val cleaned = normalizeSpokenQuery(partialText)
                if (cleaned.isBlank()) return
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.LISTENING,
                        partialTranscript = cleaned,
                        statusMessage = "Listening…"
                    )
                }
                onPartialQuery(cleaned)
            }

            override fun onEndOfSpeech() {
                if (gen != sessionGeneration) return
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.PROCESSING,
                        rmsLevel = 0f,
                        statusMessage = "Searching your memories…"
                    )
                }
            }

            override fun onFinalResults(results: List<String>) {
                if (gen != sessionGeneration) return
                val cleanedList = results
                    .map { normalizeSpokenQuery(it) }
                    .filter { it.isNotBlank() }
                    .distinct()
                val best = cleanedList.firstOrNull()
                    ?: normalizeSpokenQuery(_state.value.partialTranscript)
                if (best.isBlank()) {
                    _state.update {
                        it.copy(
                            phase = VoiceSessionPhase.ERROR,
                            rmsLevel = 0f,
                            statusMessage = "Didn't catch that",
                            errorMessage = "No words were detected. Tap the microphone to try again."
                        )
                    }
                    return
                }
                commitSpokenQuery(best, cleanedList.drop(1).take(3))
            }

            override fun onError(errorCode: Int, allowFallbackRetry: Boolean) {
                if (gen != sessionGeneration) return
                // If user already spoke partial text and speech timed out, use what we already heard!
                val alreadyHeard = normalizeSpokenQuery(_state.value.partialTranscript)
                if (alreadyHeard.isNotBlank() &&
                    (errorCode == SpeechRecognizer.ERROR_NO_MATCH || errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                ) {
                    commitSpokenQuery(alreadyHeard, emptyList())
                    return
                }

                // Automatic fallback from on-device to standard system recognizer if offline language pack missing
                if (allowFallbackRetry && !retriedFallbackOnce) {
                    retriedFallbackOnce = true
                    startSessionInternal(languageMode = _state.value.languageMode, preferOffline = false)
                    return
                }

                // Single safe retry if recognizer was briefly busy from a rapid tap
                if (errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && !retriedBusyOnce) {
                    retriedBusyOnce = true
                    engine.cancel()
                    startSessionInternal(languageMode = _state.value.languageMode, preferOffline = preferOffline)
                    return
                }

                val isPermError = errorCode == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                val (status, message) = mapErrorMessage(errorCode)
                _state.update {
                    it.copy(
                        phase = VoiceSessionPhase.ERROR,
                        rmsLevel = 0f,
                        statusMessage = status,
                        errorMessage = message,
                        isPermissionDenied = isPermError
                    )
                }
            }
        }

        engine.startListening(languageMode, preferOffline, callbacks)
    }

    private fun commitSpokenQuery(query: String, alternates: List<String>) {
        sessionGeneration++
        _state.update {
            it.copy(
                isOverlayVisible = false,
                phase = VoiceSessionPhase.IDLE,
                partialTranscript = query,
                finalTranscript = query,
                alternateTranscripts = alternates,
                rmsLevel = 0f,
                statusMessage = "Heard: $query",
                errorMessage = null
            )
        }
        onCommitQuery(query)
    }

    companion object {
        fun normalizeSpokenQuery(raw: String): String {
            return raw
                .replace(Regex("""\s+"""), " ")
                .trim()
                .trimEnd('.', '?', '!', '।')
                .trim()
        }

        fun mapErrorMessage(errorCode: Int): Pair<String, String> = when (errorCode) {
            SpeechRecognizer.ERROR_NO_MATCH ->
                "Didn't catch that" to "Speak a little closer or switch between Hinglish, Hindi, and English."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "No speech heard" to "Tap the mic and try saying “wo thand mai chicken”."
            SpeechRecognizer.ERROR_AUDIO ->
                "Microphone busy" to "Could not capture audio. Make sure no other app is using the mic."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "Microphone permission needed" to "Grant microphone access to search your memories by voice."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Connection needed for speech" to "Offline voice pack isn't ready for this language. Check Wi-Fi or install an offline pack."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "Language pack missing" to "Try switching to Hinglish or English, or install Hindi speech in Android Settings."
            else ->
                "Voice search paused" to "Tap the microphone to try speaking again, or pick a quick query below."
        }
    }
}
