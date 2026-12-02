// Generic browser notification permission, delivery, dismissal, and voice suppression.

interface NotificationOptions {
  enabled: boolean;
}

/** Request notification permission if not already granted. */
function requestNotificationPermission(options: NotificationOptions): void {
  if (!options.enabled) return;
  if ("Notification" in window && window.Notification.permission === "default") {
    void window.Notification.requestPermission();
  }
}

/**
 * Reports whether the host enables browser notifications and the user granted
 * permission. notify() adds page and voice checks.
 */
function canNotify(options: NotificationOptions): boolean {
  return options.enabled && "Notification" in window && window.Notification.permission === "granted";
}

const activeNotifications = new Map<string, Notification>();

let voiceActive = false;

/** Set whether the voice agent is active. Suppresses browser notifications while true. */
function setVoiceActive(active: boolean): void {
  voiceActive = active;
}

/**
 * Shows a browser notification when canNotify holds, the page is hidden, and
 * no voice session is active. It replaces any notification shown under the
 * same id.
 */
function notify(id: string, title: string, tag: string, options: NotificationOptions): void {
  if (!canNotify(options) || document.visibilityState === "visible" || voiceActive) return;
  dismissNotification(id);
  const n = new window.Notification(title, { tag });
  activeNotifications.set(id, n);
  n.onclose = () => {
    if (activeNotifications.get(id) === n) activeNotifications.delete(id);
  };
  n.onclick = () => {
    window.focus();
    n.close();
  };
}

/**
 * Dismiss a pending notification by its service-supplied identity.
 */
function dismissNotification(id: string): void {
  const n = activeNotifications.get(id);
  if (n) {
    n.close();
    activeNotifications.delete(id);
  }
}

/** Notification operations as one object so tests can spy on them. */
export const notifications = {
  requestNotificationPermission,
  canNotify,
  notify,
  dismissNotification,
  setVoiceActive,
};
