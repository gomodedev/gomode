#!/usr/bin/env python3
"""Install and launch the release or debug Go Mode APK on a selected Android device."""

import os
import subprocess
import sys

from android_devices import adb_path, claim_device, ready_device_serials


def main() -> int:
    build = sys.argv[1] if len(sys.argv) > 1 else "release"
    if build not in ("release", "debug"):
        raise RuntimeError(f"Unknown build: {build}")
    adb = adb_path()
    ready = ready_device_serials(adb)
    requested = os.environ.get("ANDROID_SERIAL")
    if requested:
        if requested not in ready:
            raise RuntimeError(f"ANDROID_SERIAL device is not ready: {requested}")
        ready = [requested]
    if not ready:
        raise RuntimeError("No ready Android device found")

    apk = f"android/gomode/build/outputs/apk/{build}/gomode-{build}.apk"
    for serial in ready:
        claim_device(serial)
        print(f"Installing the Go Mode {build} build on {serial}", flush=True)
        subprocess.run([adb, "-s", serial, "install", "-r", apk], check=True)
        subprocess.run(
            [
                adb,
                "-s",
                serial,
                "shell",
                "am",
                "start",
                # As the icon does. Without them, this adds a second screen over a task that the icon started.
                "-a",
                "android.intent.action.MAIN",
                "-c",
                "android.intent.category.LAUNCHER",
                "-n",
                "com.fghbuild.gomode/.MainActivity",
            ],
            check=True,
        )
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, subprocess.CalledProcessError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
