#!/usr/bin/env python3
# Copyright 2026 Marc-Antoine Ruel. All rights reserved.
# Use of this source code is governed under the Apache License, Version 2.0
# that can be found in the LICENSE file.

"""Build six checksummed standalone voice gateway archives from a selected commit."""

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Self


@dataclass(frozen=True)
class BuildStamp:
    version: str
    revision: str
    modified: str

    @classmethod
    def from_json(cls, data: bytes) -> Self:
        info = json.loads(data)
        settings = {s["Key"]: s["Value"] for s in info["Settings"]}
        return cls(info["Main"]["Version"], settings["vcs.revision"], settings["vcs.modified"])


def archive(path: Path, files: list[Path], binary: Path, timestamp: int) -> None:
    members = [(file, 0o644) for file in files] + [(binary, 0o755)]
    for file, _ in members:
        if not stat.S_ISREG(file.lstat().st_mode):
            raise ValueError(f"archive member must be a regular file: {file}")
    if path.suffix == ".zip":
        with zipfile.ZipFile(path, "x") as dest:
            for file, mode in members:
                info = zipfile.ZipInfo(file.name, time.gmtime(timestamp)[:6])
                info.create_system = 3  # Unix permissions in the archive.
                info.external_attr = (stat.S_IFREG | mode) << 16
                info.compress_type = zipfile.ZIP_DEFLATED
                with file.open("rb") as src, dest.open(info, "w") as out:
                    shutil.copyfileobj(src, out)
        return
    with (
        path.open("xb") as raw,
        gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=timestamp) as gz,
        tarfile.open(fileobj=gz, mode="w|") as tar,
    ):
        for file, mode in members:
            member = tarfile.TarInfo(file.name)
            member.mode = mode
            member.size = file.stat().st_size
            member.mtime = timestamp
            with file.open("rb") as src:
                tar.addfile(member, src)


def package(version: str, commit: str, output: Path) -> None:
    if not re.fullmatch("[0-9a-f]{40}", commit):
        raise ValueError("commit must be a full SHA")
    if output.exists():
        raise FileExistsError(f"output directory already exists: {output}")
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        work = Path(tmp).resolve()
        src = work / "src"
        # Tag only this private clone so Go embeds the proposed version before publication.
        subprocess.run(["git", "clone", "--quiet", "--no-checkout", "--no-tags", ".", src], check=True)
        subprocess.run(["git", "checkout", "--quiet", "--detach", commit], cwd=src, check=True)
        subprocess.run(["git", "tag", "--no-sign", "--", version, "HEAD"], cwd=src, check=True)
        timestamp = int(subprocess.check_output(["git", "show", "-s", "--format=%ct", "HEAD"], cwd=src))
        contrib = src / "contrib"
        assets = work / "archives"
        assets.mkdir()
        checksums = []
        for goos in ("darwin", "linux", "windows"):
            files = [src / "LICENSE", contrib / "config.toml", contrib / "voice-gateway.env"]
            if goos != "windows":
                files.append(contrib / ("voice-gateway.plist" if goos == "darwin" else "voice-gateway.service"))
            binary = work / ("voice-gateway.exe" if goos == "windows" else "voice-gateway")
            # Windows scheduled tasks must start without opening a console.
            ldflags = "-s -w -H=windowsgui" if goos == "windows" else "-s -w"
            for arch in ("amd64", "arm64"):
                # Keep the installer binaries compatible with baseline CPUs even when
                # a developer's shell or saved Go settings tune local builds.
                env = dict(
                    os.environ,
                    GOENV="off",
                    GOFLAGS="",
                    GOWORK="off",
                    GOEXPERIMENT="",
                    GOFIPS140="off",
                    CGO_ENABLED="0",
                    GOOS=goos,
                    GOARCH=arch,
                    GOAMD64="v1",
                    GOARM64="v8.0",
                )
                subprocess.run(
                    [
                        "go",
                        "build",
                        "-mod=readonly",
                        "-trimpath",
                        "-buildvcs=true",
                        f"-ldflags={ldflags}",
                        "-o",
                        binary,
                        "./cmd/voice-gateway",
                    ],
                    cwd=src,
                    env=env,
                    check=True,
                )
                metadata = subprocess.check_output(["go", "version", "-m", "-json", binary], cwd=src, env=env)
                if BuildStamp.from_json(metadata) != BuildStamp(version, commit, "false"):
                    raise ValueError(f"{binary.name} does not embed the selected version and clean commit")
                ext = "zip" if goos == "windows" else "tar.gz"
                path = assets / f"voice-gateway_{goos}_{arch}.{ext}"
                archive(path, files, binary, timestamp)
                with path.open("rb") as f:
                    checksums.append(f"{hashlib.file_digest(f, 'sha256').hexdigest()}  {path.name}\n")
        (assets / "checksums.txt").write_text("".join(checksums), encoding="ascii", newline="\n")
        assets.rename(output)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="release version tag (vX.Y.Z)")
    parser.add_argument("commit", help="full commit SHA")
    parser.add_argument("output", type=Path, help="new directory for the archives and checksums.txt")
    args = parser.parse_args()
    package(args.version, args.commit, args.output)


if __name__ == "__main__":
    sys.exit(main())
