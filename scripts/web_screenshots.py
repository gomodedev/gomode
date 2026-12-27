#!/usr/bin/env python3
"""Capture the browser voice references from the controlled preview and publish them as lossless WebP.

The runner serves e2e/voice-preview with scripts/voice_preview.mjs, drives Chrome
through agent-browser, and replaces the web-*.webp references in
e2e/screenshots/voice. The Android references in that directory
come from instrumented tests and stay untouched. e2e/voice-preview/README.md
describes what each reference shows. Run through `make screenshots-update`.
"""

import argparse
import contextlib
import os
import pathlib
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from collections.abc import Callable, Iterator

from screenshot_publish import dimensions, encode_lossless_webp, publication_lock, validate_images

ROOT = pathlib.Path(__file__).resolve().parent.parent
PUBLISHED = ROOT / "e2e" / "screenshots" / "voice"
PREVIEW = "http://127.0.0.1:4179/"
MICROPHONE_DENIED = ROOT / "e2e" / "voice-preview" / "microphone-denied.js"
OVERLAY = '[role="region"][aria-label="Voice assistant"]'
SCENES = (
    "web-desktop",
    "web-desktop-hidden",
    "web-desktop-idle",
    "web-desktop-settings",
    "web-microphone-denied",
    "web-mobile",
    "web-mobile-connecting",
    "web-mobile-hidden",
    "web-mobile-idle",
    "web-settings",
)
EXPECTED_FILES = frozenset(f"{name}.webp" for name in SCENES)
# Transitions and layout settle within this; shorter waits clipped the settings panel's right side.
SETTLE_MS = "1000"

Browser = Callable[..., None]
Shot = Callable[[str, str | None], None]


def overlay(browser: Browser, shot: Shot) -> None:
    """The active, hidden, and idle overlay at the mobile and desktop reference sizes."""
    for prefix, width, height in (("web-mobile", 390, 844), ("web-desktop", 1440, 900)):
        # Reload at the target viewport so the initial transcript position matches the reference.
        browser("set", "viewport", str(width), str(height))
        browser("reload")
        shot(prefix, None)
        browser("click", '[aria-label="Hide transcript"]')
        shot(f"{prefix}-hidden", None)
        browser("click", '[aria-label="End voice session"]')
        shot(f"{prefix}-idle", None)


def microphone_denied(browser: Browser, shot: Shot) -> None:
    """The permission hint after a real click on the Enable microphone start control."""
    browser("set", "viewport", "320", "740")
    browser("reload")
    browser("click", '[aria-label="End voice session"]')
    browser("click", '[aria-label="Enable microphone"]')
    shot("web-microphone-denied", None)


def settings(browser: Browser, shot: Shot) -> None:
    """Voice settings at Android's 411 dp width and 1.75 density, then at a desktop width.

    The settings stop 4rem short of half the viewport height, so the tall viewports
    show the whole Voice and Display sections and Credits.
    """
    browser("set", "viewport", "411", "2200", "1.75")
    browser("reload")
    browser("click", '[aria-label="Voice settings"]')
    browser("click", '[role="radiogroup"]:has(input[value="model:kitten-mini"]) input[value="browser"]')
    browser("eval", "document.activeElement.blur()")
    shot("web-settings", OVERLAY)
    browser("set", "viewport", "1280", "1700")
    shot("web-desktop-settings", OVERLAY)


def connecting(browser: Browser, shot: Shot) -> None:
    """A connection step with the gateway's own startup text on the detail line below it."""
    browser("set", "viewport", "390", "844")
    browser("reload")
    shot("web-mobile-connecting", None)


# Each flow: its preview query, an optional init script, and its steps.
FLOWS: tuple[tuple[str, pathlib.Path | None, Callable[[Browser, Shot], None]], ...] = (
    ("", None, overlay),
    ("", MICROPHONE_DENIED, microphone_denied),
    ("?state=idle", None, settings),
    ("?state=connecting", None, connecting),
)


@contextlib.contextmanager
def preview() -> Iterator[None]:
    """Serve the preview for the duration; refuse a server another process already runs."""
    with contextlib.suppress(urllib.error.URLError, ConnectionError):
        urllib.request.urlopen(PREVIEW, timeout=1).close()
        raise RuntimeError(f"Another process serves {PREVIEW}; stop it first")
    process = subprocess.Popen(["node", "scripts/voice_preview.mjs"], cwd=ROOT, start_new_session=True)
    try:
        deadline = time.monotonic() + 120
        while True:
            if process.poll() is not None:
                raise RuntimeError("The voice preview server exited during startup")
            try:
                urllib.request.urlopen(PREVIEW, timeout=1).close()
                break
            except (urllib.error.URLError, ConnectionError):
                if time.monotonic() > deadline:
                    raise RuntimeError("The voice preview server did not start") from None
                time.sleep(0.2)
        yield
    finally:
        with contextlib.suppress(ProcessLookupError):
            os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=10)


def capture(directory: pathlib.Path, session_prefix: str) -> None:
    """Run every flow in its own isolated browser session, writing <scene>.png files."""
    directory.mkdir(parents=True)
    for index, (query, init_script, flow) in enumerate(FLOWS):
        session = f"{session_prefix}-{index}"

        def browser(*arguments: str, session: str = session) -> None:
            subprocess.run(["agent-browser", "--session", session, *arguments], check=True, stdout=subprocess.DEVNULL)

        def shot(name: str, selector: str | None, browser: Browser = browser) -> None:
            # A pointer left over a control would show its hover state.
            browser("mouse", "move", "0", "0")
            browser("wait", SETTLE_MS)
            target = [] if selector is None else [selector]
            browser("screenshot", *target, str(directory / f"{name}.png"))

        opening = [] if init_script is None else ["--init-script", str(init_script)]
        try:
            browser(*opening, "open", PREVIEW + query)
            # An earlier session's saved language or setup must not leak into the capture.
            browser("eval", "localStorage.clear()")
            flow(browser, shot)
        finally:
            # A close failure must not hide the flow's own error.
            subprocess.run(["agent-browser", "--session", session, "close"], check=False, stdout=subprocess.DEVNULL)
    actual = {path.stem for path in directory.glob("*.png")}
    if actual != set(SCENES):
        raise RuntimeError(f"Incomplete web capture: expected {sorted(SCENES)}, received {sorted(actual)}")


def publish(source: pathlib.Path) -> None:
    """Replace each web reference; the directory also holds Android references this runner does not own."""
    validate_images(source, EXPECTED_FILES, frozenset({".webp"}), dimensions)
    with publication_lock(ROOT, PUBLISHED, "publish"):
        for name in sorted(EXPECTED_FILES):
            staged = PUBLISHED / f".{name}.incoming"
            shutil.copyfile(source / name, staged)
            staged.replace(PUBLISHED / name)


def main() -> int:
    argparse.ArgumentParser(description=__doc__).parse_args()
    for executable in ("agent-browser", "ffmpeg", "ffprobe", "node"):
        if shutil.which(executable) is None:
            raise RuntimeError(f"{executable} is required for web screenshots")
    started = time.monotonic()
    with publication_lock(ROOT, PUBLISHED, "capture"), tempfile.TemporaryDirectory(prefix="gomode-web-") as temporary:
        work = pathlib.Path(temporary)
        captured, output = work / "captured", work / "published"
        with preview():
            capture(captured, f"gomode-web-{os.getpid()}")
        output.mkdir()
        for name in SCENES:
            encode_lossless_webp(captured / f"{name}.png", output / f"{name}.webp")
        publish(output)
    print(f"Web screenshots update completed in {time.monotonic() - started:.2f}s")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(1)
