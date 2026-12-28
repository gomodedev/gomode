// Generic browser notification permission, delivery, dismissal, and suppression by visible pages and voice.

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

/** One browser notification. */
export interface BrowserAlert {
  title: string;
  /** Text under the title, or null for none. */
  body: string | null;
  /** Alerts from this origin with the same tag replace one another, whichever page shows them. */
  tag: string;
  /** Shows what the alert is about, once the user selects it and the page has focus. Null only focuses the page. */
  open: (() => void) | null;
}

const activeNotifications = new Map<string, Notification>();
// Alerts that wait for the visibility of the other pages, by id.
const pendingAlerts = new Map<string, BrowserAlert>();

let voiceActive = false;

/** Set whether the voice agent is active. Suppresses browser notifications while true. */
function setVoiceActive(active: boolean): void {
  voiceActive = active;
}

const visiblePageLock = "gomode-visible-page";

/**
 * Keeps notifications off screen while a page of this origin is visible. While
 * this page is visible, it dismisses its own notifications and holds a shared
 * Web Lock, which keeps hidden pages from alerting and which the browser
 * releases when the page closes or crashes. Returns a function that stops this
 * and dismisses the remaining notifications.
 */
function followPage(): () => void {
  let release: (() => void) | null = null;
  const leave = () => {
    release?.();
    release = null;
  };
  const follow = () => {
    if (document.visibilityState !== "visible") {
      leave();
      return;
    }
    dismissAll();
    // Plain HTTP origins have no Web Locks, nor the Notification API that needs them.
    if (release !== null || !("locks" in navigator)) return;
    const hidden = new Promise<void>((resolve) => {
      release = resolve;
    });
    void navigator.locks.request(visiblePageLock, { mode: "shared" }, () => hidden);
  };
  document.addEventListener("visibilitychange", follow);
  follow();
  return () => {
    document.removeEventListener("visibilitychange", follow);
    leave();
    dismissAll();
  };
}

/** Whether a page of this origin that called followPage is visible. */
async function anyPageVisible(): Promise<boolean> {
  const { held = [] } = await navigator.locks.query();
  return held.some((lock) => lock.name === visiblePageLock);
}

/**
 * Shows a browser notification when canNotify holds, no page of this origin is
 * visible, and no voice session is active. It replaces any notification shown
 * under the same id. Other pages count once they call followPage.
 */
function notify(id: string, alert: BrowserAlert, options: NotificationOptions): void {
  dismissNotification(id);
  const suppressed = () => !canNotify(options) || document.visibilityState === "visible" || voiceActive;
  if (suppressed()) return;
  if (!("locks" in navigator)) {
    show(id, alert);
    return;
  }
  pendingAlerts.set(id, alert);
  void anyPageVisible().then((visible) => {
    // A dismissal or a newer alert may have replaced this one meanwhile.
    if (pendingAlerts.get(id) !== alert) return;
    pendingAlerts.delete(id);
    if (!visible && !suppressed()) show(id, alert);
  });
}

function show(id: string, alert: BrowserAlert): void {
  const n = new window.Notification(alert.title, {
    tag: alert.tag,
    ...(alert.body === null ? {} : { body: alert.body }),
  });
  activeNotifications.set(id, n);
  n.onclose = () => {
    if (activeNotifications.get(id) === n) activeNotifications.delete(id);
  };
  n.onclick = () => {
    window.focus();
    n.close();
    alert.open?.();
  };
}

/**
 * Dismiss a pending or shown notification by its service-supplied identity.
 */
function dismissNotification(id: string): void {
  pendingAlerts.delete(id);
  const n = activeNotifications.get(id);
  if (n) {
    n.close();
    activeNotifications.delete(id);
  }
}

function dismissAll(): void {
  for (const id of [...pendingAlerts.keys(), ...activeNotifications.keys()]) dismissNotification(id);
}

/** Notification operations as one object so tests can spy on them. */
export const notifications = {
  requestNotificationPermission,
  canNotify,
  followPage,
  notify,
  dismissNotification,
  setVoiceActive,
};
