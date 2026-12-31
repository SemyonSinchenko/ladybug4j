#!/usr/bin/env python3
"""Pin every binary file in the git index to its SHA-256 in binary-files.sha256.

A file is binary as git sees it: `git diff --numstat` reports it with "-" counts (a NUL byte
in its first 8,000 bytes, or a `-diff` attribute). The list uses the `sha256sum` format
("<sha256>  <path>", sorted by path), so `sha256sum -c binary-files.sha256` also checks a
checkout. Checksums are taken from the staged blobs, so a pre-commit run checks exactly what
is about to be committed.

    python3 tools/check_binary_files.py            # check (pre-commit hook, CI, make check-binary-files)
    python3 tools/check_binary_files.py --update   # rewrite the list (make binary-files)
"""

from __future__ import annotations

import argparse
import hashlib
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
LIST = REPO / "binary-files.sha256"
# git's empty tree: diffing the index against it lists every staged file once.
EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
TIMEOUT_SECONDS = 300


def git(*args: str, data: bytes | None = None) -> bytes:
    return subprocess.run(
        ["git", "-C", str(REPO), *args],
        input=data,
        check=True,
        capture_output=True,
        timeout=TIMEOUT_SECONDS,
    ).stdout


def staged_binaries() -> list[str]:
    paths = []
    for record in git("diff", "--cached", "--numstat", "-z", "--no-renames", EMPTY_TREE).split(b"\0"):
        if not record:
            continue
        added, deleted, path = record.split(b"\t", 2)
        if added == b"-" and deleted == b"-":
            paths.append(path.decode("utf-8"))
    return sorted(paths)


def staged_checksums(paths: list[str]) -> dict[str, str]:
    """SHA-256 of each path's staged blob, read in one `git cat-file --batch` call."""
    if not paths:
        return {}
    out = git("cat-file", "--batch", data="".join(f":{p}\n" for p in paths).encode("utf-8"))
    sums = {}
    offset = 0
    for path in paths:
        header_end = out.index(b"\n", offset)
        header = out[offset:header_end].split(b" ")
        if len(header) != 3 or header[1] != b"blob":
            raise SystemExit(f"cannot read the staged blob of {path}: {header!r}")
        size = int(header[2])
        start = header_end + 1
        sums[path] = hashlib.sha256(out[start : start + size]).hexdigest()
        offset = start + size + 1
    return sums


def render(sums: dict[str, str]) -> str:
    return "".join(f"{sums[path]}  {path}\n" for path in sorted(sums))


def read_list() -> dict[str, str]:
    if not LIST.exists():
        return {}
    pinned = {}
    for number, line in enumerate(LIST.read_text(encoding="utf-8").splitlines(), 1):
        digest, separator, path = line.partition("  ")
        if not separator or len(digest) != 64:
            raise SystemExit(f"{LIST.name}:{number}: not '<sha256>  <path>': {line!r}")
        pinned[path] = digest
    return pinned


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--update", action="store_true", help="rewrite binary-files.sha256")
    args = parser.parse_args()

    sums = staged_checksums(staged_binaries())
    if args.update:
        LIST.write_text(render(sums), encoding="utf-8")
        print(f"{LIST.name}: {len(sums)} binary files")
        return 0

    pinned = read_list()
    problems = []
    for path in sorted(sums.keys() - pinned.keys()):
        problems.append(f"new binary file, not listed: {path}")
    for path in sorted(pinned.keys() - sums.keys()):
        problems.append(f"listed, but no longer a staged binary file: {path}")
    for path in sorted(sums.keys() & pinned.keys()):
        if sums[path] != pinned[path]:
            problems.append(f"changed binary file: {path}")
    if LIST.exists() and LIST.read_text(encoding="utf-8") != render(pinned):
        problems.append(f"{LIST.name} is not sorted by path or not in its canonical form")
    if problems:
        print(f"Binary files differ from {LIST.name}:", file=sys.stderr)
        for problem in problems:
            print(f"  {problem}", file=sys.stderr)
        print(
            f"Review the binary files, then run `make binary-files` and stage {LIST.name}.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
