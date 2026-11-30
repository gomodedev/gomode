#!/usr/bin/env python3
"""Decide whether a CI candidate needs Android checks."""

import os
import re
import subprocess
import sys
from pathlib import Path

from android_paths import PATHSPECS

STABLE_TAG = re.compile(r"v(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}")


def previous_release() -> str | None:
    """Find the highest reachable published version, or run Android if uncertain."""
    if subprocess.check_output(["git", "rev-parse", "--is-shallow-repository"], text=True).strip() != "false":
        return None
    releases = subprocess.run(
        [
            "gh",
            "api",
            "--paginate",
            f"repos/{os.environ['GITHUB_REPOSITORY']}/releases?per_page=100",
            "--jq",
            ".[] | select(.draft == false) | .tag_name",
        ],
        stdout=subprocess.PIPE,
        text=True,
        check=False,
    )
    if releases.returncode != 0:
        return None
    published = set(releases.stdout.splitlines())
    tags = subprocess.check_output(["git", "tag", "--list", "--sort=-version:refname"], text=True).splitlines()
    if not published.issubset(tags):
        return None
    for tag in tags:
        if tag not in published:
            continue
        ref = f"refs/tags/{tag}"
        ancestry = subprocess.run(["git", "merge-base", "--is-ancestor", ref, "HEAD"], check=False)
        if ancestry.returncode == 1:
            continue
        # Stable versions sort numerically. Run Android when a prerelease
        # could outrank the stable tag or when the history cannot be read.
        if ancestry.returncode or not STABLE_TAG.fullmatch(tag):
            return None
        return ref
    return None


def android_required(base: str | None) -> bool:
    """Compare the tree under test with the release or PR base."""
    if not base:
        print("Running Android checks because no usable comparison base was found.")
        return True
    print(f"Comparing Android inputs with {base}.")
    result = subprocess.run(["git", "diff", "--quiet", base, "HEAD", "--", *PATHSPECS], check=False)
    if result.returncode not in (0, 1):
        result.check_returncode()
    return result.returncode == 1


def main() -> int:
    event = os.environ["GITHUB_EVENT_NAME"]
    if event == "push":
        base = previous_release()
    else:
        base = os.environ["PR_BASE"]
        if base and subprocess.run(["git", "merge-base", "--is-ancestor", base, "HEAD"], check=False).returncode:
            base = None
    required = "true" if android_required(base) else "false"
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        print(f"required={required}", file=output)
    return 0


if __name__ == "__main__":
    sys.exit(main())
