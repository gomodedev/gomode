#!/usr/bin/env python3
"""Render the product tour into a directory, in light and dark, from the Go Mode app on a running emulator.

The app hosts the demo servers of the sibling caic and mddb checkouts, and one call spans both. e2e/tour/story.ts holds
the story; its spoken lines are scripted, and everything else is the real app, the real servers, and their real tools.
Each theme is H.264 and AV1 HLS video with a poster, or a draft. Start the emulator with `make android-start-emulator`.
"""

import argparse
import contextlib
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from collections.abc import Iterator

from android_devices import adb_path, claim_device, print_failure, selected_device_serial, unlock_screen
from android_e2e import APP_PACKAGE, gateway_fixture, gradle, require_emulator, stop_process_group
from android_screenshots import adb_command, restore_emulator

ROOT = pathlib.Path(__file__).resolve().parent.parent
APK = ROOT / "android/gomode/build/outputs/apk/debug/gomode-debug.apk"
# Each theme maps to the `cmd uimode night` value that selects it.
THEMES = {"light": "no", "dark": "yes"}
STATUS_BAR = (
    "enter",
    "clock -e hhmm 0930",
    "battery -e level 100 -e plugged false",
    "network -e wifi show -e level 4 -e fully true -e mobile hide",
)
# Label the color space, which a player would otherwise have to guess.
COLOR_FILTER = (
    "scale=out_color_matrix=bt709:out_range=tv,format=yuv420p,"
    "setparams=color_primaries=bt709:color_trc=bt709:colorspace=bt709:range=tv"
)
# Cloudflare's static assets serve no byte ranges. Without them, Safari does not play an MP4 file and Chrome cannot
# seek in one, but both fetch whole HLS segments. Safari gets H.264 because it plays AV1 only on hardware that decodes
# it. Other browsers get the smaller AV1; the website plays it through hls.js in browsers without HLS, such as Firefox.
# lp=4 halves the memory of the AV1 encoder, to about 3 GB, at the same speed and size.
ENCODERS = {
    "h264.m3u8": ("-c:v", "libx264", "-crf", "28", "-preset", "slow", "-tune", "animation"),
    "av1.m3u8": ("-c:v", "libsvtav1", "-crf", "45", "-preset", "4", "-g", "180", "-svtav1-params", "lp=4"),
}
DRAFT_ENCODERS = {"draft.mp4": ("-c:v", "libx264", "-crf", "23", "-preset", "ultrafast")}


def encode(frames: pathlib.Path, output: pathlib.Path, frame_rate: int, encoder: tuple[str, ...]) -> None:
    """Encode the numbered frames as a silent video, in the container that the output's extension names."""
    container: tuple[str, ...] = ()
    if output.suffix == ".m3u8":
        container = (
            *("-hls_playlist_type", "vod", "-hls_time", "6", "-hls_segment_type", "fmp4"),
            *("-hls_fmp4_init_filename", f"{output.stem}-init.mp4"),
            *("-hls_segment_filename", str(output.with_name(f"{output.stem}-%d.m4s"))),
        )
    subprocess.run(
        [
            *("ffmpeg", "-v", "error", "-framerate", str(frame_rate), "-i", str(frames / "frame-%05d.png")),
            *("-vf", COLOR_FILTER, *encoder, *container, str(output)),
        ],
        check=True,
    )


@contextlib.contextmanager
def demo_server(checkout: pathlib.Path, log: pathlib.Path, arguments: list[str]) -> Iterator[str]:
    """Run the checkout's fake-data server and yield its URL."""
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        address = f"127.0.0.1:{probe.getsockname()[1]}"
    command = ["uv", "run", "--locked", "python", "scripts/run-dev.py", "--fake", "--http", address, *arguments]
    # caic's documentation mode names realistic models; mddb ignores it.
    environment = {**os.environ, "CAIC_E2E_VISUALS": "1"}
    environment.pop("VIRTUAL_ENV", None)
    with log.open("wb") as output:
        process = subprocess.Popen(
            command, cwd=checkout, env=environment, stdout=output, stderr=subprocess.STDOUT, start_new_session=True
        )
    try:
        deadline = time.monotonic() + 180
        while True:
            try:
                urllib.request.urlopen(f"http://{address}/.well-known/gomode.json", timeout=5).close()
                break
            except (urllib.error.URLError, TimeoutError):
                if process.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError(f"{checkout.name} did not start:\n{log.read_text()[-2000:]}") from None
                time.sleep(0.2)
        yield f"http://{address}"
    finally:
        stop_process_group(process)


