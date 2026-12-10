#!/usr/bin/env python3
"""Capture and validate native Android documentation scenes on a running emulator.

The runner renders the real Go Mode app twice in each system appearance against
a host-neutral demo, compares decoded pixels, then publishes lossless WebP images
named <scene>-light.webp and <scene>-dark.webp. It builds and installs the APKs
once for all passes. First, without the emulator, it records the glasses
animations twice through the GlassesAnimationCaptureTest unit test, requires
identical bytes, and publishes them as animated lossless WebP named
<scene>.webp under e2e/screenshots/glasses; the test documents what they show.
Website repositories own importing these captures; their builds need no Gradle or emulator.
The emulator must use the en-US display locale. Run through
`make screenshots-update`.
"""

import argparse
import concurrent.futures
import http.server
import json
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time

from android_devices import adb_path, print_failure, selected_device_serial
from android_e2e import FixtureHandler, gradle, prepare_apks, require_emulator, run_capture_tests
from screenshot_publish import publication_lock, publish_images, recover_images, validate_images

ROOT = pathlib.Path(__file__).resolve().parent.parent
PUBLISHED = ROOT / "e2e" / "screenshots" / "android"
PUBLISHED_GLASSES = ROOT / "e2e" / "screenshots" / "glasses"
FAILURES = ROOT / "android-screenshots-failures"
DEVICE_DIRECTORY = "/sdcard/Pictures/gomode-screenshots"
GLASSES_OUTPUT = ROOT / "android" / "gomode" / "build" / "glasses-animations"
GLASSES_SCENARIOS = ("connect", "notification", "voice")
GLASSES_FILES = frozenset(f"{name}.webp" for name in GLASSES_SCENARIOS)
SCENARIOS = (
    "connections",
    "glasses",
    "hosted-service",
    "service-editor",
    "voice-call",
    "voice-settings",
    "voice-settings-all-in-one",
    "voice-settings-speed-menu",
)
# Each appearance maps to the `cmd uimode night` value that selects it.
APPEARANCES = {"dark": "yes", "light": "no"}
EXPECTED_FILES = frozenset(f"{name}-{appearance}.webp" for name in SCENARIOS for appearance in APPEARANCES)
# The owned API35 stock emulator at 280dpi insets the SystemUI status bar by 42px.
STATUS_BAR_HEIGHT_PX = 42
# SystemUI antialiasing can vary by a couple of RGB levels inside that inset.
STATUS_BAR_MAXIMUM_CHANNEL_DELTA = 2
STATUS_BAR_MAXIMUM_CHANGED_PIXEL_FRACTION = 0.01


# The emulator can drop offline for seconds, failing a command midway; an interrupted pull reports only
# its progress line. Every command here is idempotent, so a dropped device is awaited and the command rerun.
ADB_ATTEMPTS = 3


def adb_command(adb: str, serial: str, *arguments: str) -> str:
    """Run an idempotent adb command, rerunning it when the device dropped offline."""
    for attempt in range(1, ADB_ATTEMPTS + 1):
        try:
            result = subprocess.run(
                [adb, "-s", serial, *arguments], check=True, capture_output=True, text=True, timeout=30
            )
            return result.stdout.strip()
        except subprocess.CalledProcessError:
            state = subprocess.run(
                [adb, "-s", serial, "get-state"], check=False, capture_output=True, text=True, timeout=30
            )
            if attempt == ADB_ATTEMPTS or state.stdout.strip() == "device":
                raise
        subprocess.run([adb, "-s", serial, "wait-for-device"], check=True, capture_output=True, timeout=60)
    raise AssertionError("unreachable")


def wait_for_capture_services(adb: str, serial: str) -> tuple[str, str]:
    """Wait for initialized SystemUI demo receivers and overlay services."""
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        try:
            state = adb_command(
                adb,
                serial,
                "shell",
                "dumpsys",
                "activity",
                "service",
                "com.android.systemui/.SystemUIService",
                "DemoModeController",
            )
            overlays = adb_command(adb, serial, "shell", "cmd", "overlay", "list")
            # An existing dump alone does not imply initialized clock/battery
            # handlers. Require the actual receivers before configuring captures.
            if (
                re.search(r"isInDemoMode=(true|false)", state)
                and re.search(r"clock : \[[^\]]+\]", state)
                and re.search(r"battery : \[[^\]]+\]", state)
            ):
                return state, overlays
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(0.1)
    raise RuntimeError("Emulator SystemUI and overlay services did not become ready")


GATEWAY_PORT = 3479


