// On-device speech recognition and synthesis for client-owned voice stages.
package com.fghbuild.gomode.voice

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.R
import com.fghbuild.gomode.errors.UserText
import com.fghbuild.gomode.errors.describeDeviceError
import com.fghbuild.gomode.errors.userText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.Locale

private const val TAG = "GoModeDeviceSpeech"

// Give final decoding a short grace period after speech ends, then submit the
// latest hypothesis instead of waiting indefinitely on a provider callback.
private const val FINAL_RESULT_GRACE_MS = 750L
private const val RECOGNITION_RECOVERY_DELAY_MS = 250L
private const val RECOGNITION_START_TIMEOUT_MS = 10_000L

/** DeviceSpeech runs speech recognition and synthesis on the device. */
internal interface DeviceSpeech {
    val microphoneRms: StateFlow<Float>
    val languageState: StateFlow<SpeechLanguageState>

    suspend fun checkLanguage(): SpeechLanguageState

    suspend fun downloadLanguage()

    /** isAvailable reports whether the device has an on-device speech recognizer. */
    fun isAvailable(): Boolean

    /**
     * startListening begins one utterance. onPartial replaces the live hypothesis.
     * onResult reports final text, onIdle reports no text, and onError reports a failure.
     */
    fun startListening(
        onResult: (String) -> Unit,
        onPartial: (String) -> Unit,
        onIdle: () -> Unit,
        onError: (UserText) -> Unit,
    )

    /** stopListening cancels the current utterance without a result. */
    fun stopListening()

    /** speak queues text, invoking onDone on completion or onError on failure. */
    fun speak(
        text: String,
        onDone: () -> Unit,
        onError: (UserText) -> Unit,
    )

    /** stopSpeaking drops queued and in-progress speech without calling onDone. */
    fun stopSpeaking()

    /** close releases platform resources. */
    fun close()
}

/** Reports whether [voice] speaks the language of [languageTag], in any region, as the web's browser voices do. */
internal fun deviceVoiceMatchesLanguage(
    voice: Voice,
    languageTag: String,
): Boolean = voice.locale.language == Locale.forLanguageTag(languageTag).language

/**
 * The installed voices of the default text-to-speech engine, sorted by locale and name; empty
 * when the engine is unavailable. Voices whose data is not installed cannot speak, so they are omitted.
 */
internal suspend fun installedDeviceVoices(context: Context): List<Voice> =
    withContext(Dispatchers.Main) {
        val initialized = CompletableDeferred<Boolean>()
        val engine = TextToSpeech(context) { initialized.complete(it == TextToSpeech.SUCCESS) }
        try {
            if (!initialized.await()) return@withContext emptyList()
            engine.voices
                .orEmpty()
                .filterNot { TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features }
                .sortedWith(compareBy({ it.locale.toLanguageTag() }, { it.name }))
        } finally {
            engine.shutdown()
        }
    }

/**
 * AndroidDeviceSpeech uses the on-device recognizer and text-to-speech engine, speaking with the
 * voice named [voiceName], or the engine's default for [languageTag] when empty, at [speechRate].
 * A saved voice the engine no longer offers for the language, installed, falls back to that
 * default, as the speaking voice picker shows; a listed voice the engine rejects fails speech.
 */
