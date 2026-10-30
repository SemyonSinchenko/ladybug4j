"""The suite's hermeticity guard, loaded as a pytest plugin by conftest.py.

A PEP 578 audit hook watches every event that starts a process or opens a shared library
through ctypes. A process start is allowed only from the sanctioned helper in ``_child.py``,
and only for the running interpreter; a library whose name contains ``lbug`` is never
allowed. A forbidden call raises at the call site and also fails the test that made it, so a
test cannot swallow the violation.
"""

from __future__ import annotations

import os
import sys
import threading

import pytest

PROCESS_EVENTS = frozenset({
    "subprocess.Popen",
    "os.system",
    "os.exec",
    "os.posix_spawn",
    "os.spawn",
    "os.fork",
    "os.forkpty",
})

_allowed = threading.local()
_violations: list[str] = []
_violations_lock = threading.Lock()


class ForbiddenProcessError(RuntimeError):
    pass


def allow_child(executable: str):
    """Context for the sanctioned helper: one start of ``executable`` on this thread."""

    class _Allow:
        def __enter__(self):
            _allowed.executable = executable

        def __exit__(self, *exc_info):
            _allowed.executable = None

    return _Allow()


def take_violations() -> list[str]:
    """Returns and clears the recorded violations; for the guard's self-test."""
    with _violations_lock:
        taken = list(_violations)
        _violations.clear()
    return taken


def _command(event: str, args: tuple) -> str:
    if event == "subprocess.Popen":
        command = args[1]
        if isinstance(command, (str, bytes, os.PathLike)):
            return os.fsdecode(command)
        return " ".join(os.fsdecode(part) for part in command)
    if event in ("os.exec", "os.posix_spawn", "os.spawn"):
        return " ".join(os.fsdecode(part) for part in (args[1] or [args[0]]))
    if event == "os.system":
        return os.fsdecode(args[0])
    return event


def _hook(event: str, args: tuple) -> None:
    if event in PROCESS_EVENTS:
        allowed = getattr(_allowed, "executable", None)
        # subprocess raises subprocess.Popen and then, on interpreters whose subprocess starts
        # children through posix_spawn (such as Fedora's Python 3.14), os.posix_spawn for the
        # same executable.
        if (
            event in ("subprocess.Popen", "os.posix_spawn")
            and allowed is not None
            and os.fsdecode(args[0]) == allowed
        ):
            return
        violation = f"a test started a process outside tests/_child.py: {event} {_command(event, args)}"
    elif event == "ctypes.dlopen" and args[0] is not None and "lbug" in os.fsdecode(args[0]):
        violation = f"a test loaded the native library {os.fsdecode(args[0])}"
    else:
        return
    with _violations_lock:
        _violations.append(violation)
    raise ForbiddenProcessError(violation)


sys.addaudithook(_hook)


@pytest.fixture(autouse=True)
def _fail_on_violation():
    take_violations()
    yield
    violations = take_violations()
    if violations:
        pytest.fail("; ".join(violations), pytrace=False)
