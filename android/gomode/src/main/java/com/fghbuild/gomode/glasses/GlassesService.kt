// Foreground service that holds the process while a glasses link runs; its notification offers Talk and Disconnect.
package com.fghbuild.gomode.glasses

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.annotation.StringRes
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Holds the process for [owner]'s link until cancelled. A link runs while [GlassesState.link] is not
 * [GlassesLink.Disconnected]: connecting, connected, or reconnecting. During that time [GlassesService]
 * runs as a `connectedDevice` foreground service, so Android does not cache, freeze, or kill the
 * process, and an Even G2 heartbeat and pending background GATT connections keep running. The
 * service stops when the link ends: a disconnect, forget, a permanent failure, or a replacement
 * connection that ends without a link. [GlassesOwner] keeps the only reconnection policy; the
 * service only holds the process.
 *
 * Android refuses to start a foreground service while the app is in the background, except for a
 * companion app that declares REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND
 * ([restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)):
 * Go Mode declares it and uses [GlassesCompanion], so a link that [GlassesCompanionService] starts
 * after the process died holds the service too. Whether the exemption also needs an association is
 * undocumented. Otherwise a link starts from a connect or
 * auto-connect while the app is visible, and the service stays through reconnection. When Android
 * refuses the start, the link runs without the service and Android may cache the process. Each start
 * logs whether Android allowed it. Main thread only.
 */
internal suspend fun holdProcessWhileLinked(
    context: Context,
    owner: GlassesOwner,
) {
    try {
        owner.state
            .map { it.link != GlassesLink.Disconnected }
            .distinctUntilChanged()
            .collect { runs ->
                if (runs) GlassesService.hold(context, owner) else GlassesService.release(context, owner)
            }
    } finally {
        GlassesService.release(context, owner)
    }
}

/**
 * The foreground service that [holdProcessWhileLinked] runs. Its ongoing, low-importance notification
 * shows the saved glasses, the link state, and their batteries, and follows them while the link
 * runs. Tapping it opens Go Mode; its Disconnect action calls [GlassesOwner.disconnect], which
 * ends the link and so the service. Without the notification permission, the service still runs.
 *
 * Its Talk action starts voice on the active service, as the glasses' voice gesture does in a visible
 * Go Mode. It shows while [GlassesOwner.talkAvailable] holds, so not while voice starts or runs: the
 * voice call notification then offers hang-up. Android lets a microphone foreground service start
 * only from a visible Activity or a notification interaction, never from a glasses gesture while
 * Go Mode is in the background, so the gesture's notice points at Talk; see [backgroundVoiceNotice].
 * Talk opens [MainActivity],
 * which starts voice through the shell's own path once it can: the shell shows the call and its
 * errors, and hosted content stays behind a secure keyguard, which Android asks to unlock first.
 * [MainActivity] is exported, so Talk carries a nonce that only this process knows; [isTalkRequest]
 * accepts no other intent, and arbitrary intents cannot start microphone capture.
 */
