// The IDs of Go Mode's own untagged notifications, together so that no two share one: Android replaces or
// cancels a notification by its ID. ModelDownloadWorker uses 3200 and up, one per model, and
// ServiceNotificationPublisher tags each service alert.
package com.fghbuild.gomode.notifications

internal object NotificationId {
    const val VOICE = 21
    const val GLASSES = 22
    const val CALL_SCREEN = 23
}
