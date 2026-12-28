// Tests browser notification delivery gates independently of task-event dispatch.

import { afterEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";

import { notifications, type BrowserAlert } from "./notifications";

const alert: BrowserAlert = { title: "Work is ready", body: "Build", tag: "work-ready", open: null };

/** Grants notifications through a double. Returns the ones on screen, oldest first. */
function grantNotifications() {
  const onScreen: FakeNotification[] = [];
  class FakeNotification {
    static permission: NotificationPermission = "granted";
    onclose: (() => void) | null = null;
    onclick: (() => void) | null = null;
    constructor(
      readonly title: string,
      readonly options: NotificationOptions,
    ) {
      onScreen.push(this);
    }
    close() {
      onScreen.splice(onScreen.indexOf(this), 1);
      this.onclose?.();
    }
  }
  Object.defineProperty(window, "Notification", { configurable: true, value: FakeNotification });
  return { FakeNotification, onScreen };
}

function setVisibility(value: DocumentVisibilityState) {
  Object.defineProperty(document, "visibilityState", { configurable: true, value });
  document.dispatchEvent(new Event("visibilitychange"));
}

/** Installs Web Locks whose shared locks are granted at once. Returns the held lock names. */
function installLocks() {
  const held: string[] = [];
  Object.defineProperty(navigator, "locks", {
    configurable: true,
    value: {
      request: async (name: string, _options: LockOptions, callback: () => Promise<void>) => {
        held.push(name);
        await callback();
        held.splice(held.indexOf(name), 1);
      },
      query: async () => ({ held: held.map((name) => ({ name })) }),
    },
  });
  return held;
}

/** Lets the lock query and its continuation run. */
const settle = () => new Promise((resolve) => setImmediate(resolve));

afterEach(() => {
  notifications.dismissNotification("work");
  Reflect.deleteProperty(window, "Notification");
  Reflect.deleteProperty(document, "visibilityState");
  Reflect.deleteProperty(navigator, "locks");
  notifications.setVoiceActive(false);
});

describe("browser notifications", () => {
  it("delivers an alert only with permission, a hidden page, and no active voice session", () => {
    const { FakeNotification, onScreen } = grantNotifications();
    setVisibility("visible");
    notifications.notify("work", alert, { enabled: true });
    setVisibility("hidden");
    notifications.notify("work", alert, { enabled: false });
    FakeNotification.permission = "denied";
    notifications.notify("work", alert, { enabled: true });
    FakeNotification.permission = "granted";
    notifications.setVoiceActive(true);
    notifications.notify("work", alert, { enabled: true });
    expect(onScreen).toEqual([]);
    notifications.setVoiceActive(false);
    notifications.notify("work", alert, { enabled: true });
    expect(onScreen.map((n) => [n.title, n.options])).toEqual([
      ["Work is ready", { tag: "work-ready", body: "Build" }],
    ]);
  });

  it("closes and opens its subject when selected", () => {
    const { onScreen } = grantNotifications();
    setVisibility("hidden");
    const focus = vi.spyOn(window, "focus").mockImplementation(() => {});
    const open = vi.fn();
    notifications.notify("work", { ...alert, open }, { enabled: true });
    onScreen[0]?.onclick?.();
    expect(focus).toHaveBeenCalledOnce();
    expect(open).toHaveBeenCalledOnce();
    expect(onScreen).toEqual([]);
    focus.mockRestore();
  });

  it("dismisses its alerts when the page becomes visible or stops being followed", () => {
    const { onScreen } = grantNotifications();
    setVisibility("hidden");
    const stop = notifications.followPage();
    notifications.notify("work", alert, { enabled: true });
    expect(onScreen).toHaveLength(1);
    setVisibility("visible");
    expect(onScreen).toEqual([]);
    setVisibility("hidden");
    notifications.notify("work", alert, { enabled: true });
    expect(onScreen).toHaveLength(1);
    stop();
    expect(onScreen).toEqual([]);
  });

  it("holds the shared lock only while the page is visible, and withholds alerts while any page holds it", async () => {
    const { onScreen } = grantNotifications();
    const held = installLocks();
    setVisibility("visible");
    const stop = notifications.followPage();
    expect(held).toHaveLength(1);
    const [lock] = held;
    setVisibility("hidden");
    await settle();
    expect(held).toEqual([]);

    // Another page is visible.
    held.push(lock as string);
    notifications.notify("work", alert, { enabled: true });
    await settle();
    expect(onScreen).toEqual([]);

    held.length = 0;
    notifications.notify("work", alert, { enabled: true });
    await settle();
    expect(onScreen).toHaveLength(1);
    stop();
  });

  it("shows no alert dismissed while the other pages are checked", async () => {
    const { onScreen } = grantNotifications();
    installLocks();
    setVisibility("hidden");
    notifications.notify("work", alert, { enabled: true });
    notifications.dismissNotification("work");
    await settle();
    expect(onScreen).toEqual([]);
  });

  it("allows an alert only when enabled and granted, whatever the visibility and voice state", () => {
    expect(notifications.canNotify({ enabled: true })).toBe(false);
    class FakeNotification {
      static permission: NotificationPermission = "default";
    }
    Object.defineProperty(window, "Notification", { configurable: true, value: FakeNotification });
    expect(notifications.canNotify({ enabled: true })).toBe(false);
    FakeNotification.permission = "denied";
    expect(notifications.canNotify({ enabled: true })).toBe(false);
    FakeNotification.permission = "granted";
    expect(notifications.canNotify({ enabled: false })).toBe(false);
    Object.defineProperty(document, "visibilityState", { configurable: true, value: "visible" });
    notifications.setVoiceActive(true);
    expect(notifications.canNotify({ enabled: true })).toBe(true);
  });
});