def render(directory: pathlib.Path, serial: str, adb: str, hidden_icons: str) -> None:
    started = time.monotonic()
    adb_command(adb, serial, "shell", "rm", "-rf", DEVICE_DIRECTORY)
    # Fixed ports keep the service and gateway URLs in the captures stable; the gateway is a separate origin.
    handler = type("CaptureHandler", (FixtureHandler,), {"gateway_url": f"http://localhost:{GATEWAY_PORT}/"})
    servers = [
        http.server.ThreadingHTTPServer(("127.0.0.1", 41743), handler),
        http.server.ThreadingHTTPServer(("127.0.0.1", GATEWAY_PORT), handler),
    ]
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        status = run_capture_tests(
            servers[0].server_port,
            {
                "class": "com.fghbuild.gomode.GoModeDocumentationScreenshotsTest",
                "gomodeScreenshots": "true",
                "gomodeIconBlacklist": hidden_icons,
            },
            serial,
            gateway_port=GATEWAY_PORT,
        )
        if status != 0:
            raise RuntimeError(f"Android capture instrumentation failed with status {status}")
    finally:
        for server in servers:
            server.shutdown()
            server.server_close()
    directory.mkdir(parents=True)
    adb_command(adb, serial, "pull", DEVICE_DIRECTORY + "/.", str(directory))
    actual = {path.stem for path in directory.glob("*.png")}
    if actual != set(SCENARIOS):
        raise RuntimeError(f"Incomplete Android capture: expected {sorted(SCENARIOS)}, received {sorted(actual)}")
    print(f"Android capture pass: {time.monotonic() - started:.2f}s", flush=True)


def render_glasses(directory: pathlib.Path) -> None:
    """Rerun the glasses capture unit test and copy exactly the expected animations."""
    started = time.monotonic()
    gradle([":gomode:testDebugUnitTest", "--tests", "*GlassesAnimationCaptureTest", "--rerun"], False, {})
    actual = {path.name for path in GLASSES_OUTPUT.iterdir()}
    if actual != GLASSES_FILES:
        raise RuntimeError(f"Incomplete glasses capture: expected {sorted(GLASSES_FILES)}, received {sorted(actual)}")
    shutil.copytree(GLASSES_OUTPUT, directory)
    print(f"Glasses capture pass: {time.monotonic() - started:.2f}s", flush=True)


def animated_webp_dimensions(path: pathlib.Path) -> tuple[int, int]:
    """Read the canvas of an animated WebP from its VP8X chunk; ffprobe 7.1 cannot decode animated WebP."""
    with path.open("rb") as handle:
        header = handle.read(30)
    if len(header) < 30 or header[:4] != b"RIFF" or header[8:16] != b"WEBPVP8X" or not header[20] & 0x02:
        raise RuntimeError(f"Not an animated WebP: {path.name}")
    return int.from_bytes(header[24:27], "little") + 1, int.from_bytes(header[27:30], "little") + 1


def dimensions(path: pathlib.Path) -> tuple[int, int]:
    result = subprocess.run(
        [
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "v:0",
            "-show_entries",
            "stream=width,height",
            "-of",
            "json",
            str(path),
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    stream = json.loads(result.stdout)["streams"][0]
    return stream["width"], stream["height"]


def pixels(path: pathlib.Path) -> bytes:
    width, height = dimensions(path)
    if width * height > 4_000_000:
        raise RuntimeError(f"Capture exceeds the 4-megapixel comparison bound: {path.name}")
    return subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-threads",
            "1",
            "-i",
            str(path),
            "-threads",
            "1",
            "-pix_fmt",
            "rgb24",
            "-f",
            "rawvideo",
            "-",
        ],
        check=True,
        capture_output=True,
    ).stdout


def status_bar_height(adb: str, serial: str) -> int:
    windows = adb_command(adb, serial, "shell", "dumpsys", "window", "displays")
    heights = {int(value) for value in re.findall(r"type=statusBars frame=\[0,0\]\[\d+,(\d+)\]", windows)}
    if len(heights) != 1:
        raise RuntimeError("Cannot determine one top SystemUI status-bar inset from the emulator")
    return heights.pop()


