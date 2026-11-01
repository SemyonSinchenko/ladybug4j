#!/usr/bin/env python3
"""Obtain the native lbug CLI binary for fixture generation.

Prefers the released binary published at the pinned tag (see AGENTS.md,
"Native oracle binaries"); verifies the extracted binary reports exactly the
pinned version, and records the asset URL and SHA-256. Falls back to building
the pinned source worktree only when no release asset fits. Every step runs
under an explicit timeout.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import platform
import shutil
import subprocess
import sys
import tarfile
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
EXPECTED_VERSION_OUTPUT = "Lbug 0.22.1"
EXPECTED_TAG = "v0.22.1"
DOWNLOAD_TIMEOUT_S = 300
BUILD_TIMEOUT_S = 3600
VERSION_TIMEOUT_S = 30

# Release asset per supported fixture platform.
RELEASE_ASSETS = {
    ("linux", "x86_64"): (
        "lbug_cli-linux-x86_64.tar.gz",
        "554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050",
    ),
}


def detect_platform() -> tuple[str, str]:
    system = platform.system().lower()
    machine = platform.machine().lower()
    if machine in ("amd64", "x86_64"):
        machine = "x86_64"
    if machine in ("arm64", "aarch64"):
        machine = "aarch64"
    return system, machine


def elf_metadata(binary: Path) -> dict[str, str]:
    """Read compiler/ABI notes from the release ELF when binutils is available."""
    try:
        header = subprocess.run(
            ["readelf", "-h", str(binary)], capture_output=True, text=True, timeout=30, check=True
        ).stdout
        comments = subprocess.run(
            ["readelf", "-p", ".comment", str(binary)],
            capture_output=True,
            text=True,
            timeout=30,
            check=True,
        ).stdout
        compiler = "; ".join(
            line.split("]", 1)[1].strip()
            for line in comments.splitlines()
            if "]" in line and "GCC:" in line
        )
        abi_lines = []
        for key in ("Class:", "Data:", "Machine:"):
            value = next(
                (line.split(":", 1)[1].strip() for line in header.splitlines() if key in line),
                "unknown",
            )
            abi_lines.append(value)
        return {"compiler": compiler or "unknown", "binary-abi": ", ".join(abi_lines)}
    except (FileNotFoundError, subprocess.SubprocessError):
        return {"compiler": "unknown", "binary-abi": "unknown"}


def verify_version(binary: Path) -> str:
    out = subprocess.run(
        [str(binary), "-v"], capture_output=True, text=True, timeout=VERSION_TIMEOUT_S
    )
    version = out.stdout.strip()
    if out.returncode != 0 or version != EXPECTED_VERSION_OUTPUT:
        raise RuntimeError(
            f"binary reports {version!r} (exit {out.returncode}), expected {EXPECTED_VERSION_OUTPUT!r}"
        )
    return version


def from_release(cache: Path) -> dict:
    system, machine = detect_platform()
    release = RELEASE_ASSETS.get((system, machine))
    if release is None:
        raise RuntimeError(f"no pinned release asset for {system}/{machine}")
    asset, expected_sha256 = release
    url = f"https://github.com/LadybugDB/ladybug/releases/download/{EXPECTED_TAG}/{asset}"
    release_dir = cache / "release" / EXPECTED_TAG
    target_dir = release_dir / "cli"
    target_dir.mkdir(parents=True, exist_ok=True)
    tgz = release_dir / asset
    if not tgz.is_file():
        req = urllib.request.Request(url, headers={"User-Agent": "ladybug4j"})
        with urllib.request.urlopen(req, timeout=DOWNLOAD_TIMEOUT_S) as response:
            data = response.read()
        tgz.write_bytes(data)
    payload = tgz.read_bytes()
    sha256 = hashlib.sha256(payload).hexdigest()
    if sha256 != expected_sha256:
        raise RuntimeError(
            f"release asset checksum {sha256} does not match pinned {expected_sha256}"
        )
    with tarfile.open(tgz) as archive:
        archive.extractall(target_dir, filter="data")
    binary = target_dir / "lbug"
    if not binary.is_file():
        raise RuntimeError(f"release archive missing the lbug binary: {asset}")
    binary.chmod(0o755)
    version = verify_version(binary)
    return {
        "source": "release",
        "binary": str(binary),
        "version-output": version,
        "asset-url": url,
        "asset-sha256": sha256,
        **elf_metadata(binary),
    }


def verify_source(src: Path) -> None:
    result = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=src, capture_output=True, text=True, timeout=30
    )
    commit = result.stdout.strip()
    if result.returncode != 0 or commit != "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928":
        raise RuntimeError(
            f"source checkout is {commit or 'not a git checkout'}, expected the v0.22.1 commit"
        )


def from_source(src: Path, cache: Path, jobs: int) -> dict:
    verify_source(src)
    build_dir = cache / "build"
    build_dir.mkdir(parents=True, exist_ok=True)
    configure = subprocess.run(
        [
            "cmake", "-S", str(src), "-B", str(build_dir),
            "-DCMAKE_BUILD_TYPE=Release",
            "-DBUILD_TESTS=OFF", "-DBUILD_BENCHMARK=OFF",
            "-DENABLE_LTO=OFF", "-DENABLE_WERROR=OFF",
        ],
        capture_output=True, text=True, timeout=BUILD_TIMEOUT_S,
    )
    if configure.returncode != 0:
        raise RuntimeError(f"cmake configure failed: {configure.stderr[-800:]}")
    build = subprocess.run(
        ["cmake", "--build", str(build_dir), "--target", "lbug_shell", "-j", str(jobs)],
        capture_output=True, text=True, timeout=BUILD_TIMEOUT_S,
    )
    if build.returncode != 0:
        raise RuntimeError(f"cmake build failed: {build.stderr[-800:]}")
    binary = build_dir / "tools" / "shell" / "lbug"
    if not binary.is_file():
        raise RuntimeError(f"expected binary not found at {binary}")
    version = verify_version(binary)
    def first_line(command: str) -> str:
        try:
            out = subprocess.run(command.split(), capture_output=True, text=True, timeout=30)
            return (out.stdout or out.stderr).strip().splitlines()[0]
        except Exception:
            return "unknown"
    return {
        "source": "source-build",
        "binary": str(binary),
        "version-output": version,
        "cmake": first_line("cmake --version"),
        "compiler": first_line("cc --version"),
        "binary-abi": elf_metadata(binary)["binary-abi"],
        "build-type": "Release",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--src", default=None,
        help="pinned ladybug source worktree; required only for the source fallback",
    )
    parser.add_argument("--cache-dir", default=str(REPO / ".build-cache"))
    parser.add_argument("--jobs", type=int, default=8)
    parser.add_argument(
        "--force-source", action="store_true",
        help="skip the release asset and build the pinned worktree",
    )
    args = parser.parse_args()

    cache = Path(args.cache_dir).resolve()
    cache.mkdir(parents=True, exist_ok=True)
    source = Path(args.src).resolve() if args.src else cache / f"src-{EXPECTED_TAG}"

    try:
        if args.force_source:
            raise RuntimeError("release assets skipped by --force-source")
        summary = from_release(cache)
    except Exception as release_error:
        print(f"note: release binary unavailable ({release_error}); building from source", flush=True)
        try:
            if not source.is_dir():
                fetch = subprocess.run(
                    [
                        sys.executable,
                        str(Path(__file__).with_name("fetch_ladybug.py")),
                        "--cache-dir",
                        str(cache),
                    ],
                    capture_output=True,
                    text=True,
                    timeout=900,
                )
                if fetch.returncode != 0:
                    raise RuntimeError(f"source fetch failed: {fetch.stderr.strip()}")
            summary = from_source(source, cache, args.jobs)
        except Exception as source_error:
            print(f"error: source build failed: {source_error}", file=sys.stderr)
            return 1

    canonical_dir = cache / "native" / "cli"
    canonical_dir.mkdir(parents=True, exist_ok=True)
    canonical_binary = canonical_dir / "lbug"
    shutil.copy2(Path(summary["binary"]), canonical_binary)
    canonical_binary.chmod(0o755)
    summary["binary"] = str(canonical_binary)
    summary["native-tag"] = EXPECTED_TAG
    metadata = cache / "native" / "metadata.json"
    metadata.write_text(json.dumps(summary, indent=2) + "\n")

    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
