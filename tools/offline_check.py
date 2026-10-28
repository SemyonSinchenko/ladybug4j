#!/usr/bin/env python3
"""Run a fixture or manifest verifier with process starts and ctypes library loads forbidden.

Every Python verifier that `./gradlew check` depends on runs through this guard, so a
verifier can never reach the native oracle. A PEP 578 audit hook watches the events that
start a process or open a shared library. The first one prints the verifier and the
attempted command and ends the interpreter immediately with exit code 3; `os._exit` is
used so that no `except` clause in the verifier can swallow the violation.

Usage:
    python3 tools/offline_check.py <script.py> [args...]
"""

from __future__ import annotations

import os
import runpy
import sys
from pathlib import Path

FORBIDDEN_EVENTS = frozenset({
    "subprocess.Popen",
    "os.system",
    "os.exec",
    "os.posix_spawn",
    "os.spawn",
    "os.fork",
    "os.forkpty",
    "ctypes.dlopen",
})
VIOLATION_EXIT_CODE = 3


def attempted_command(event: str, args: tuple) -> str:
    if event == "subprocess.Popen":
        # (executable, args, cwd, env)
        command = args[1]
        if isinstance(command, (str, bytes, os.PathLike)):
            return os.fsdecode(command)
        return " ".join(os.fsdecode(part) for part in command)
    if event in ("os.exec", "os.posix_spawn"):
        # (path, argv, env)
        return " ".join(os.fsdecode(part) for part in args[1])
    if event == "os.spawn":
        # (mode, path, args, env)
        return " ".join(os.fsdecode(part) for part in args[2])
    if event == "os.system":
        return os.fsdecode(args[0])
    if event == "ctypes.dlopen":
        return f"dlopen({args[0]!r})"
    return event


def install_guard(verifier: str) -> None:
    def hook(event: str, args: tuple) -> None:
        if event not in FORBIDDEN_EVENTS:
            return
        print(f"offline_check: verifier {verifier} attempted {event}: "
              f"{attempted_command(event, args)}", file=sys.stderr)
        sys.stdout.flush()
        sys.stderr.flush()
        os._exit(VIOLATION_EXIT_CODE)

    sys.addaudithook(hook)


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    script = Path(sys.argv[1])
    if not script.is_file():
        raise SystemExit(f"offline_check: no such verifier script: {script}")
    install_guard(sys.argv[1])
    # Present the verifier with the interpreter state `python3 <script> args...` would give it.
    sys.argv = sys.argv[1:]
    sys.path[0] = str(script.resolve().parent)
    runpy.run_path(str(script), run_name="__main__")


if __name__ == "__main__":
    main()