def compare(first: pathlib.Path, second: pathlib.Path, status_height: int) -> None:
    # SystemUI antialiasing can vary by 1–2 RGB levels between installations,
    # even with demo mode and animation scales fixed. Confine that allowance to
    # the measured OS inset; every hosted/native product pixel remains exact.
    for name in SCENARIOS:
        first_path, second_path = first / f"{name}.png", second / f"{name}.png"
        width, height = dimensions(first_path)
        if dimensions(second_path) != (width, height):
            raise RuntimeError(f"Android scene {name} dimensions changed")
        if not 0 < status_height < height // 4:
            raise RuntimeError(f"Implausible SystemUI inset: {status_height}px")
        actual, expected = pixels(first_path), pixels(second_path)
        boundary = width * status_height * 3
        if actual[boundary:] != expected[boundary:]:
            raise RuntimeError(f"Android scene {name} product pixels are not repeatable")
        changed = 0
        for index in range(0, boundary, 3):
            first_pixel, second_pixel = actual[index : index + 3], expected[index : index + 3]
            if first_pixel != second_pixel:
                changed += 1
                if (
                    max(abs(a - b) for a, b in zip(first_pixel, second_pixel, strict=True))
                    > STATUS_BAR_MAXIMUM_CHANNEL_DELTA
                ):
                    raise RuntimeError(f"Android scene {name} SystemUI changed meaningfully")
        if changed > width * status_height * STATUS_BAR_MAXIMUM_CHANGED_PIXEL_FRACTION:
            raise RuntimeError(f"Android scene {name} SystemUI changed across {changed} pixels")


def encode(source: pathlib.Path, output: pathlib.Path, name: str, appearance: str) -> None:
    destination = output / f"{name}-{appearance}.webp"
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-y",
            "-threads",
            "1",
            "-i",
            str(source / f"{name}.png"),
            "-threads",
            "1",
            "-lossless",
            "1",
            str(destination),
        ],
        check=True,
    )
    dimensions(destination)


def validate_android_images(directory: pathlib.Path, expected_files: frozenset[str] | None) -> None:
    """Verify the native scene inventory and decoded image dimensions."""
    validate_images(directory, expected_files, frozenset({".webp"}), dimensions)


def validate_previous_android_images(directory: pathlib.Path) -> None:
    """Retain intact historical captures even when the scene inventory changes."""
    validate_android_images(directory, None)


def validate_glasses_animations(directory: pathlib.Path, expected_files: frozenset[str] | None) -> None:
    """Verify the glasses animation inventory and each animated WebP canvas."""
    validate_images(directory, expected_files, frozenset({".webp"}), animated_webp_dimensions)


def validate_previous_glasses_animations(directory: pathlib.Path) -> None:
    """Retain intact historical animations even when the scene inventory changes."""
    validate_glasses_animations(directory, None)


def compare_glasses(first: pathlib.Path, second: pathlib.Path) -> None:
    """Require byte-identical animations: their frames and durations come from a virtual clock."""
    for name in GLASSES_FILES:
        if (first / name).read_bytes() != (second / name).read_bytes():
            raise RuntimeError(f"Glasses animation {name} is not repeatable")