class GlassesService : Service() {
    private val scope = MainScope()
    private var following: Job? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val request = requireNotNull(intent)
        val owner = holder
        if (request.action == ACTION_DISCONNECT) {
            // The link's end releases the service; without a link, nothing else stops it.
            if (owner == null) stopSelf(startId) else owner.disconnect()
            return START_NOT_STICKY
        }
        // Android requires promotion even when the link ended before this start arrived.
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(
                LinkNotice(
                    owner?.state?.value ?: GlassesState(link = GlassesLink.Connecting),
                    owner?.talkAvailable?.value == true,
                ),
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        // A link can queue several starts. Only the newest delivery releases a deferred stop.
        if (request.getStringExtra(EXTRA_START) == pendingStart) pendingStart = null
        if (owner == null) {
            stopSelf(startId)
        } else {
            follow(owner)
        }
        // A restart cannot start a foreground service from the background, and the link lives in
        // the process that ended.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // Keeps the notification on the owner's link until it ends; the service's end then removes it.
    // Android removes the notification when [release] stops the service, before [onDestroy] cancels
    // this; a post in between would leave a plain notification of an ended link, so the following
    // stops at the release.
    private fun follow(owner: GlassesOwner) {
        following?.cancel()
        val notifications = getSystemService(NotificationManager::class.java)
        following =
            scope.launch {
                combine(owner.state, owner.talkAvailable) { state, talk -> state to talk }
                    .takeWhile { holder === owner }
                    .filter { (state, _) -> state.link != GlassesLink.Disconnected }
                    .map { (state, talk) -> LinkNotice(state, talk) }
                    .distinctUntilChanged()
                    .collect { notifications.notify(NOTIFICATION_ID, buildNotification(it)) }
            }
    }

    private fun ensureChannel() {
        val notifications = getSystemService(NotificationManager::class.java)
        if (notifications.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.glasses_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        channel.setShowBadge(false)
        notifications.createNotificationChannel(channel)
    }

    private fun buildNotification(notice: LinkNotice): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val disconnect =
            PendingIntent.getService(
                this,
                0,
                Intent(this, GlassesService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val builder =
            Notification
                .Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(notice.title)
                .setContentText(notice.text)
                // Expanded, the shade wraps the recovery step instead of cutting it.
                .setStyle(Notification.BigTextStyle().bigText(notice.text))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
        if (notice.talk) {
            // The action differs from the content intent's, so Android keeps a separate PendingIntent. Android
            // can keep that PendingIntent past the process that made it, with the old process's nonce, so this
            // process replaces its extras.
            val talk =
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java)
                        .setAction(ACTION_TALK)
                        .putExtra(EXTRA_TALK, talkNonce)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            builder.addAction(Notification.Action.Builder(null, getString(R.string.glasses_talk), talk).build())
        }
        return builder
            .addAction(
                Notification.Action
                    .Builder(null, getString(R.string.glasses_disconnect), disconnect)
                    .build(),
            ).build()
    }

    internal companion object {
        // Hold changes and service callbacks are serialized on the main thread.
        private var holder: GlassesOwner? = null
        private var pendingStart: String? = null
        private const val EXTRA_START = "glasses_start"
        private const val CHANNEL_ID = "gomode_glasses_link"
        internal const val NOTIFICATION_ID = 22

        // Started with this action, the service disconnects the glasses whose link it holds.
        private const val ACTION_DISCONNECT = "com.fghbuild.gomode.action.GLASSES_DISCONNECT"

        // MainActivity opened with this action and the nonce starts voice; see isTalkRequest.
        private const val ACTION_TALK = "com.fghbuild.gomode.action.GLASSES_TALK"
        private const val EXTRA_TALK = "glasses_talk"
        private val talkNonce = UUID.randomUUID().toString()

        /**
         * Whether [intent] is the Talk action's, delivered now. Android relaunches a task from recents
         * with its first intent, so a launch from history is never Talk; a recreated Activity keeps
         * its own record of a request it has not handled through [saveTalkRequest].
         */
        internal fun isTalkRequest(intent: Intent): Boolean =
            intent.action == ACTION_TALK &&
                intent.getStringExtra(EXTRA_TALK) == talkNonce &&
                intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

        /**
         * Saves in [outState] whether a Talk request is [pending]. The saved request holds this process's
         * nonce, so [restoreTalkRequest] accepts it only in this process: an Activity that Android restores
         * after replacing the process never starts voice without a new tap.
         */
        internal fun saveTalkRequest(
            outState: Bundle,
            pending: Boolean,
        ) {
            outState.putString(EXTRA_TALK, talkNonce.takeIf { pending })
        }

        /** Whether [savedState] holds a pending Talk request that [saveTalkRequest] saved in this process. */
        internal fun restoreTalkRequest(savedState: Bundle): Boolean = savedState.getString(EXTRA_TALK) == talkNonce

        // TODO: Let the glasses' voice gesture start voice while Go Mode is in the background, including on a locked
        // phone, instead of this notice. Android refuses to create a microphone foreground service while the app is
        // in the background, even for a companion app; only a visible Activity, a notification interaction, a
        // system component, or the default assistant may
        // (https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).
        // Measured on API 35 and 37 emulators, PIN-locked, screen off, with this service holding a fake Even G2 link,
        // no Activity, and the gesture's handler running outside instrumentation (instrumentation grants the
        // microphone capability, so instrumented tests cannot measure this):
        // - VoiceService.startForeground throws SecurityException "Starting FGS with type microphone", which
        //   crashes the app. A background start must not start VoiceService.
        // - A Core-Telecom self-managed call starts and goes active; it does not grant the microphone.
        // - A WebRTC gateway session works: Android opens the phone AudioRecord silenced (dumpsys audio
        //   "silenced:true", app op RECORD_AUDIO rejected), its clock still drives the capture, RtcStreamCapture
        //   overwrites it with the selected stream, the gateway receives the stream, the reply plays, and SystemUI
        //   lists no privacy item.
        // - Device speech fails: RecognitionService refuses a caller without RECORD_AUDIO access even when the audio
        //   comes from EXTRA_AUDIO_SOURCE (error 9). Only gateway recognition can start from the background.
        // Unmeasured: a real phone, the glasses' own LC3 stream, and Google's recognizer.

        /**
         * The glasses notice for a voice gesture that no visible Go Mode can act on: add a service when
         * none is [serviceActive], tap Talk when the link notification shows it, and open Go Mode when
         * Android hides that notification: no notification permission, or its channel blocked.
         */
        @StringRes
        internal fun backgroundVoiceNotice(
            context: Context,
            serviceActive: Boolean,
        ): Int {
            if (!serviceActive) return R.string.glasses_notice_add_service
            val notifications = context.getSystemService(NotificationManager::class.java)
            val shown =
                notifications.areNotificationsEnabled() &&
                    notifications.getNotificationChannel(CHANNEL_ID)?.importance.let {
                        it != null && it != NotificationManager.IMPORTANCE_NONE
                    } &&
                    notifications.activeNotifications.any { it.id == NOTIFICATION_ID }
            return if (shown) R.string.glasses_notice_talk else R.string.glasses_notice_open_app
        }

        internal fun hold(
            context: Context,
            owner: GlassesOwner,
        ) {
            holder = owner
            val start = UUID.randomUUID().toString()
            try {
                context.startForegroundService(
                    Intent(context, GlassesService::class.java).putExtra(EXTRA_START, start),
                )
                pendingStart = start
                Log.i(GLASSES_LOG_TAG, "The glasses link holds its foreground service")
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(
                    GLASSES_LOG_TAG,
                    "The glasses link runs without its foreground service; Android may cache the process",
                    e,
                )
            }
        }

        internal fun release(
            context: Context,
            owner: GlassesOwner,
        ) {
            if (holder !== owner) return
            holder = null
            // A start still on its way promotes the service, which then stops itself.
            if (pendingStart == null) context.stopService(Intent(context, GlassesService::class.java))
        }
    }
}

// What the notification shows of a running link.
internal data class LinkNotice(
    val saved: GlassesDevice?,
    val link: GlassesLink,
    val batteries: List<GlassesBattery>,
    // Whether the notification offers Talk; see GlassesOwner.talkAvailable.
    val talk: Boolean,
) {
    constructor(state: GlassesState, talk: Boolean) : this(state.saved, state.link, state.batteries, talk)

    /** The glasses' model, such as "Even G2", until the owner reads the device it saved. */
    val title: String get() = saved?.model ?: "Glasses"

    /**
     * What the user can do about the link, or its state, then each battery, such as
     * "Connected · Glasses 80%, charging · Case 55%". The glasses screen shows the same words.
     */
    val text: String
        get() = (listOf(link.guidance ?: link.label) + batteries.map { it.description }).joinToString(" · ")
}
