// Installs local models in durable foreground work with bounded progress and resumable network recovery.
package com.fghbuild.gomode.voice

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.fghbuild.gomode.GoModeApplication
import com.fghbuild.gomode.MainActivity
import com.fghbuild.gomode.R
import com.fghbuild.gomode.data.LocalLlmModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

class ModelDownloadWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    private val downloads get() = (applicationContext as GoModeApplication).modelDownloads
    private val notifications = applicationContext.getSystemService(NotificationManager::class.java)

    override suspend fun doWork(): Result {
        val model =
            LocalLlmModel.entries.firstOrNull { it.name == inputData.getString(LocalModelDownloads.MODEL_KEY) }
                ?: return Result.failure()
        return downloads.withModelAccess(model) {
            if (inputData.getBoolean(LocalModelDownloads.REMOVE_KEY, false)) {
                try {
                    (applicationContext as GoModeApplication).removeLocalModel(model)
                    Result.success()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    // Report storage/native cleanup failure.
                    Log.w("ModelDownloadWorker", "Unable to delete model", failure)
                    failure(ModelDownloadFailure.DELETE_FAILED)
                }
            } else if (inputData.getBoolean(LocalModelDownloads.DISCARD_KEY, false)) {
                val file = downloads.partial(model)
                if ((!file.exists() || file.delete()) &&
                    (!downloads.releasePin(model).exists() || downloads.releasePin(model).delete())
                ) {
                    Result.success()
                } else {
                    failure(ModelDownloadFailure.DISCARD_FAILED)
                }
            } else {
                download(model)
            }
        }
    }

    private suspend fun download(model: LocalLlmModel): Result {
        if (downloads.isInstalled(model)) return Result.success()
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        try {
            setForeground(foregroundInfo(model, 0, null))
            val artifact =
                resolveHuggingFaceRelease(
                    model.releaseUrl(),
                    downloads.releasePin(model),
                    client,
                )
            if (artifact.fileName != model.fileName) return failure(ModelDownloadFailure.CHANGED)
            coroutineScope {
                val updates = Channel<ModelTransferProgress>(Channel.CONFLATED)
                val reporter =
                    launch {
                        var lastUpdate = 0L
                        var lastStage: ModelTransferStage? = null
                        for (progress in updates) {
                            val now = SystemClock.elapsedRealtime()
                            if (progress.stage != lastStage ||
                                progress.bytes == artifact.size ||
                                now - lastUpdate >= 500
                            ) {
                                setProgress(
                                    workDataOf(
                                        LocalModelDownloads.BYTES_KEY to progress.bytes,
                                        SIZE_KEY to artifact.size,
                                        LocalModelDownloads.CHECKING_KEY to
                                            (progress.stage == ModelTransferStage.CHECKING),
                                    ),
                                )
                                if (canPostNotifications()) {
                                    notifications.notify(
                                        notificationId(model),
                                        notification(model, artifact.size, progress),
                                    )
                                }
                                lastUpdate = now
                                lastStage = progress.stage
                            }
                        }
                    }
                try {
                    installModel(artifact, downloads.directory, client) { progress -> updates.trySend(progress) }
                } finally {
                    updates.close()
                    reporter.join()
                }
            }
            return Result.success()
        } catch (failure: CancellationException) {
            // WorkManager retries system stops; only the explicit discard worker removes partial data.
            throw failure
        } catch (failure: ModelInstallException) {
            return failure(failure.failure, LocalModelDownloads.HTTP_STATUS_KEY to failure.httpStatus)
        } catch (failure: ModelStorageException) {
            return failure(
                ModelDownloadFailure.STORAGE,
                LocalModelDownloads.NEEDED_BYTES_KEY to failure.neededBytes,
                LocalModelDownloads.AVAILABLE_BYTES_KEY to failure.availableBytes,
            )
        } catch (_: IOException) {
            return Result.retry()
        } catch (_: ForegroundServiceStartNotAllowedException) {
            // The app can move into the background before WorkManager promotes this resumed worker.
            // Keep the request and partial data so a later permitted attempt resumes the transfer.
            return Result.retry()
        } catch (failure: Exception) {
            // Native background execution/storage failures need actionable recovery in Settings.
            Log.w("ModelDownloadWorker", "Unable to install model", failure)
            return failure(ModelDownloadFailure.INSTALL_FAILED)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun foregroundInfo(
        model: LocalLlmModel,
        size: Long,
        progress: ModelTransferProgress?,
    ): ForegroundInfo =
        ForegroundInfo(
            notificationId(model),
            notification(model, size, progress),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

    private fun notification(
        model: LocalLlmModel,
        size: Long,
        progress: ModelTransferProgress?,
    ): Notification {
        notifications.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                applicationContext.getString(R.string.voiceui_model_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val percent = if (size > 0) ((progress?.bytes ?: 0) * 100 / size).toInt().coerceIn(0, 100) else 0
        val percentLabel =
            ModelDownloadFormat(
                applicationContext.resources.configuration.locales[0],
            ).percent(progress?.bytes ?: 0, size.coerceAtLeast(1))
        val text =
            when {
                progress == null -> {
                    applicationContext.getString(R.string.voiceui_model_starting)
                }

                progress.stage == ModelTransferStage.CHECKING -> {
                    applicationContext.getString(R.string.voiceui_model_checking, percentLabel)
                }

                else -> {
                    applicationContext.getString(R.string.voiceui_model_downloading, percentLabel)
                }
            }
        val open =
            PendingIntent.getActivity(
                applicationContext,
                notificationId(model),
                Intent(applicationContext, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_MODEL_DOWNLOAD, true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val cancel =
            PendingIntent.getBroadcast(
                applicationContext,
                notificationId(model),
                Intent(applicationContext, ModelDownloadCancelReceiver::class.java)
                    .putExtra(LocalModelDownloads.MODEL_KEY, model.name),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return Notification
            .Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(model.label)
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent, progress == null)
            .addAction(
                Notification.Action
                    .Builder(
                        null,
                        applicationContext.getString(R.string.voiceui_model_cancel),
                        cancel,
                    ).build(),
            ).build()
    }

    private fun canPostNotifications(): Boolean =
        ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun notificationId(model: LocalLlmModel): Int = 3200 + model.ordinal

    // Stores the failure's name and [details] rather than text, so Settings words it in the current language.
    private fun failure(
        failure: ModelDownloadFailure,
        vararg details: Pair<String, Any?>,
    ): Result =
        Result.failure(
            workDataOf(
                LocalModelDownloads.FAILURE_KEY to failure.name,
                *details.filter { it.second != null }.toTypedArray(),
            ),
        )

    companion object {
        private const val CHANNEL = "gomode-model-downloads"
        internal const val SIZE_KEY = "artifact_size"
    }
}

class ModelDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val model =
            LocalLlmModel.entries.firstOrNull { it.name == intent.getStringExtra(LocalModelDownloads.MODEL_KEY) }
                ?: return
        val pending = goAsync()
        val request = (context.applicationContext as GoModeApplication).modelDownloads.cancel(model)
        if (request == null) pending.finish() else request.invokeOnCompletion { pending.finish() }
    }
}
