"""The one sanctioned way a test starts a process: the running interpreter on a script.

The child inherits the environment, so it sees the same ``JAVA_HOME`` and ``PYTHONPATH``.
A child that does not end within its timeout is killed and fails the calling test.
"""

from __future__ import annotations

import json
import os
import queue
import signal
import subprocess
import sys
import textwrap
import threading
import time
from dataclasses import dataclass
from pathlib import Path

from _guard import allow_child

DEFAULT_TIMEOUT = 60


@dataclass(frozen=True)
class Outcome:
    returncode: int
    stdout: str
    stderr: str


class Child:
    """A started child interpreter; use :func:`run` unless the test must signal it."""

    def __init__(self, script: str, args: list[str], cwd: Path | None, env: dict[str, str] | None) -> None:
        command = [sys.executable, "-c", textwrap.dedent(script), *args]
        environment = dict(os.environ if env is None else env)
        environment["PYTHONUNBUFFERED"] = "1"
        with allow_child(sys.executable):
            self.process = subprocess.Popen(
                command,
                cwd=cwd,
                env=environment,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
        self._seen: list[str] = []
        self._lines: queue.SimpleQueue[str] = queue.SimpleQueue()
        self._errors: list[str] = []
        self._readers = [
            threading.Thread(target=self._read_stdout, daemon=True),
            threading.Thread(target=lambda: self._errors.append(self.process.stderr.read()), daemon=True),
        ]
        for reader in self._readers:
            reader.start()

    def wait_for_line(self, expected: str, timeout: float = DEFAULT_TIMEOUT) -> None:
        """Reads standard output until a line equal to ``expected``; kills the child on timeout."""
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            try:
                line = self._lines.get(timeout=max(remaining, 0))
            except queue.Empty:
                line = None
            if line is not None and line.rstrip("\n") == expected:
                return
            if line is None or line == "":
                self.process.kill()
                self.process.wait()
                self._join_readers()
                raise AssertionError(
                    f"the child never printed {expected!r}; stdout so far {''.join(self._seen)!r}, "
                    f"stderr {''.join(self._errors)!r}"
                )

    def _read_stdout(self) -> None:
        for line in self.process.stdout:
            self._seen.append(line)
            self._lines.put(line)
        self._lines.put("")

    def interrupt(self) -> None:
        self.process.send_signal(signal.SIGINT)

    def finish(self, timeout: float = DEFAULT_TIMEOUT) -> Outcome:
        try:
            self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
            self._join_readers()
            raise AssertionError(
                f"the child interpreter did not end within {timeout} s and was killed; "
                f"stdout {''.join(self._seen)!r}, stderr {''.join(self._errors)!r}"
            ) from None
        self._join_readers()
        return Outcome(self.process.returncode, "".join(self._seen), "".join(self._errors))

    def _join_readers(self) -> None:
        for reader in self._readers:
            reader.join(DEFAULT_TIMEOUT)


def start(script: str, *args: str, cwd: Path | None = None, env: dict[str, str] | None = None) -> Child:
    return Child(script, list(args), cwd, env)


def run(
    script: str,
    *args: str,
    timeout: float = DEFAULT_TIMEOUT,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
) -> Outcome:
    """Runs ``script`` with ``args`` in a child interpreter and waits at most ``timeout``."""
    return start(script, *args, cwd=cwd, env=env).finish(timeout)


@dataclass(frozen=True)
class CommandOutcome:
    returncode: int
    stdout: bytes
    stderr: str


def run_command(
    *args: str,
    input: bytes | None = None,
    timeout: float = DEFAULT_TIMEOUT,
    cwd: Path | None = None,
    close_stdout: bool = False,
) -> CommandOutcome:
    """Runs ``python -m ladybug4j args`` with ``input`` on standard input and binary standard
    output; ``close_stdout`` closes the output pipe at once, as ``| head`` would early."""
    environment = dict(os.environ)
    environment["PYTHONUNBUFFERED"] = "1"
    with allow_child(sys.executable):
        process = subprocess.Popen(
            [sys.executable, "-m", "ladybug4j", *args],
            cwd=cwd,
            env=environment,
            stdin=subprocess.DEVNULL if input is None else subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
    if close_stdout:
        process.stdout.close()
    try:
        stdout, stderr = process.communicate(input, timeout=timeout)
    except subprocess.TimeoutExpired:
        process.kill()
        stdout, stderr = process.communicate()
        raise AssertionError(
            f"ladybug4j {list(args)} did not end within {timeout} s and was killed; "
            f"stdout {stdout!r}, stderr {stderr!r}"
        ) from None
    return CommandOutcome(process.returncode, stdout or b"", stderr.decode("utf-8", "replace"))


def report(outcome: Outcome) -> dict:
    """The one JSON line a child printed, after checking it exited cleanly and quietly."""
    assert outcome.stderr == "", outcome
    assert outcome.returncode == 0, outcome
    lines = [line for line in outcome.stdout.splitlines() if line.startswith("{")]
    assert len(lines) == 1, outcome
    return json.loads(lines[0])


@dataclass(frozen=True)
class TerminalOutcome:
    returncode: int
    screen: str


def run_in_terminal(
    command: list[str],
    steps: list[tuple[str, bytes]],
    timeout: float = DEFAULT_TIMEOUT,
    size: tuple[int, int] = (120, 40),
    env: dict[str, str] | None = None,
) -> TerminalOutcome:
    """Runs ``command`` on a pseudo-terminal of ``size`` (columns, rows). For each step
    ``(text, keys)`` it waits until ``text`` appeared in the output since the previous step and
    then types ``keys``; then it waits for the exit. The child is killed after ``timeout``."""
    import fcntl
    import re
    import struct
    import termios

    controller, terminal = os.openpty()
    fcntl.ioctl(terminal, termios.TIOCSWINSZ, struct.pack("HHHH", size[1], size[0], 0, 0))
    environment = dict(os.environ if env is None else env)
    environment.update({"TERM": "xterm-256color", "PYTHONUNBUFFERED": "1"})
    with allow_child(command[0]):
        process = subprocess.Popen(
            command, stdin=terminal, stdout=terminal, stderr=terminal, env=environment, start_new_session=True
        )
    os.close(terminal)
    output = bytearray()
    lock = threading.Lock()

    def read() -> None:
        while True:
            try:
                chunk = os.read(controller, 65536)
            except OSError:  # EIO once the child closed the terminal.
                return
            if not chunk:
                return
            with lock:
                output.extend(chunk)

    reader = threading.Thread(target=read, daemon=True)
    reader.start()

    def plain() -> str:
        with lock:
            text = output.decode("utf-8", "replace")
        # Drops escape sequences, so the screen's words can be searched.
        return re.sub(r"\x1b\[[0-9;?<>=]*[ -/]*[@-~]|\x1b[()][0-9A-Za-z]|\x1b[=>78]|\x1b\][^\x07]*\x07", "", text)

    deadline = time.monotonic() + timeout
    seen_up_to = 0
    try:
        for text, keys in steps:
            while text not in plain()[seen_up_to:]:
                if time.monotonic() > deadline or process.poll() is not None:
                    raise AssertionError(f"{text!r} never appeared on the terminal; it shows {plain()[-4000:]!r}")
                time.sleep(0.05)
            seen_up_to = len(plain())
            os.write(controller, keys)
        process.wait(timeout=max(deadline - time.monotonic(), 1))
    except subprocess.TimeoutExpired:
        raise AssertionError(f"the command did not exit in time; the terminal shows {plain()[-4000:]!r}") from None
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
        reader.join(DEFAULT_TIMEOUT)
        os.close(controller)
    return TerminalOutcome(process.returncode, plain())
