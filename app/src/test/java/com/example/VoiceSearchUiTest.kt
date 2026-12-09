package com.example

import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.search.AndroidSpeechRecognitionEngine
import com.example.search.VoiceEngineCallbacks
import com.example.search.VoiceLanguageMode
import com.example.search.VoiceRecognitionEngine
import com.example.search.VoiceSearchController
import com.example.search.VoiceSessionPhase
import com.example.ui.components.FloatingVoiceSearchButton
import com.example.ui.components.VoiceAlternateTranscriptStrip
import com.example.ui.components.VoiceSearchLiveSheet
import com.example.ui.theme.AiGalleryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceSearchUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeVoiceEngine(
        var available: Boolean = true,
        var onDevice: Boolean = true
    ) : VoiceRecognitionEngine {
        var lastCallbacks: VoiceEngineCallbacks? = null
        var startedModes = mutableListOf<VoiceLanguageMode>()
        var preferOfflineFlags = mutableListOf<Boolean>()
        var stopCount = 0
        var cancelCount = 0
        var destroyCount = 0

        override fun isAvailable(): Boolean = available
        override fun isOnDeviceAvailable(): Boolean = onDevice

        override fun startListening(
            languageMode: VoiceLanguageMode,
            preferOffline: Boolean,
            callbacks: VoiceEngineCallbacks
        ) {
            lastCallbacks = callbacks
            startedModes.add(languageMode)
            preferOfflineFlags.add(preferOffline)
        }

        override fun stopListening() {
            stopCount++
        }

        override fun cancel() {
            cancelCount++
        }

        override fun destroy() {
            destroyCount++
        }
    }

    @Test
    fun controller_streamsHinglishPartialsCommitsFinalAndPreservesAlternates() {
        val engine = FakeVoiceEngine()
        val partials = mutableListOf<String>()
        val committed = mutableListOf<String>()
        val controller = VoiceSearchController(
            engine = engine,
            onPartialQuery = { partials.add(it) },
            onCommitQuery = { committed.add(it) }
        )

        controller.openAndStartListening()
        assertTrue(controller.state.value.isOverlayVisible)
        assertEquals(VoiceLanguageMode.HINGLISH, engine.startedModes.last())

        engine.lastCallbacks?.onReadyForSpeech(isOffline = true)
        assertEquals(VoiceSessionPhase.LISTENING, controller.state.value.phase)
        assertTrue(controller.state.value.isOfflineEngine)

        engine.lastCallbacks?.onRmsChanged(7.5f)
        assertTrue("Expected positive normalized RMS amplitude", controller.state.value.rmsLevel > 0.3f)

        engine.lastCallbacks?.onPartialResults("wo thand")
        assertEquals("wo thand", controller.state.value.partialTranscript)
        assertEquals(listOf("wo thand"), partials)

        engine.lastCallbacks?.onPartialResults("wo thand mai chicken")
        assertEquals("wo thand mai chicken", controller.state.value.partialTranscript)

        engine.lastCallbacks?.onFinalResults(
            listOf("wo thand mai chicken.", "woh thand mein chicken", "wo thand me chicken")
        )
        assertFalse(controller.state.value.isOverlayVisible)
        assertEquals(listOf("wo thand mai chicken"), committed)
        assertEquals(listOf("woh thand mein chicken", "wo thand me chicken"), controller.state.value.alternateTranscripts)
    }

    @Test
    fun controller_recoversPartialOnTimeoutAndFallsBackWhenOfflinePackMissing() {
        val engine = FakeVoiceEngine()
        val committed = mutableListOf<String>()
        val controller = VoiceSearchController(
            engine = engine,
            onCommitQuery = { committed.add(it) }
        )

        // 1. Offline pack missing -> automatically retries once with preferOffline = false
        controller.openAndStartListening(VoiceLanguageMode.HINDI)
        assertEquals(listOf(true), engine.preferOfflineFlags)
        engine.lastCallbacks?.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, allowFallbackRetry = true)
        assertEquals(listOf(true, false), engine.preferOfflineFlags)
        assertEquals(VoiceSessionPhase.PREPARING, controller.state.value.phase)

        // 2. Partial speech already captured before timeout -> commits partial cleanly instead of losing query
        engine.lastCallbacks?.onReadyForSpeech(isOffline = false)
        engine.lastCallbacks?.onPartialResults("bharat ka saadi wala photo")
        engine.lastCallbacks?.onError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, allowFallbackRetry = false)
        assertEquals(listOf("bharat ka saadi wala photo"), committed)
        assertFalse(controller.state.value.isOverlayVisible)
    }

    @Test
    fun recognizerIntent_configuresPartialResultsAndMultilingualLocales() {
        val hinglishIntent = AndroidSpeechRecognitionEngine.buildRecognizerIntent(
            languageMode = VoiceLanguageMode.HINGLISH,
            preferOffline = true
        )
        assertTrue(hinglishIntent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        assertEquals("en-IN", hinglishIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        val extraLangs = hinglishIntent.getStringArrayExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES")
        assertTrue(extraLangs?.contains("hi-IN") == true)

        val hindiIntent = AndroidSpeechRecognitionEngine.buildRecognizerIntent(
            languageMode = VoiceLanguageMode.HINDI,
            preferOffline = true
        )
        assertEquals("hi-IN", hindiIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
    }

    @Test
    fun floatingButtonAndLiveOverlay_displaysImmediateSpeechToTextFeedbackAndCommitsQuery() {
        val engine = FakeVoiceEngine()
        val committed = mutableListOf<String>()
        val controller = VoiceSearchController(
            engine = engine,
            onCommitQuery = { committed.add(it) }
        )

        composeRule.setContent {
            AiGalleryTheme {
                val state by controller.state.collectAsState()
                Box(modifier = Modifier.fillMaxSize()) {
                    if (!state.isOverlayVisible) {
                        FloatingVoiceSearchButton(
                            isListening = state.isListeningOrPreparing,
                            expanded = true,
                            reducedMotion = true,
                            onClick = { controller.openAndStartListening() },
                            modifier = Modifier.align(Alignment.BottomEnd)
                        )
                    }
                    VoiceSearchLiveSheet(
                        state = state,
                        reducedMotion = true,
                        onSelectLanguage = { controller.selectLanguageMode(it) },
                        onMicPrimaryAction = {
                            if (state.isListeningOrPreparing) {
                                controller.stopAndCommitIfPossible()
                            } else {
                                controller.openAndStartListening()
                            }
                        },
                        onCommitQuery = { controller.commitManualOrAlternateQuery(it) },
                        onRequestMicPermission = {},
                        onOpenAppSettings = {},
                        onDismiss = { controller.dismiss() }
                    )
                }
            }
        }

        // Prominent floating voice button is visible initially
        composeRule.onNodeWithTag("floating_voice_search_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        // Live speech-to-text overlay opens immediately with Hinglish default hint & language chips
        composeRule.onNodeWithTag("voice_search_live_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_lang_hinglish").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_lang_hindi").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_lang_english").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_waveform").assertIsDisplayed()

        // Switch language to Hindi and verify locale switches cleanly
        composeRule.onNodeWithTag("voice_lang_hindi").performClick()
        composeRule.waitForIdle()
        assertEquals(VoiceLanguageMode.HINDI, engine.startedModes.last())

        // Switch back to Hinglish and stream partial speech-to-text feedback live
        composeRule.onNodeWithTag("voice_lang_hinglish").performClick()
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            engine.lastCallbacks?.onReadyForSpeech(isOffline = true)
            engine.lastCallbacks?.onRmsChanged(8f)
            engine.lastCallbacks?.onPartialResults("wo thand")
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("voice_live_transcript")
            .assertIsDisplayed()
            .assertTextContains("wo thand", substring = true)

        composeRule.runOnUiThread {
            engine.lastCallbacks?.onPartialResults("wo thand mai chicken")
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("voice_live_transcript")
            .assertTextContains("wo thand mai chicken", substring = true)

        // Tap primary mic/search action button to commit the live partial transcript immediately
        composeRule.onNodeWithTag("voice_mic_action_button").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("wo thand mai chicken"), committed)
        composeRule.onNodeWithTag("floating_voice_search_button").assertIsDisplayed()
    }

    @Test
    fun unavailableAndAlternateStrip_supportOneTapHinglishSelection() {
        val engine = FakeVoiceEngine(available = false, onDevice = false)
        val committed = mutableListOf<String>()
        val controller = VoiceSearchController(
            engine = engine,
            onCommitQuery = { committed.add(it) }
        )
        var pickedAlternate = ""

        composeRule.setContent {
            AiGalleryTheme {
                val state by controller.state.collectAsState()
                Box(modifier = Modifier.fillMaxSize()) {
                    VoiceAlternateTranscriptStrip(
                        alternates = listOf("woh thand mein chicken"),
                        onSelectAlternate = { pickedAlternate = it },
                        onDismiss = {},
                        modifier = Modifier.align(Alignment.TopCenter)
                    )
                    VoiceSearchLiveSheet(
                        state = state,
                        reducedMotion = true,
                        onSelectLanguage = {},
                        onMicPrimaryAction = {},
                        onCommitQuery = { controller.commitManualOrAlternateQuery(it) },
                        onRequestMicPermission = {},
                        onOpenAppSettings = {},
                        onDismiss = { controller.dismiss() }
                    )
                }
            }
        }

        // Alternate strip lets user tap alternate Hinglish spelling
        composeRule.onNodeWithTag("voice_alt_chip_0").assertIsDisplayed().performClick()
        assertEquals("woh thand mein chicken", pickedAlternate)

        // When speech recognizer is unavailable, tapping quick Hinglish chip runs the query
        composeRule.runOnUiThread { controller.openAndStartListening() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("voice_sample_chip_0").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("wo thand mai chicken"), committed)
    }
}