internal class AndroidDeviceSpeech(
    private val context: Context,
    private val languageTag: String,
    private val voiceName: String,
    private val speechRate: Float,
) : DeviceSpeech {
    private val language = AndroidSpeechLanguage(context, languageTag)
    override val languageState = language.state

    override suspend fun checkLanguage() = language.check()

    override suspend fun downloadLanguage() = language.download()

    private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val microphone =
        MicrophoneAudioSource(captureScope, (context.applicationContext as GoModeApplication).voiceAudioInput)
    override val microphoneRms = microphone.rms
    private val main = Handler(Looper.getMainLooper())
    private var listening = false
    private var recognitionGeneration = 0
    private var finalizationTimeout: Runnable? = null
    private var startupTimeout: Runnable? = null
    private var pendingRecovery: Runnable? = null

    // How and when the previous recognition session ended; diagnoses ERROR_RECOGNIZER_BUSY.
    private var lastEnding = "none"
    private var lastEndingAt = 0L
    private var engine: TextToSpeech? = null
    private var engineReady = false
    private var engineFailure: UserText? = null
    private val queuedSpeech = ArrayDeque<QueuedSpeech>()
    private val speechCallbacks = mutableMapOf<String, SpeechCallbacks>()
    private var utteranceCounter = 0

    private val utteranceListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                main.post { completeSpeech(utteranceId, null) }
            }

            @Suppress("OVERRIDE_DEPRECATION") // UtteranceProgressListener requires the pre-API-21 overload.
            override fun onError(utteranceId: String?) {
                main.post { completeSpeech(utteranceId, userText(R.string.voice_synthesis_failed)) }
            }

            override fun onError(
                utteranceId: String?,
                errorCode: Int,
            ) {
                Log.w(TAG, "Text-to-speech error $errorCode on $utteranceId")
                main.post { completeSpeech(utteranceId, userText(R.string.voice_synthesis_failed_code, errorCode)) }
            }
        }

    init {
        main.post {
            engine =
                TextToSpeech(context) { status ->
                    val failure =
                        if (status ==
                            TextToSpeech.SUCCESS
                        ) {
                            configureEngine()
                        } else {
                            userText(R.string.voice_synthesis_unavailable)
                        }
                    if (failure != null) {
                        Log.w(TAG, "Text-to-speech engine failed: $failure")
                        engineFailure = failure
                        failQueuedSpeech(failure)
                        return@TextToSpeech
                    }
                    engineReady = true
                    flushQueuedSpeech()
                }
        }
    }

    /** Applies the language, voice, rate, and audio route to the initialized engine; returns a failure. */
    private fun configureEngine(): UserText? {
        val tts = engine ?: return userText(R.string.voice_synthesis_unavailable)
        val languageStatus = tts.setLanguage(Locale.forLanguageTag(languageTag))
        if (languageStatus == TextToSpeech.LANG_MISSING_DATA || languageStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
            return userText(R.string.voice_synthesis_language_unavailable, languageTag)
        }
        val voice =
            tts.voices.orEmpty().firstOrNull {
                it.name == voiceName &&
                    deviceVoiceMatchesLanguage(it, languageTag) &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features
            }
        if (voice != null && tts.setVoice(voice) != TextToSpeech.SUCCESS) {
            return userText(R.string.voice_synthesis_voice_failed, voice.name)
        }
        tts.setSpeechRate(speechRate)
        tts.setAudioAttributes(
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        tts.setOnUtteranceProgressListener(utteranceListener)
        return null
    }

    override fun isAvailable(): Boolean = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    override fun startListening(
        onResult: (String) -> Unit,
        onPartial: (String) -> Unit,
        onIdle: () -> Unit,
        onError: (UserText) -> Unit,
    ) {
        main.post { startListeningAttempt(onResult, onPartial, onIdle, onError, allowRecovery = true) }
    }

    // Platform and pipe startup failures terminate recognition through onError.
    private fun startListeningAttempt(
        onResult: (String) -> Unit,
        onPartial: (String) -> Unit,
        onIdle: () -> Unit,
        onError: (UserText) -> Unit,
        allowRecovery: Boolean,
    ) {
        cancelListening()
        val generation = ++recognitionGeneration
        val speechRecognizer = language.recognizer()

        fun recover(message: UserText) {
            cancelListening()
            if (!allowRecovery) {
                microphone.stop()
                onError(message)
                return
            }
            val recoveryGeneration = recognitionGeneration
            val recovery =
                Runnable {
                    pendingRecovery = null
                    if (recoveryGeneration == recognitionGeneration) {
                        startListeningAttempt(onResult, onPartial, onIdle, onError, allowRecovery = false)
                    }
                }
            pendingRecovery = recovery
            main.postDelayed(recovery, RECOGNITION_RECOVERY_DELAY_MS)
        }
        speechRecognizer.setRecognitionListener(
            object : RecognitionListener {
                private var lastPartial = ""

                private fun submit(text: String) {
                    if (text.isNotBlank()) onResult(text) else onIdle()
                }

                override fun onReadyForSpeech(params: Bundle?) {
                    if (generation == recognitionGeneration && listening) {
                        cancelStartupTimeout()
                    }
                }

                override fun onBeginningOfSpeech() {
                    if (generation == recognitionGeneration && listening) {
                        cancelStartupTimeout()
                    }
                }

                // Supplied PCM owns metering, including gaps and recognizer restarts.
                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (generation != recognitionGeneration || !listening || finalizationTimeout != null) return
                    cancelStartupTimeout()
                    val timeout =
                        Runnable {
                            if (generation == recognitionGeneration && listening) {
                                cancelListening()
                                submit(lastPartial)
                            }
                        }
                    finalizationTimeout = timeout
                    main.postDelayed(timeout, FINAL_RESULT_GRACE_MS)
                    // End-of-speech already starts provider finalization. Keep
                    // audio alive while it finishes; the timer bounds that wait.
                }

                override fun onError(error: Int) {
                    if (generation != recognitionGeneration || !listening) return
                    language.recognitionFailed(error)
                    if (error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED) {
                        recover(userText(R.string.voice_recognition_disconnected))
                        return
                    }
                    // The service holds one session by default. A canceled session that has
                    // not been released yet, or another app's session, fills it until it ends.
                    // TODO: Find what holds the session. Observed: voice ended with "Speech recognition
                    // error 8" after the owner stayed silent for minutes. Hypothesis, unconfirmed: each
                    // silent period ends with NO_MATCH (7) or SPEECH_TIMEOUT (6), onIdle restarts at once on the
                    // same recognizer (DeviceVoiceSession.handleListeningIdle, VoiceSession.finishListening),
                    // and the on-device provider has not yet released the ended session. Competing
                    // causes: our cancel and destroy just before (FINAL_RESULT_GRACE_MS, recovery), or
                    // another app. On a phone, stay silent with voice on and read the warning below in
                    // `adb logcat -s GoModeDeviceSpeech RecognitionService`. If busy follows an empty
                    // result within milliseconds, delay that restart or use a new recognizer for it, and
                    // drop this retry if it no longer fires.
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        Log.w(
                            TAG,
                            "Recognizer busy ${SystemClock.elapsedRealtime() - lastEndingAt} ms after " +
                                "the previous session ended by $lastEnding; retry allowed: $allowRecovery",
                        )
                        recover(userText(R.string.voice_recognition_busy))
                        return
                    }
                    finishListening("error $error")
                    // A recognizer may report no match after already supplying
                    // useful text. Preserve that utterance instead of erasing it.
                    if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) {
                        submit(lastPartial)
                        return
                    }
                    onError(
                        when (error) {
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                                userText(R.string.voice_speech_language_missing, languageTag)
                            }

                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> {
                                userText(R.string.voice_speech_language_unsupported, languageTag)
                            }

                            else -> {
                                userText(R.string.voice_recognition_failed, error)
                            }
                        },
                    )
                }

                override fun onResults(results: Bundle?) {
                    if (generation != recognitionGeneration || !listening) return
                    finishListening("results")
                    val text =
                        results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                    submit(text.ifBlank { lastPartial })
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (generation != recognitionGeneration || !listening) return
                    cancelStartupTimeout()
                    val text =
                        partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            .orEmpty()
                    if (text.isNotBlank()) {
                        lastPartial = text
                        onPartial(text)
                    }
                }

                override fun onEvent(
                    eventType: Int,
                    params: Bundle?,
                ) = Unit
            },
        )
        listening = true
        try {
            val source =
                microphone.open { message ->
                    if (listening) {
                        cancelListening()
                        microphone.stop()
                        onError(message)
                    }
                }
            val timeout =
                Runnable {
                    if (generation == recognitionGeneration && listening) {
                        Log.w(TAG, "Recognition $generation did not become ready")
                        recover(userText(R.string.voice_recognition_start_failed))
                    }
                }
            startupTimeout = timeout
            main.postDelayed(timeout, RECOGNITION_START_TIMEOUT_MS)
            speechRecognizer.startListening(recognitionIntent(source))
        } catch (e: Exception) {
            cancelListening()
            microphone.stop()
            Log.w(TAG, "Speech recognition could not start", e)
            onError(UserText.Failure(R.string.voice_recognition_start_failed, e.describeDeviceError()))
        }
    }

    override fun stopListening() {
        main.post {
            cancelListening()
            microphone.stop()
        }
    }

    private fun finishListening(ending: String) {
        lastEnding = ending
        lastEndingAt = SystemClock.elapsedRealtime()
        cancelStartupTimeout()
        finalizationTimeout?.let(main::removeCallbacks)
        finalizationTimeout = null
        listening = false
        microphone.finishUtterance()
    }

    private fun cancelStartupTimeout() {
        startupTimeout?.let(main::removeCallbacks)
        startupTimeout = null
    }

    private fun cancelListening() {
        pendingRecovery?.let(main::removeCallbacks)
        pendingRecovery = null
        recognitionGeneration++
        if (!listening) return
        finishListening("cancel")
        language.recognizer().cancel()
        // Retire the listener transport so callbacks from a canceled input
        // cannot be delivered to a replacement recognizer's listener.
        language.resetRecognizer()
    }

    private fun recognitionIntent(source: ParcelFileDescriptor): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16_000)
        }

    override fun speak(
        text: String,
        onDone: () -> Unit,
        onError: (UserText) -> Unit,
    ) {
        if (text.isBlank()) {
            onDone()
            return
        }
        main.post {
            val failure = engineFailure
            if (failure != null) {
                onError(failure)
                return@post
            }
            if (!engineReady) {
                queuedSpeech.addLast(QueuedSpeech(text, onDone, onError))
                return@post
            }
            speakOnMain(text, onDone, onError)
        }
    }

    private fun flushQueuedSpeech() {
        val queued = queuedSpeech.toList()
        queuedSpeech.clear()
        queued.forEach { item -> speakOnMain(item.text, item.onDone, item.onError) }
    }

    private fun failQueuedSpeech(message: UserText) {
        val queued = queuedSpeech.toList()
        queuedSpeech.clear()
        queued.firstOrNull()?.onError?.invoke(message)
    }

    private fun speakOnMain(
        text: String,
        onDone: () -> Unit,
        onError: (UserText) -> Unit,
    ) {
        val speech = engine
        if (speech == null) {
            onError(userText(R.string.voice_synthesis_unavailable))
            return
        }
        utteranceCounter++
        val utteranceID = "go-mode-$utteranceCounter"
        speechCallbacks[utteranceID] = SpeechCallbacks(onDone, onError)
        microphone.assistantSpeaking = true
        if (speech.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceID) == TextToSpeech.ERROR) {
            speechCallbacks.remove(utteranceID)
            microphone.assistantSpeaking = speechCallbacks.isNotEmpty()
            onError(userText(R.string.voice_synthesis_failed))
        }
    }

    private fun completeSpeech(
        utteranceId: String?,
        error: UserText?,
    ) {
        val callbacks = utteranceId?.let { speechCallbacks.remove(it) } ?: return
        microphone.assistantSpeaking = speechCallbacks.isNotEmpty()
        if (error == null) callbacks.onDone() else callbacks.onError(error)
    }

    override fun stopSpeaking() {
        main.post {
            queuedSpeech.clear()
            speechCallbacks.clear()
            microphone.assistantSpeaking = false
            engine?.stop()
        }
    }

    override fun close() {
        main.post {
            cancelListening()
            language.close()
            microphone.stop()
            captureScope.cancel()
            queuedSpeech.clear()
            speechCallbacks.clear()
            microphone.assistantSpeaking = false
            engine?.stop()
            engine?.shutdown()
            engine = null
        }
    }

    private data class QueuedSpeech(
        val text: String,
        val onDone: () -> Unit,
        val onError: (UserText) -> Unit,
    )

    private data class SpeechCallbacks(
        val onDone: () -> Unit,
        val onError: (UserText) -> Unit,
    )
}
