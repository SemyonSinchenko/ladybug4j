#!/usr/bin/env python3
"""Obtain a Ladybug source worktree at exactly the pinned v0.22.1 commit."""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
UPSTREAM = "https://github.com/LadybugDB/ladybug.git"
DEFAULT_TAG = "v0.22.1"
DEFAULT_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"


def git(*args: str, cwd: Path) -> str:
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(
            f"git {' '.join(args)} failed in {cwd}: {result.stderr.strip()}"
        )
    return result.stdout.strip()


def is_checkout(path: Path) -> bool:
    if not path.exists():
        return False
    result = subprocess.run(
        ["git", "rev-parse", "--git-dir"], cwd=path, capture_output=True, text=True
    )
    return result.returncode == 0


def ensure_checkout(requested: Path | None, cache: Path, tag: str) -> Path:
    if requested is not None and is_checkout(requested):
        checkout = requested
    else:
        checkout = cache / "upstream-ladybug"
        if not is_checkout(checkout):
            if checkout.exists():
                raise RuntimeError(f"non-git path blocks upstream clone: {checkout}")
            clone = subprocess.run(
                ["git", "clone", "--filter=blob:none", "--no-checkout", UPSTREAM, str(checkout)],
                capture_output=True,
                text=True,
                timeout=600,
            )
            if clone.returncode != 0:
                raise RuntimeError(f"git clone failed: {clone.stderr.strip()}")
    existing = subprocess.run(
        ["git", "rev-parse", f"{tag}^{{commit}}"],
        cwd=checkout,
        capture_output=True,
        text=True,
    )
    if existing.returncode != 0 or existing.stdout.strip() != DEFAULT_COMMIT:
        git("fetch", "--force", "origin", f"refs/tags/{tag}:refs/tags/{tag}", cwd=checkout)
    return checkout


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--checkout",
        default=None,
        help="optional existing Ladybug checkout; otherwise clone into the build cache",
    )
    parser.add_argument("--cache-dir", default=str(REPO_ROOT / ".build-cache"))
    parser.add_argument("--tag", default=DEFAULT_TAG)
    args = parser.parse_args()

    cache = Path(args.cache_dir).resolve()
    cache.mkdir(parents=True, exist_ok=True)
    requested = Path(args.checkout).resolve() if args.checkout else None

    try:
        checkout = ensure_checkout(requested, cache, args.tag)
        commit = git("rev-parse", f"{args.tag}^{{commit}}", cwd=checkout)
        if commit != DEFAULT_COMMIT:
            raise RuntimeError(
                f"{args.tag} resolves to {commit}, expected {DEFAULT_COMMIT}"
            )

        worktree = cache / f"src-{args.tag}"
        if worktree.exists():
            subprocess.run(
                ["git", "worktree", "remove", "--force", str(worktree)],
                cwd=checkout,
                capture_output=True,
                text=True,
            )
            if worktree.exists():
                raise RuntimeError(f"could not remove stale worktree {worktree}")
        git("worktree", "add", "--detach", str(worktree), commit, cwd=checkout)
        git("submodule", "update", "--init", "--depth", "1", "extension", cwd=worktree)

        described = git("describe", "--tags", "--exact-match", "HEAD", cwd=worktree)
        if described != args.tag:
            raise RuntimeError(f"worktree HEAD is {described!r}, expected {args.tag!r}")
    except (RuntimeError, subprocess.TimeoutExpired) as failure:
        print(f"error: {failure}", file=sys.stderr)
        return 1

    print(
        json.dumps(
            {
                "tag": args.tag,
                "commit": commit,
                "checkout": str(checkout),
                "worktree": str(worktree),
                "extension-submodule": git("rev-parse", "HEAD", cwd=worktree / "extension"),
            },
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
