// Foreground service that holds the process while a glasses link runs, with the link and battery notification.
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
import android.os.IBinder
import android.util.Log
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.GlassesDevice
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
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
 * Android refuses to start a foreground service while the app is in the background. A link starts
 * from a connect or auto-connect while the app is visible, and the service stays through
 * reconnection, so it never needs to start from the background. When Android refuses the start
 * anyway, as when the app left the screen before auto-connect read the settings, the link runs
 * without the service and Android may cache the process. Main thread only.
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
            buildNotification(owner?.state?.value ?: GlassesState(link = GlassesLink.Connecting)),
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
    private fun follow(owner: GlassesOwner) {
        following?.cancel()
        val notifications = getSystemService(NotificationManager::class.java)
        following =
            scope.launch {
                owner.state
                    .filter { it.link != GlassesLink.Disconnected }
                    .map { LinkNotice(it.saved, it.link, it.batteries) }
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

    private fun buildNotification(state: GlassesState): Notification =
        buildNotification(LinkNotice(state.saved, state.link, state.batteries))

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
        return Notification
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
        private const val TAG = "GoModeGlasses"

        // Started with this action, the service disconnects the glasses whose link it holds.
        private const val ACTION_DISCONNECT = "com.fghbuild.gomode.action.GLASSES_DISCONNECT"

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
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "The glasses link runs without its foreground service; Android may cache the process", e)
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
) {
    /** The glasses' model, such as "Even G2", until the owner reads the device it saved. */
    val title: String get() = saved?.model ?: "Glasses"

    /**
     * What the user can do about the link, or its state, then each battery, such as
     * "Connected · Glasses 80%, charging · Case 55%". The glasses screen shows the same words.
     */
    val text: String
        get() = (listOf(link.guidance ?: link.label) + batteries.map { it.description }).joinToString(" · ")
}