def prepare_app(adb: str, serial: str, night: str) -> None:
    """Open the app as after a first install, with its permissions granted and a fixed status bar."""
    adb_command(adb, serial, "shell", "pm", "clear", APP_PACKAGE)
    for permission in ("ACCESS_LOCAL_NETWORK", "BLUETOOTH_CONNECT", "POST_NOTIFICATIONS", "RECORD_AUDIO"):
        adb_command(adb, serial, "shell", "pm", "grant", APP_PACKAGE, f"android.permission.{permission}")
    adb_command(adb, serial, "shell", "cmd", "uimode", "night", night)
    unlock_screen(adb, serial)
    for command in STATUS_BAR:
        broadcast = f"am broadcast -a com.android.systemui.demo -e command {command}"
        adb_command(adb, serial, "shell", broadcast)
    adb_command(adb, serial, "shell", "am", "start", "-W", "-n", f"{APP_PACKAGE}/.MainActivity")


def render(adb: str, serial: str, work: pathlib.Path, frame_rate: int, draft: bool) -> None:
    """Write each theme's frames to work/<theme>."""
    setting = ("shell", "settings", "get", "global", "sysui_demo_allowed")
    original = {"global": {"sysui_demo_allowed": adb_command(adb, serial, *setting)}}
    night = adb_command(adb, serial, "shell", "cmd", "uimode", "night").removeprefix("Night mode: ")
    try:
        adb_command(adb, serial, "shell", "settings", "put", "global", "sysui_demo_allowed", "1")
        with gateway_fixture(work, None) as (gateway, _):
            for theme, value in THEMES.items():
                data = work / f"mddb-{theme}"
                data.mkdir()
                with (
                    demo_server(ROOT.parent / "caic", work / f"caic-{theme}.log", []) as caic,
                    demo_server(ROOT.parent / "mddb", work / f"mddb-{theme}.log", ["--data-dir", str(data)]) as mddb,
                ):
                    prepare_app(adb, serial, value)
                    subprocess.run(
                        ["pnpm", "exec", "node", "e2e/tour/story.ts", "--adb", adb, "--serial", serial]
                        + ["--caic", caic, "--mddb", mddb, "--media", f"127.0.0.1:{gateway}", "--theme", theme]
                        + ["--frame-rate", str(frame_rate), "--directory", str(work / theme)]
                        + (["--draft"] if draft else []),
                        cwd=ROOT,
                        check=True,
                    )
    finally:
        # First, since it attempts every step: a demo left active makes the next capture refuse to start.
        restore_emulator(adb, serial, original, night)
        adb_command(adb, serial, "shell", "am", "force-stop", APP_PACKAGE)
        for direction in ("reverse", "forward"):
            adb_command(adb, serial, direction, "--remove-all")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("directory", type=pathlib.Path, help="existing directory that receives the files")
    parser.add_argument("--draft", action="store_true", help="render only small previews, tour-*-draft.mp4")
    args = parser.parse_args()
    if not args.directory.is_dir():
        parser.error(f"not a directory: {args.directory}")
    if shutil.which("ffmpeg") is None:
        raise RuntimeError("ffmpeg is required")
    subprocess.run(["pnpm", "exec", "playwright", "install", "chromium-headless-shell"], cwd=ROOT, check=True)
    adb = adb_path()
    serial = selected_device_serial(adb)
    claim_device(serial)
    require_emulator(adb, serial)
    gradle([":gomode:assembleDebug"], False)
    subprocess.run([adb, "-s", serial, "install", "-r", "-t", str(APK)], check=True)
    encoders, frame_rate = (DRAFT_ENCODERS, 15) if args.draft else (ENCODERS, 30)
    with tempfile.TemporaryDirectory(prefix="gomode-tour-") as temporary:
        work = pathlib.Path(temporary)
        output = work / "videos"
        output.mkdir()
        render(adb, serial, work, frame_rate, args.draft)
        # One at a time: each encoder takes gigabytes of memory.
        for theme in THEMES:
            for suffix, encoder in encoders.items():
                encode(work / theme, output / f"tour-{theme}-{suffix}", frame_rate, encoder)
            if not args.draft:
                subprocess.run(
                    ["ffmpeg", "-v", "error", "-i", str(work / theme / "frame-00000.png"), "-lossless", "1"]
                    + [str(output / f"tour-{theme}-poster.webp")],
                    check=True,
                )
        if not args.draft:
            # A shorter tour has fewer HLS segments; the website would keep serving the extra ones.
            for segment in args.directory.glob("tour-*.m4s"):
                segment.unlink()
        for path in sorted(output.iterdir()):
            shutil.copyfile(path, args.directory / path.name)
            print(f"{args.directory / path.name}: {path.stat().st_size // 1024} KiB")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
        print_failure(error)
        sys.exit(1)
