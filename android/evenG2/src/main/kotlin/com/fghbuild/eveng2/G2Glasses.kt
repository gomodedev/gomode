// G2Glasses: one Even G2 session per connect() showing text, or images on custom firmware, until a typed close cause.
//
// Entry point of the SDK. connect() returns the G2Connection of one G2Session that runs in the
// owner's scope: its state is G2State.Connecting, becomes G2State.Ready, naming the firmware the
// session found, each time the glasses acknowledge what they show, and G2State.Closed with the
// session's G2CloseCause when it ends. The SDK never reconnects; the host decides whether and
// when to call connect() again, for example after a retryable cause. A session creates its page
// again each time the glasses close it; see G2Session. Request and page session IDs stay unique
// across the sessions of one G2Glasses, and each page starts with the latest content from show().
// A later connect() stops the previous session, which ends with G2CloseCause.Stopped;
// G2Connection.close() stops that session only, so a host that closes a replaced connection late
// never ends a newer one. A replaced or stopped session stays in `latest` until it has finished, so
// a later connect() joins it and never runs two sessions at once. An exception that escapes a
// session ends it with G2CloseCause.Failed. gestures, events, battery, settings, sensors, and
// microphone report the latest session's only; battery, settings, and sensors are empty again when a session starts or
// ends. The microphone, and the sensors that cost power, run while anything collects them, in
// whichever session runs then.

