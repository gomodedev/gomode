"""Locate Android adb, select connected devices, and keep the stock emulator routed, awake, and unlocked."""

import fcntl
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import time
from typing import TextIO

from android_sdk import AVD_NAME

# Bounds each adb command only so that a hung adb cannot block forever. A loaded host can stretch a command
# that usually returns in milliseconds past 10 seconds; the polls that issue them own their own deadlines.
ADB_COMMAND_SECONDS = 60
_IPV4_RECOVERY_ATTEMPTS = 3
_IPV4_ATTEMPT_WAIT_SECONDS = 15.0
# Right after boot, and on a host busy with builds, a Wi-Fi toggle has taken more than 10 seconds to settle.
_WIFI_STATE_SECONDS = 30.0
# A freshly booted emulator's SystemUI and a pending sleep or wake transition can each take seconds to accept
# a dismissal or show the keyguard, and a loaded host stretches both; a secure credential fails an unlock at
# once instead of at this deadline.
_SCREEN_STATE_SECONDS = 120.0


def adb_path() -> str:
    roots = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        "~/.local/share/android-sdk",
        "~/Android/Sdk",
        "~/Library/Android/sdk",
        "/usr/local/lib/android/sdk",
    ]
    for root in roots:
        if root:
            candidate = pathlib.Path(root).expanduser() / "platform-tools" / "adb"
            if candidate.is_file():
                return str(candidate.resolve())
    path = shutil.which("adb")
    if path:
        return path
    raise RuntimeError("Android adb not found; set ANDROID_HOME or run make android-sdk")


def ready_device_serials(adb: str) -> list[str]:
    result = subprocess.run([adb, "devices"], check=True, capture_output=True, text=True)
    serials: list[str] = []
    for line in result.stdout.splitlines()[1:]:
        serial, separator, state = line.partition("\t")
        if separator and state.split(maxsplit=1)[0] == "device":
            serials.append(serial)
    return serials


def selected_device_serial(adb: str) -> str:
    ready = ready_device_serials(adb)
    requested = os.environ.get("ANDROID_SERIAL")
    if requested:
        if requested not in ready:
            raise RuntimeError(f"ANDROID_SERIAL device is not ready: {requested}")
        return requested
    if len(ready) != 1:
        raise RuntimeError(f"Expected one ready Android device, found {len(ready)}; set ANDROID_SERIAL")
    return ready[0]


# Open device lock files; the kernel releases each lock when the process exits, however it exits.
_CLAIMS: dict[str, TextIO] = {}


def claim_device(serial: str) -> None:
    """Hold serial for the rest of this process, or fail at once when another run holds it.

    Runs that install APKs or change device state take it before their first change: two such runs on
    one device reinstall the app under each other and can leave fixture state, such as a PIN, behind.
    The lock lives in the host's temporary directory, so runs from every checkout share it.
    """
    if serial in _CLAIMS:
        return
    path = pathlib.Path(tempfile.gettempdir()) / f"gomode-android-{serial}.lock"
    handle = path.open("a", encoding="utf-8")
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        handle.close()
        raise RuntimeError(f"Another Go Mode run is using {serial}; wait for it to end") from None
    _CLAIMS[serial] = handle


def print_failure(error: BaseException) -> None:
    """Print an error and the errors it interrupted, root cause first.

    Device cleanup in `finally` blocks fails again once adb loses the device;
    the earlier errors explain why.
    """
    chain: list[BaseException] = []
    current: BaseException | None = error
    while current is not None and current not in chain:
        chain.append(current)
        current = current.__cause__ or current.__context__
    for item in reversed(chain):
        message = str(item)
        if isinstance(item, subprocess.CalledProcessError) and isinstance(item.stderr, str) and item.stderr.strip():
            message += ": " + item.stderr.strip()
        print(message, file=sys.stderr)


