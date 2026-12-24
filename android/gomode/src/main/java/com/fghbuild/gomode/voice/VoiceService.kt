// Foreground service that keeps voice active while using the microphone.
//
// Android decides the service's microphone access in startForeground, which each startForegroundService
// requires. The first call after startForegroundService keeps the decision made when the lease asked, which a
// visible Activity grants; AOSP main re-evaluates every later call against the process's current state
// (ActiveServices.setServiceForegroundInnerLocked, mStartForegroundCount >= 1), though an API 35 emulator,
// locked with the screen off, kept the grant. On a locked, sleeping Pixel 11 Pro with Android 17, a car call's
// first promotion is refused with SecurityException "Starting FGS with type microphone" when its call screen
// pauses for sleep before Android decides; that crashed the app until December 2026, and a later start while
// the screen shows is granted. So a lease starts the service once per run and retitles a running one by posting
// its notification again, and a refused promotion stops the service and tells the lease that asked last.
package com.fghbuild.gomode.voice

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R

/** The session error shown when Android refuses the microphone foreground service. */
internal const val MICROPHONE_REFUSED = "Android refused the microphone while Go Mode was not on screen"

/** What keeps a voice session's process in the foreground while the session runs. */
internal interface VoiceForeground {
    /**
     * Takes, or retitles to [serverName], the foreground that holds the session. Android refuses to take it
     * while no Go Mode Activity is visible; [onRefused] then runs later on the main thread, for the latest start.
     */
    fun start(
        serverName: String,
        onRefused: () -> Unit,
    )

    /** Releases what [start] took. */
    fun stop()
}

// Each controller releases only its own foreground session. In particular, disposing an
// idle shell controller cannot stop a dial-started call owned by another native surface.
internal class VoiceForegroundLease(
    context: Context,
) : VoiceForeground {
    private val foregrounds = (context.applicationContext as GoModeApplication).voiceForegrounds

    override fun start(
        serverName: String,
        onRefused: () -> Unit,
    ) = foregrounds.start(this, serverName, onRefused)

    override fun stop() = foregrounds.stop(this)
}

/** The process's voice foreground: the lease that holds it, its title, and the service instance that runs it. */
internal class VoiceForegrounds(
    private val context: Context,
) {
    // Lease changes and service callbacks are serialized on the main thread.
    private var owner: VoiceForeground? = null
    private var onRefused: (() -> Unit)? = null

    /** The caller that the notification names. */
    var title = ""
        private set

    // A startForegroundService awaits its onStartCommand.
    private var pending = false

    // The running instance that holds the microphone foreground.
    private var promoted: VoiceService? = null

    fun start(
        lease: VoiceForeground,
        serverName: String,
        refused: () -> Unit,
    ) {
        owner = lease
        onRefused = refused
        title = serverName
        val running = promoted
        if (running != null) {
            running.post(serverName)
            return
        }
        // The pending delivery promotes with the latest title.
        if (pending) return
        try {
            context.startForegroundService(Intent(context, VoiceService::class.java))
            pending = true
        } catch (error: ForegroundServiceStartNotAllowedException) {
            refuse(error)
        }
    }

    fun stop(lease: VoiceForeground) {
        if (owner !== lease) return
        owner = null
        onRefused = null
        if (pending) return
        promoted = null
        context.stopService(Intent(context, VoiceService::class.java))
    }

    /**
     * Delivers a start to [service], which [promote]s itself unless it already holds the foreground, and
     * reports whether it keeps running. Android requires the promotion even if the caller hung up before
     * this start arrived.
     */
    fun deliver(
        service: VoiceService,
        promote: () -> Unit,
    ): Boolean {
        pending = false
        if (promoted !== service) {
            try {
                promote()
            } catch (error: SecurityException) {
                refuse(error)
                return false
            } catch (error: ForegroundServiceStartNotAllowedException) {
                refuse(error)
                return false
            }
            promoted = service
        }
        if (owner != null) return true
        // A start that arrives before onDestroy must ask Android again rather than retitle this instance.
        promoted = null
        return false
    }

    fun destroyed(service: VoiceService) {
        if (promoted === service) promoted = null
    }

    private fun refuse(error: Exception) {
        Log.w(TAG, "Android refused the microphone foreground service", error)
        val refused = onRefused
        owner = null
        onRefused = null
        if (refused != null) Handler(Looper.getMainLooper()).post(refused)
    }

    private companion object {
        const val TAG = "GoModeVoiceService"
    }
}

class VoiceService : Service() {
    private val foregrounds get() = (application as GoModeApplication).voiceForegrounds

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val running =
            foregrounds.deliver(this) {
                ensureChannel()
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(foregrounds.title),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            }
        if (!running) stopSelf(startId)
        // The in-process session cannot survive a process restart.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        foregrounds.destroyed(this)
        super.onDestroy()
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

    /** Retitles the running foreground notification without asking Android to promote the service again. */
    internal fun post(serverName: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(serverName))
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
        private const val CHANNEL_ID = "gomode_voice_session"
        private const val NOTIFICATION_ID = 21

        /** ACTION_HANG_UP is broadcast when the user ends the call from the call surface. */
        const val ACTION_HANG_UP = "com.fghbuild.gomode.action.VOICE_HANG_UP"
    }
}
