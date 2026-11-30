#!/usr/bin/env python3
"""Define the Android input pathspecs shared by local checks and CI."""

import sys

PATHSPECS = tuple(
    f":(glob){pattern}"
    for pattern in (
        ".editorconfig",
        ".github/workflows/android.yml",
        ".github/workflows/ci.yml",
        "Makefile",
        "android/**",
        "e2e/**",
        "internal/cmd/android-voice-fixture/**",
        "internal/voicetest/**",
        "pyproject.toml",
        "scripts/android*",
        "scripts/halo_emulator_bridge.py*",
        "scripts/run-concurrently.sh",
        "sdk/**",
        "uv.lock",
        "web/assets/**",
        "web/testdata/**",
    )
)


def main() -> int:
    print(*PATHSPECS, sep="\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