def _has_emulator_ipv4_route(adb: str, serial: str) -> tuple[bool, str]:
    """Check for a gateway-backed IPv4 default route on wlan0 without sending packets."""
    result = subprocess.run(
        [adb, "-s", serial, "shell", "ip", "-4", "route", "get", "192.0.2.1"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=False,
    )
    output = (result.stdout or result.stderr).strip()
    healthy = (
        result.returncode == 0
        and " via " in result.stdout
        and " dev wlan0 " in result.stdout
        and " src " in result.stdout
    )
    return healthy, output


def _wait_for_ipv4_route(adb: str, serial: str, timeout_seconds: float) -> tuple[bool, str]:
    deadline = time.monotonic() + timeout_seconds
    while True:
        healthy, detail = _has_emulator_ipv4_route(adb, serial)
        if healthy or time.monotonic() >= deadline:
            return healthy, detail
        time.sleep(0.25)


def _set_wifi(adb: str, serial: str, state: str) -> str | None:
    """Set Wi-Fi to state ("enabled" or "disabled"); return why it did not settle, or None once it did."""
    subprocess.run(
        [adb, "-s", serial, "shell", "cmd", "wifi", "set-wifi-enabled", state],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=True,
    )
    deadline = time.monotonic() + _WIFI_STATE_SECONDS
    while True:
        status = subprocess.run(
            [adb, "-s", serial, "shell", "cmd", "wifi", "status"],
            capture_output=True,
            text=True,
            timeout=ADB_COMMAND_SECONDS,
            check=False,
        ).stdout.strip()
        if status.startswith(f"Wifi is {state}"):
            return None
        if time.monotonic() >= deadline:
            return f"Stock emulator Wi-Fi did not reach state {state} in {_WIFI_STATE_SECONDS:.0f}s: {status}"
        time.sleep(0.25)


def ensure_emulator_ipv4_route(adb: str, serial: str, initial_wait_seconds: float) -> None:
    """Ensure the owned stock AVD has a gateway-backed AndroidWifi IPv4 default route."""
    if not serial.startswith("emulator-"):
        return
    avd = subprocess.run(
        [adb, "-s", serial, "emu", "avd", "name"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=True,
    )
    if AVD_NAME not in (line.strip() for line in avd.stdout.splitlines()):
        return

    healthy, detail = _wait_for_ipv4_route(adb, serial, initial_wait_seconds)
    if healthy:
        return

    for attempt in range(1, _IPV4_RECOVERY_ATTEMPTS + 1):
        print(
            f"Restoring stock emulator '{AVD_NAME}' AndroidWifi IPv4 route "
            f"(attempt {attempt}/{_IPV4_RECOVERY_ATTEMPTS})...",
            file=sys.stderr,
            flush=True,
        )
        # Rejoining an already-associated AP can leave stale link properties in place
        # (e.g. dhcpclient_wifi --no-gateway without an IPv4 default route). Cycle Wi-Fi
        # cleanly before re-associating AndroidWifi.
        # A toggle that does not settle fails this attempt only; the next one toggles again.
        unsettled = None
        for state in ("disabled", "enabled"):
            unsettled = _set_wifi(adb, serial, state)
            if unsettled is not None:
                break
        if unsettled is not None:
            print(unsettled, file=sys.stderr, flush=True)
            continue
        subprocess.run(
            [adb, "-s", serial, "shell", "cmd", "wifi", "connect-network", "AndroidWifi", "open"],
            capture_output=True,
            text=True,
            timeout=ADB_COMMAND_SECONDS,
            check=True,
        )
        healthy, detail = _wait_for_ipv4_route(adb, serial, _IPV4_ATTEMPT_WAIT_SECONDS)
        if healthy:
            return

    wifi_status = subprocess.run(
        [adb, "-s", serial, "shell", "cmd", "wifi", "status"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=False,
    ).stdout.strip()
    wlan_addr = subprocess.run(
        [adb, "-s", serial, "shell", "ip", "-4", "addr", "show", "dev", "wlan0"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=False,
    ).stdout.strip()
    raise RuntimeError(
        f"AndroidWifi did not provision an IPv4 default route after {_IPV4_RECOVERY_ATTEMPTS} attempts: "
        f"route={detail!r}; wifi={wifi_status!r}; wlan0={wlan_addr!r}"
    )


def _screen_state(adb: str, serial: str) -> tuple[str, bool]:
    """Return the device's power wakefulness and whether its keyguard shows."""
    power = subprocess.run(
        [adb, "-s", serial, "shell", "dumpsys", "power"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=True,
    ).stdout
    window = subprocess.run(
        [adb, "-s", serial, "shell", "dumpsys", "window"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=True,
    ).stdout
    wakefulness = re.search(r"^\s*mWakefulness=(\w+)$", power, re.MULTILINE)
    keyguard = re.search(r"\bisKeyguardShowing=(true|false)\b", window)
    if wakefulness is None or keyguard is None:
        raise RuntimeError(f"Could not read the screen state of {serial}")
    return wakefulness[1], keyguard[1] == "true"


def disable_device_config_sync(adb: str, serial: str) -> None:
    """Stop Phenotype from syncing DeviceConfig flags mid-test on [serial].

    After a wiped boot, GMS syncs DeviceConfig namespaces such as `launcher` and `window_manager`.
    Updating `launcher` relaunches NexusLauncherActivity; if an instrumented Activity closes while the
    launcher is mid-relaunch, API 35's TransitionController can hide `DefaultTaskDisplayArea` and leave
    every subsequent app window black and unfocusable for the rest of the emulator session.
    """
    subprocess.run(
        [adb, "-s", serial, "shell", "device_config", "set_sync_disabled_for_tests", "persistent"],
        capture_output=True,
        timeout=ADB_COMMAND_SECONDS,
        check=True,
    )


def keep_wifi_associated(adb: str, serial: str) -> None:
    """Keep the owned AVD on AndroidWifi when its emulated access point stalls.

    By default the guest kernel leaves the access point (reason 4, inactivity) 500 ms after a probe goes
    unanswered, bounded by probe_wait_ms, or once 2 probes are reported unacknowledged, bounded by
    max_nullfunc_tries. A loaded CI host stalls that long, and the network change it causes reconnects whichever
    voice session a test is running. Turning Wi-Fi off still disconnects at once. The image is userdebug, so `su` works.
    """
    for name, value in (("probe_wait_ms", 60_000), ("max_nullfunc_tries", 100)):
        path = f"/sys/module/mac80211/parameters/{name}"
        subprocess.run(
            [adb, "-s", serial, "shell", f"su 0 sh -c 'echo {value} > {path}'"],
            capture_output=True,
            text=True,
            timeout=ADB_COMMAND_SECONDS,
            check=True,
        )


def disable_animations(adb: str, serial: str) -> None:
    """Disable system window, transition, and animator scales on [serial].

    Skipping animations removes 300-500 ms transitions between instrumented Activities and narrows
    overlap between Activity exits and subsequent test actions.
    """
    shell = [adb, "-s", serial, "shell", "settings", "put", "global"]
    for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        subprocess.run([*shell, key, "0"], capture_output=True, timeout=ADB_COMMAND_SECONDS, check=True)


def disable_auto_lock(adb: str, serial: str) -> None:
    """Keep [serial] awake and without a lock screen, so only a test that locks it shows a keyguard.

    The stock emulator image boots this way, but its revision follows sdkmanager updates, so the owned AVD
    sets it after each wiped boot. Tests that need a lock screen enable it and restore what they found.
    """
    shell = [adb, "-s", serial, "shell"]
    for command in (
        ["locksettings", "set-disabled", "true"],
        ["settings", "put", "system", "screen_off_timeout", "2147483647"],
        ["svc", "power", "stayon", "true"],
    ):
        subprocess.run([*shell, *command], capture_output=True, timeout=ADB_COMMAND_SECONDS, check=True)


def lock_screen(adb: str, serial: str) -> None:
    """Put [serial] to sleep, returning once Android reports it asleep behind its keyguard.

    The keyguard shows seconds after the sleep key on a loaded host, and Android ignores a sleep key that
    arrives during a pending wake, so the key is reissued until dumpsys confirms both. The caller enables the
    lock screen first.
    """
    deadline = time.monotonic() + _SCREEN_STATE_SECONDS
    while True:
        wakefulness, keyguard = _screen_state(adb, serial)
        if wakefulness != "Awake" and keyguard:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError(
                f"{serial} did not sleep and show its keyguard in {_SCREEN_STATE_SECONDS:.0f}s: "
                f"wakefulness={wakefulness}, keyguard showing={keyguard}"
            )
        if wakefulness == "Awake":
            subprocess.run(
                [adb, "-s", serial, "shell", "input", "keyevent", "KEYCODE_SLEEP"],
                capture_output=True,
                timeout=ADB_COMMAND_SECONDS,
                check=True,
            )
        time.sleep(0.25)


def unlock_screen(adb: str, serial: str) -> None:
    """Wake [serial] and dismiss its keyguard, returning once Android reports both.

    Android ignores a wake or dismissal that arrives during a pending sleep or keyguard
    transition, so both are reissued until dumpsys confirms them. A secure credential would keep the
    keyguard, so it fails at once: `locksettings verify` without a credential succeeds only when none is set.
    """
    verify = subprocess.run(
        [adb, "-s", serial, "shell", "locksettings", "verify"],
        capture_output=True,
        text=True,
        timeout=ADB_COMMAND_SECONDS,
        check=False,
    )
    if verify.returncode != 0:
        raise RuntimeError(
            f"{serial} has a secure lock screen credential; remove it with 'adb shell locksettings clear --old <PIN>'"
        )
    deadline = time.monotonic() + _SCREEN_STATE_SECONDS
    while True:
        wakefulness, keyguard = _screen_state(adb, serial)
        if wakefulness == "Awake" and not keyguard:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError(
                f"{serial} did not wake and dismiss its keyguard in {_SCREEN_STATE_SECONDS:.0f}s: "
                f"wakefulness={wakefulness}, keyguard showing={keyguard}"
            )
        shell = [adb, "-s", serial, "shell"]
        if wakefulness != "Awake":
            subprocess.run(
                [*shell, "input", "keyevent", "KEYCODE_WAKEUP"],
                capture_output=True,
                timeout=ADB_COMMAND_SECONDS,
                check=True,
            )
        subprocess.run([*shell, "wm", "dismiss-keyguard"], capture_output=True, timeout=ADB_COMMAND_SECONDS, check=True)
        time.sleep(0.25)