def restore_emulator(adb: str, serial: str, settings: dict[str, dict[str, str]], night_mode: str) -> None:
    """Exit SystemUI demo and restore saved settings, attempting every step before reporting failures.

    A demo left active makes the next capture refuse to start.
    """
    demo_exit = ("shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "exit")
    steps = [
        ("exit SystemUI demo", demo_exit),
        ("restore system appearance", ("shell", "cmd", "uimode", "night", night_mode)),
    ]
    for namespace, values in settings.items():
        for key, value in values.items():
            command = ("delete", namespace, key) if value == "null" else ("put", namespace, key, value)
            steps.append((f"restore {namespace} {key}", ("shell", "settings", *command)))
    failures = []
    for name, arguments in steps:
        try:
            adb_command(adb, serial, *arguments)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            failures.append(f"{name}: {error}")
    if failures:
        raise RuntimeError("Emulator restoration incomplete; " + "; ".join(failures))


def main() -> int:
    argparse.ArgumentParser(description=__doc__).parse_args()
    for executable in ("ffmpeg", "ffprobe"):
        if shutil.which(executable) is None:
            raise RuntimeError(f"{executable} is required for Android screenshots")
    with publication_lock(ROOT, PUBLISHED, "capture"), publication_lock(ROOT, PUBLISHED_GLASSES, "capture"):
        return _capture()


def _capture() -> int:
    """Own selection, fixture/device mutations, publication and restoration under the run lock."""
    adb = adb_path()
    serial = selected_device_serial(adb)
    require_emulator(adb, serial)
    recover_images(ROOT, PUBLISHED, validate_previous_android_images)
    recover_images(ROOT, PUBLISHED_GLASSES, validate_previous_glasses_animations)
    # The animations need no emulator and are their own publication: a later scene failure keeps them.
    with tempfile.TemporaryDirectory(prefix="gomode-glasses-") as temporary:
        glasses_first, glasses_second = pathlib.Path(temporary) / "first", pathlib.Path(temporary) / "second"
        render_glasses(glasses_first)
        render_glasses(glasses_second)
        try:
            compare_glasses(glasses_first, glasses_second)
        except RuntimeError:
            if FAILURES.exists():
                shutil.rmtree(FAILURES)
            shutil.copytree(glasses_first, FAILURES / "glasses" / "first")
            shutil.copytree(glasses_second, FAILURES / "glasses" / "second")
            print(f"Failed glasses captures preserved at {FAILURES}", file=sys.stderr)
            raise
        publish_images(
            glasses_first,
            ROOT,
            PUBLISHED_GLASSES,
            lambda staged: validate_glasses_animations(staged, GLASSES_FILES),
            validate_previous_glasses_animations,
        )
    prepare_apks(adb, serial, False, False, False)
    demo_state, overlay_list = wait_for_capture_services(adb, serial)
    incompatible_overlays = {
        "[x] com.android.internal.emulation.pixel_6",
        "[x] com.android.systemui.emulation.pixel_6",
    }
    if incompatible_overlays.intersection(overlay_list.splitlines()):
        raise RuntimeError(
            "The legacy Pixel6 capture profile is incompatible; use the owned gomode_test_stock emulator"
        )
    overrides = (
        "animator_duration_scale",
        "transition_animation_scale",
        "window_animation_scale",
        "sysui_demo_allowed",
        "sysui_tuner_demo_on",
    )
    original_secure = {
        key: adb_command(adb, serial, "shell", "settings", "get", "secure", key)
        for key in ("icon_blacklist", "show_ime_with_hard_keyboard")
    }
    original = {key: adb_command(adb, serial, "shell", "settings", "get", "global", key) for key in overrides}
    if original["sysui_tuner_demo_on"] == "1" or "isInDemoMode=true" in demo_state:
        raise RuntimeError("Exit the emulator's existing SystemUI demo before capturing; its state is preserved")
    old_hidden = original_secure["icon_blacklist"]
    if old_hidden != "null" and re.fullmatch(r"[A-Za-z0-9_,]*", old_hidden) is None:
        raise RuntimeError("Unsupported SystemUI icon slot syntax; emulator settings are preserved")
    configuration = adb_command(adb, serial, "shell", "cmd", "activity", "get-config")
    if not re.search(r"^config: en-rUS-", configuration, re.MULTILINE):
        raise RuntimeError("Documentation captures require the en-US display locale; emulator settings are preserved")
    night_mode = adb_command(adb, serial, "shell", "cmd", "uimode", "night").removeprefix("Night mode: ")
    if night_mode not in ("auto", "custom_bedtime", "custom_schedule", "no", "yes"):
        raise RuntimeError(f"Could not read the emulator's system appearance: {night_mode}")
    started = time.monotonic()
    try:
        hidden = set() if old_hidden == "null" else set(old_hidden.split(","))
        hidden.update(("mobile", "satellite", "wifi"))
        hidden_icons = ",".join(sorted(hidden))
        with tempfile.TemporaryDirectory(prefix="gomode-captures-") as temporary:
            work = pathlib.Path(temporary)
            output = work / "published"
            output.mkdir()
            for key in overrides[:3]:
                adb_command(adb, serial, "shell", "settings", "put", "global", key, "0")
            # The instrumentation enables and enters the profile after shell and
            # SystemUI readiness, and reapplies it per scene. Cold test initialization
            # can reset demo_allowed before the first Activity becomes visible.
            for appearance, night in APPEARANCES.items():
                adb_command(adb, serial, "shell", "cmd", "uimode", "night", night)
                first, second = work / appearance / "first", work / appearance / "second"
                render(first, serial, adb, hidden_icons)
                status_height = status_bar_height(adb, serial)
                if status_height != STATUS_BAR_HEIGHT_PX:
                    raise RuntimeError(
                        f"Measured SystemUI inset {status_height}px disagrees with the {STATUS_BAR_HEIGHT_PX}px profile"
                    )
                render(second, serial, adb, hidden_icons)
                try:
                    compare(first, second, status_height)
                except RuntimeError:
                    if FAILURES.exists():
                        shutil.rmtree(FAILURES)
                    shutil.copytree(first, FAILURES / appearance / "first")
                    shutil.copytree(second, FAILURES / appearance / "second")
                    print(f"Failed {appearance} captures preserved at {FAILURES}", file=sys.stderr)
                    raise
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
                    encodings = [executor.submit(encode, first, output, name, appearance) for name in SCENARIOS]
                    for encoding in encodings:
                        encoding.result()
            publish_images(
                output,
                ROOT,
                PUBLISHED,
                lambda staged: validate_android_images(staged, EXPECTED_FILES),
                validate_previous_android_images,
            )
    finally:
        restore_emulator(adb, serial, {"secure": original_secure, "global": original}, night_mode)
    print(f"Android screenshots update completed in {time.monotonic() - started:.2f}s")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        print_failure(error)
        sys.exit(1)
