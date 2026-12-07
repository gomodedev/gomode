// Foreground service that keeps voice active while using the microphone.
package com.fghbuild.gomode.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import java.util.UUID

/** What keeps a voice session's process in the foreground while the session runs. */
internal interface VoiceForeground {
    /** Takes, or retitles to [serverName], the foreground that holds the session. */
    fun start(serverName: String)

    /** Releases what [start] took. */
    fun stop()
}

// Each controller releases only its own foreground session. In particular, disposing an
// idle shell controller cannot stop a dial-started call owned by another native surface.
internal class VoiceForegroundLease(
    private val context: Context,
) : VoiceForeground {
    private val identity = UUID.randomUUID().toString()

    override fun start(serverName: String) = VoiceService.start(context, serverName, identity)

    override fun stop() = VoiceService.stop(context, identity)
}

class VoiceService : Service() {
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val request = requireNotNull(intent)
        val requestedName = requireNotNull(request.getStringExtra(EXTRA_SERVER_NAME))
        // Android requires promotion even if the caller hung up before this start arrived.
        refreshNotification(requestedName)
        // A call can queue several starts. Only the newest delivery releases a deferred stop.
        if (request.getStringExtra(EXTRA_START) == pendingStart) pendingStart = null
        if (currentOwner == null) stopSelf(startId)
        // The in-process session cannot survive a process restart.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.voice_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        channel.setShowBadge(false)
        nm.createNotificationChannel(channel)
    }

    private fun refreshNotification(serverName: String) {
        ensureChannel()
        val notification = buildNotification(serverName)
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun buildNotification(serverName: String): Notification {
        val tapIntent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                0,
                tapIntent,
                PendingIntent.FLAG_IMMUTABLE,
            )
        // CallStyle gives the ongoing voice session Telecom's foreground priority
        // and a call surface with a working hang-up control.
        val caller =
            Person
                .Builder()
                .setName(serverName)
                .setImportant(true)
                .build()
        val hangUpIntent =
            PendingIntent.getBroadcast(
                this,
                1,
                Intent(ACTION_HANG_UP).setPackage(packageName),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setStyle(Notification.CallStyle.forOngoingCall(caller, hangUpIntent))
            .build()
    }

    companion object {
        // Lease changes and service callbacks are serialized on the main thread.
        private var currentOwner: String? = null
        private var pendingStart: String? = null
        private const val EXTRA_START = "voice_start"
        private const val EXTRA_SERVER_NAME = "server_name"
        private const val CHANNEL_ID = "gomode_voice_session"
        private const val NOTIFICATION_ID = 21

        /** ACTION_HANG_UP is broadcast when the user ends the call from the call surface. */
        const val ACTION_HANG_UP = "com.fghbuild.gomode.action.VOICE_HANG_UP"

        internal fun start(
            context: Context,
            serverName: String,
            owner: String,
        ) {
            val start = UUID.randomUUID().toString()
            context.startForegroundService(
                Intent(context, VoiceService::class.java)
                    .putExtra(EXTRA_START, start)
                    .putExtra(EXTRA_SERVER_NAME, serverName),
            )
            currentOwner = owner
            pendingStart = start
        }

        internal fun stop(
            context: Context,
            owner: String,
        ) {
            if (currentOwner != owner) return
            currentOwner = null
            if (pendingStart == null) context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