package com.fghbuild.eveng2

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class G2Glasses(
    private val connector: G2ArmConnector,
    private val scope: CoroutineScope,
    /** The text container each session's page shows. */
    val page: G2TextPage = G2TextPage(),
    /**
     * Where each session reads and decodes the microphone's packets, apart from [scope]: on a Pixel 8 Pro,
     * a main-thread [scope] held packets up to 414 ms in the background, which ran a host's buffer dry.
     */
    private val decoding: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Diagnostics for the host's log: each page's request, acknowledgement, close, and reopen
     * delay, each battery round and reply, and each microphone start, with its first packet, and stop.
     */
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private val desired = MutableStateFlow<G2Content>(G2Content.Text(""))
    private val ids = G2Ids()
    private var latest: G2Connection? = null
    private var generation = 0L

    private val mutableBattery = MutableStateFlow(G2Battery())

    /**
     * The current session's battery readings, which it polls while connected; see G2Session. Each
     * part is null until its first reading, and all are between sessions.
     */
    val battery: StateFlow<G2Battery> = mutableBattery.asStateFlow()

    private val mutableSettings = MutableStateFlow<G2StockSettings?>(null)

    /**
     * The settings the glasses store, as they last reported them to the current session: when it starts,
     * after each [G2Connection.set], and with each battery reading. Null until then and between sessions.
     */
    val settings: StateFlow<G2StockSettings?> = mutableSettings.asStateFlow()

    private val mutableGestures = MutableSharedFlow<G2Gesture>(extraBufferCapacity = GESTURE_BUFFER)

    /**
     * Each click, double click, long press, and scroll of a touchpad or an R1 ring while a page is open, see
     * [G2EvenHub.gesture]; on Faceclaw firmware, each double tap with no page on screen, as a double click
     * with a null source, see [G2Settings.wake]; and each wake word the glasses hear, see [G2EvenAi]. A
     * gesture that nobody collects is lost.
     */
    val gestures: SharedFlow<G2Gesture> = mutableGestures.asSharedFlow()

    private val mutableEvents = MutableSharedFlow<G2InputEvent>(extraBufferCapacity = EVENT_BUFFER)

    /**
     * Each input and system event while a page is open, IMU samples aside, gestures included, for a
     * host that shows the wearer's input; [gestures] alone says which ones are deliberate gestures. An
     * event that nobody collects is lost.
     */
    val events: SharedFlow<G2InputEvent> = mutableEvents.asSharedFlow()

    private val motionReaders = MutableStateFlow(0)
    private val lightReaders = MutableStateFlow(0)
    private val mutableSensors = MutableStateFlow(G2Sensors())

    /**
     * The current session's sensor readings, each null until its first; see [G2Sensors]. Collecting this
     * flow streams the accelerometer while a page is open, and on Faceclaw firmware the light sensor and
     * compass; their readings are null again once the last collector leaves. Whether the glasses are
     * worn and where the head went come without collectors.
     */
    val sensors: Flow<G2Sensors> =
        mutableSensors
            .onSubscription {
                motionReaders.update { it + 1 }
                lightReaders.update { it + 1 }
            }.onCompletion {
                motionReaders.update { it - 1 }
                lightReaders.update { it - 1 }
            }

    /**
     * Whether the glasses are on the head, as [G2Sensors.wearing] reports it; null until known. Collecting
     * this flow runs no sensor, so a host can stop [sensors] and [motion] while nobody wears the glasses.
     */
    val wearing: Flow<Boolean?> = mutableSensors.map { it.wearing }.distinctUntilChanged()

    /**
     * The same readings as [sensors], but collecting this flow runs only the motion sensors: the
     * accelerometer, and on Faceclaw firmware the compass. The light sensor stays off unless [sensors]
     * is collected too, since its polling stops the glasses' auto-brightness; [G2Sensors.light] is then
     * null.
     */
    val motion: Flow<G2Sensors> =
        mutableSensors
            .onSubscription { motionReaders.update { it + 1 } }
            .onCompletion { motionReaders.update { it - 1 } }

    private val listeners = MutableStateFlow(0)
    private val mutableAudio =
        MutableSharedFlow<ShortArray>(extraBufferCapacity = AUDIO_BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * The glasses' microphone as [G2Microphone.SAMPLE_RATE] Hz mono PCM, one array of
     * [G2Microphone.SAMPLES_PER_PACKET] samples per 50 ms packet; collectors share each array and must
     * not change it. The microphone runs while a page is open and anything collects this flow; see
     * [G2Microphone]. A collector that lags more than a second behind loses the oldest packets, and
     * nothing stands in for a lost packet. The flow never completes on its own: audio pauses while no
     * page is open and goes on in the next session.
     */
    val microphone: Flow<ShortArray> =
        mutableAudio
            .onSubscription { listeners.update { it + 1 } }
            .onCompletion { listeners.update { it - 1 } }

    /**
     * Run one session with [pair], replacing any previous one, and return it. A [background] session waits without a deadline for the arms to advertise,
     * through Android's background connection; use it to reconnect a pair that went away. The first
     * connection to a scanned pair is direct; see [G2GattConnector].
     *
     * On [G2Firmware.Faceclaw], a [fadeMs] above 0, at most [MAX_FADE_MS], ramps the panel up to the stored
     * brightness as the session's first content appears, and down to black when the host closes or replaces
     * the session, which then ends that much later. The content then showing fades out, so do not clear it
     * first; a blank display closes at once. Stock firmware has no such ramp.
     */
    fun connect(
        pair: G2Pair,
        background: Boolean = false,
        fadeMs: Int = 0,
    ): G2Connection {
        require(fadeMs in 0..MAX_FADE_MS) { "fadeMs $fadeMs is outside 0..$MAX_FADE_MS" }
        return synchronized(lock) {
            val previous = latest
            val connection = G2Connection(this, ++generation, pair)
            mutableBattery.value = G2Battery()
            mutableSettings.value = null
            mutableSensors.value = G2Sensors()
            connection.session =
                scope.launch(start = CoroutineStart.LAZY) {
                    previous?.session?.cancelAndJoin()
                    runSession(connection, pair, background, fadeMs)
                }
            // A session cancelled before or while it runs ends here.
            connection.session.invokeOnCompletion { connection.publish(G2State.Closed(G2CloseCause.Stopped)) }
            latest = connection
            connection.session.start()
            connection
        }
    }

    /**
     * Show [text], at most [G2Display.MAX_TEXT_BYTES] UTF-8 bytes. It is updated in place while
     * a page is open and used by every page a later session creates. Stock firmware lays it out in
     * the [page]'s text container; [G2Firmware.Faceclaw] draws it on the whole [G2Panel], wrapped
     * as a container of the panel's width would wrap it, and drops the lines below its height.
     */
    fun show(text: String) {
        G2EvenHub.requireText(text)
        desired.value = G2Content.Text(text)
    }

    /**
     * Show [image], centred on the [G2Panel], while a session runs on [G2Firmware.Faceclaw] and in
     * every later session. Stock firmware draws no images, so a session on it shows empty text.
     */
    fun show(image: G2Image) {
        desired.value = G2Content.Image(image)
    }

    // See G2Connection.close. Only the latest session bumps the generation and empties the readings,
    // so closing a replaced one leaves the newer session's alone.
    internal suspend fun close(connection: G2Connection) {
        synchronized(lock) {
            connection.session.cancel()
            if (connection.generation == generation) {
                generation++
                mutableBattery.value = G2Battery()
                mutableSettings.value = null
                mutableSensors.value = G2Sensors()
            }
        }
        connection.session.join()
        connection.publish(G2State.Closed(G2CloseCause.Stopped))
        synchronized(lock) {
            if (latest === connection) latest = null
        }
    }

    // A host connector may throw anything; the session still ends with a cause.
    private suspend fun runSession(
        connection: G2Connection,
        pair: G2Pair,
        background: Boolean,
        fadeMs: Int,
    ) {
        val current = connection.generation
        val session =
            G2Session(
                pair,
                connector,
                background,
                fadeMs,
                page,
                ids,
                desired,
                listeners,
                motionReaders,
                lightReaders,
                connection.sounds,
                connection.writes,
                onReady = { firmware, shown -> connection.publish(G2State.Ready(pair, firmware, shown)) },
                onGesture = { gesture(current, it) },
                onEvent = { event(current, it) },
                onBattery = { battery(current, it) },
                onSettings = { settings(current, it) },
                onSensors = { sensors(current, it) },
                onAudio = { audio(current, it) },
                decoding = decoding,
                log = log,
            )
        val cause =
            try {
                session.run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                G2CloseCause.Failed(e)
            }
        synchronized(lock) {
            if (current == generation) {
                mutableBattery.value = G2Battery()
                mutableSettings.value = null
                mutableSensors.value = G2Sensors()
            }
        }
        connection.publish(G2State.Closed(cause))
    }

    private fun battery(
        current: Long,
        battery: G2Battery,
    ) {
        synchronized(lock) {
            if (current == generation) mutableBattery.value = battery
        }
    }

    private fun settings(
        current: Long,
        settings: G2StockSettings,
    ) {
        synchronized(lock) {
            if (current == generation) mutableSettings.value = settings
        }
    }

    private fun sensors(
        current: Long,
        sensors: G2Sensors,
    ) {
        synchronized(lock) {
            if (current == generation) mutableSensors.value = sensors
        }
    }

    private fun gesture(
        current: Long,
        gesture: G2Gesture,
    ) {
        synchronized(lock) {
            if (current == generation) mutableGestures.tryEmit(gesture)
        }
    }

    private fun event(
        current: Long,
        event: G2InputEvent,
    ) {
        synchronized(lock) {
            if (current == generation) mutableEvents.tryEmit(event)
        }
    }

    private fun audio(
        current: Long,
        pcm: ShortArray,
    ) {
        synchronized(lock) {
            if (current == generation) mutableAudio.tryEmit(pcm)
        }
    }

    companion object {
        /** The most tones one sound holds. */
        const val MAX_TONES = G2Buzzer.MAX_TONES

        /** The longest brightness ramp, in milliseconds. */
        const val MAX_FADE_MS = G2Fade.MAX_MS

        // Gestures a slow collector may lag behind; a person gestures far slower than one is handled.
        private const val GESTURE_BUFFER = 8

        // One gesture sends up to four events, such as a release, a double click, and two scrolls.
        private const val EVENT_BUFFER = 16

        // One second of microphone packets.
        private const val AUDIO_BUFFER = 20
    }
}
