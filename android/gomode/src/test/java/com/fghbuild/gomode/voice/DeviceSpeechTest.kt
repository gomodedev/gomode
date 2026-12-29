// Tests Android recognition partial-result requests, revisions, callback isolation, and the saved local voice.
package com.fghbuild.gomode.voice

import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import com.fghbuild.gomode.R
import com.fghbuild.gomode.english
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowParcelFileDescriptor
import org.robolectric.shadows.ShadowSpeechRecognizer
import org.robolectric.shadows.ShadowTextToSpeech
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class DeviceSpeechTest {
    private fun result(text: String) =
        Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
        }

    @Test
    fun `silent startup retries once and reports a second timeout`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val errors = mutableListOf<String>()
        speech.startListening({}, {}, {}) { errors += it.english() }
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val first = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertTrue(shadowOf(first).isDestroyed)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            val second = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            assertNotSame(first, second)
            shadowOf(first).triggerOnResults(result("Stale"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertEquals(listOf(english(R.string.voice_recognition_start_failed)), errors)
            assertTrue(shadowOf(second).isDestroyed)
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `ready and cancellation prevent startup recovery`() {
        for (cancel in listOf(false, true)) {
            val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
            val errors = mutableListOf<String>()
            speech.startListening({}, {}, {}) { errors += it.english() }
            shadowOf(Looper.getMainLooper()).idle()
            try {
                val recognizer = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
                if (cancel) speech.stopListening() else shadowOf(recognizer).triggerOnReadyForSpeech(Bundle())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
                assertSame(recognizer, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
                assertTrue(errors.isEmpty())
            } finally {
                speech.close()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun `language failures describe recovery and update language readiness`() {
        for ((code, expected) in listOf(
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to SpeechLanguageState.Missing,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to SpeechLanguageState.Unsupported,
        )) {
            val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "fr-CA", "", 1f)
            val errors = mutableListOf<String>()
            try {
                speech.startListening({}, {}, {}) { errors += it.english() }
                shadowOf(Looper.getMainLooper()).idle()
                shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())).triggerOnError(code)
                assertEquals(expected, speech.languageState.value)
                assertTrue(errors.single().contains("fr-CA"))
                assertTrue(errors.single().contains(english(R.string.shell_settings)))
            } finally {
                speech.close()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun `a disconnected recognition service is recreated once without ending the voice session`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val finals = mutableListOf<String>()
        val errors = mutableListOf<String>()
        speech.startListening(finals::add, {}, {}) { errors += it.english() }
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val original = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(original).triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            assertTrue(errors.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            val replacement = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            assertNotSame(original, replacement)
            assertTrue(shadowOf(original).isDestroyed)
            shadowOf(original).triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            shadowOf(replacement).triggerOnResults(result("Recovered input"))
            assertEquals(listOf("Recovered input"), finals)
            assertTrue(errors.isEmpty())
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `a busy recognition service is retried once without ending the voice session`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val finals = mutableListOf<String>()
        val errors = mutableListOf<String>()
        speech.startListening(finals::add, {}, {}) { errors += it.english() }
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val original = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(original).triggerOnError(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(249))
            assertSame(original, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            val replacement = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            assertNotSame(original, replacement)
            shadowOf(replacement).triggerOnResults(result("Retried input"))
            assertEquals(listOf("Retried input"), finals)
            assertTrue(errors.isEmpty())
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `replacing input cancels recovery owned by the previous listener`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val retired = mutableListOf<String>()
        val current = mutableListOf<String>()
        speech.startListening(retired::add, {}, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val original = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(original).triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            speech.startListening(current::add, {}, {}, { error(it) })
            shadowOf(Looper.getMainLooper()).idle()
            val replacement = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertSame(replacement, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(original).triggerOnResults(result("Old input"))
            shadowOf(replacement).triggerOnResults(result("New input"))
            assertTrue(retired.isEmpty())
            assertEquals(listOf("New input"), current)
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `recognition service recovery is bounded and repeated failure is reported`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val errors = mutableListOf<String>()
        speech.startListening({}, {}, {}) { errors += it.english() }
        shadowOf(Looper.getMainLooper()).idle()
        try {
            shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
                .triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            val replacement = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            shadowOf(replacement).triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertSame(replacement, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
            assertEquals(listOf(english(R.string.voice_recognition_disconnected)), errors)
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `mute and close cancel pending recognition service recovery`() {
        for (close in listOf(false, true)) {
            val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
            val errors = mutableListOf<String>()
            speech.startListening({}, {}, {}) { errors += it.english() }
            shadowOf(Looper.getMainLooper()).idle()
            try {
                val original = checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
                shadowOf(original).triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
                if (close) speech.close() else speech.stopListening()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                assertSame(original, ShadowSpeechRecognizer.getLatestSpeechRecognizer())
                assertTrue(errors.isEmpty())
            } finally {
                speech.close()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun `a missed final match submits the last nonempty transcript`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val finals = mutableListOf<String>()
        speech.startListening(finals::add, {}, { error("Recognized speech must not become idle") }, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            recognizer.triggerOnPartialResults(result("Send this to the agent"))
            recognizer.triggerOnPartialResults(result(""))
            recognizer.triggerOnEndOfSpeech()
            recognizer.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
            assertEquals(listOf("Send this to the agent"), finals)
            recognizer.triggerOnResults(result("Late duplicate"))
            assertEquals(1, finals.size)
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `speech end submits recognized text even if no final callback arrives`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val finals = mutableListOf<String>()
        speech.startListening(finals::add, {}, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            recognizer.triggerOnPartialResults(result("Send after I finish"))
            recognizer.triggerOnEndOfSpeech()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(749))
            assertTrue(finals.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            assertEquals(listOf("Send after I finish"), finals)
            recognizer.triggerOnResults(result("Late duplicate"))
            assertEquals(1, finals.size)
            speech.startListening(finals::add, {}, {}, { error(it) })
            shadowOf(Looper.getMainLooper()).idle()
            val restarted = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            recognizer.triggerOnResults(result("Old recognizer callback after restart"))
            assertEquals(1, finals.size)
            restarted.triggerOnPartialResults(result("Do not send canceled speech"))
            restarted.triggerOnEndOfSpeech()
            speech.stopListening()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            assertEquals(1, finals.size)
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `end of speech keeps supplied audio open until the final result`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "", 1f)
        val finals = mutableListOf<String>()
        val partials = mutableListOf<String>()
        speech.startListening(finals::add, partials::add, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        try {
            val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
            val source =
                checkNotNull(
                    recognizer.lastRecognizerIntent.getParcelableExtra(
                        RecognizerIntent.EXTRA_AUDIO_SOURCE,
                        ParcelFileDescriptor::class.java,
                    ),
                )
            recognizer.triggerOnPartialResults(result("Keep this input"))
            recognizer.triggerOnEndOfSpeech()
            // Robolectric's socket descriptors have no backing file for getFd().
            val sourceShadow = Shadow.extract<ShadowParcelFileDescriptor>(source)
            assertFalse(ReflectionHelpers.getField(sourceShadow, "closed"))
            assertTrue(finals.isEmpty())
            recognizer.triggerOnResults(result("Keep this input please"))
            assertEquals(listOf("Keep this input please"), finals)
            assertTrue(ReflectionHelpers.getField(sourceShadow, "closed"))
        } finally {
            speech.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `Android requests live hypotheses and ignores partials after final or cancellation`() {
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "fr-CA", "", 1f)
        val partials = mutableListOf<String>()
        val finals = mutableListOf<String>()
        speech.startListening(finals::add, partials::add, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        val recognizer = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
        assertTrue(recognizer.lastRecognizerIntent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false))
        assertEquals("fr-CA", recognizer.lastRecognizerIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertTrue(recognizer.lastRecognizerIntent.hasExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE))
        assertEquals(
            16_000,
            recognizer.lastRecognizerIntent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 0),
        )
        assertEquals(
            1,
            recognizer.lastRecognizerIntent.getIntExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 0),
        )
        recognizer.triggerOnPartialResults(result("Turn on"))
        recognizer.triggerOnPartialResults(result("Turn off"))
        assertEquals(listOf("Turn on", "Turn off"), partials)
        assertTrue(finals.isEmpty())
        recognizer.triggerOnResults(result("Turn off the light"))
        recognizer.triggerOnResults(result("Duplicate final"))
        recognizer.triggerOnPartialResults(result("Late partial"))
        recognizer.triggerOnError(SpeechRecognizer.ERROR_CLIENT)
        assertEquals(listOf("Turn off the light"), finals)
        assertEquals(2, partials.size)
        speech.startListening(finals::add, partials::add, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        speech.stopListening()
        shadowOf(Looper.getMainLooper()).idle()
        recognizer.triggerOnPartialResults(result("Cancelled partial"))
        assertEquals(2, partials.size)
        assertTrue(recognizer.isDestroyed)
        speech.startListening(finals::add, partials::add, {}, { error(it) })
        shadowOf(Looper.getMainLooper()).idle()
        val replacement = shadowOf(checkNotNull(ShadowSpeechRecognizer.getLatestSpeechRecognizer()))
        assertNotSame(recognizer, replacement)
        recognizer.triggerOnError(SpeechRecognizer.ERROR_SERVER_DISCONNECTED)
        replacement.triggerOnResults(result("New input after switching"))
        assertEquals(listOf("Turn off the light", "New input after switching"), finals)
        speech.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `speech uses the saved local voice`() {
        val voice = Voice("en-us-x-one", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        ShadowTextToSpeech.addVoice(voice)
        ShadowTextToSpeech.addLanguageAvailability(Locale.US)
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "en-us-x-one", 1.5f)
        val errors = mutableListOf<String>()
        speech.speak("Hello", {}) { errors += it.english() }
        val engine = initializeTextToSpeech()
        assertEquals(voice, engine.currentVoice)
        assertEquals("Hello", engine.lastSpokenText)
        assertTrue(errors.isEmpty())
        speech.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a saved local voice that disappeared speaks with the engine default`() {
        ShadowTextToSpeech.addVoice(
            Voice("en-us-x-other", Locale.US, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet()),
        )
        ShadowTextToSpeech.addLanguageAvailability(Locale.US)
        val speech = AndroidDeviceSpeech(RuntimeEnvironment.getApplication(), "en-US", "en-us-x-removed", 1f)
        val errors = mutableListOf<String>()
        speech.speak("Hello", {}) { errors += it.english() }
        val engine = initializeTextToSpeech()
        assertEquals("Hello", engine.lastSpokenText)
        // The language default speaks; no other installed voice substitutes for the saved one.
        assertNotEquals("en-us-x-other", engine.currentVoice?.name)
        assertTrue(errors.isEmpty())
        speech.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun initializeTextToSpeech(): ShadowTextToSpeech {
        shadowOf(Looper.getMainLooper()).idle()
        val engine = shadowOf(checkNotNull(ShadowTextToSpeech.getLastTextToSpeechInstance()))
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        shadowOf(Looper.getMainLooper()).idle()
        return engine
    }
}
