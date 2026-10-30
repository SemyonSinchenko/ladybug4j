"""The one JVM of the process: its start configuration, log directory, and lifecycle.

JPype can start a JVM once per process and never restart it, so the first start fixes the
configuration for the life of the process. All state changes happen under one lock.
"""

from __future__ import annotations

import logging
import os
import threading
import time
import weakref
import zipfile
from dataclasses import dataclass, field
from pathlib import Path

from . import _bridge, _java_home
from .errors import JvmError, Ladybug4jError

LEVELS = ("DEBUG", "INFO", "WARNING", "ERROR", "OFF")
DEFAULT_LOG_DIRECTORY = ".lb4j-logs"
JVM_OPTIONS_RESOURCE = "io/github/semyonsinchenko/ladybug4j/main/jvm-options"

# Options the package sets itself, and every way to set the class path.
MANAGED_OPTION_PREFIXES = (
    "-Djava.class.path",
    "-cp",
    "-classpath",
    "--class-path",
    "-Xrs",
    "-Xlog",
    "-XX:ErrorFile",
    "--add-modules",
    "--enable-native-access",
    "--add-opens",
    "--sun-misc-unsafe-memory-access",
)

_PYTHON_LEVELS = {
    "DEBUG": logging.DEBUG,
    "INFO": logging.INFO,
    "WARNING": logging.WARNING,
    "ERROR": logging.ERROR,
    "OFF": logging.CRITICAL + 10,
}

logger = logging.getLogger("ladybug4j")


@dataclass(frozen=True)
class StartConfiguration:
    """What a start asks for: the parent log directory, the log level, and extra JVM options."""

    log_directory: Path
    log_level: str = "INFO"
    jvm_options: tuple[str, ...] = field(default=())

    @staticmethod
    def of(
        log_directory: str | os.PathLike[str] | None,
        log_level: str,
        jvm_options: tuple[str, ...] | list[str],
    ) -> StartConfiguration:
        """A validated configuration; raises ``LBJ-python-invalid-argument`` before any start."""
        if log_level not in LEVELS:
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"log level {log_level!r} is not one of {', '.join(LEVELS)}",
            )
        options = tuple(jvm_options)
        for option in options:
            if not isinstance(option, str):
                raise Ladybug4jError(
                    "LBJ-python-invalid-argument", f"JVM option {option!r} is not a string"
                )
            for prefix in MANAGED_OPTION_PREFIXES:
                if option.startswith(prefix):
                    raise Ladybug4jError(
                        "LBJ-python-invalid-argument",
                        f"JVM option {option!r} is managed by the package or sets the class "
                        f"path; options starting with {', '.join(MANAGED_OPTION_PREFIXES)} "
                        f"are not accepted",
                    )
        directory = Path(log_directory if log_directory is not None else DEFAULT_LOG_DIRECTORY)
        return StartConfiguration(directory.absolute(), log_level, options)

    def describe(self) -> str:
        return (
            f"log directory {self.log_directory}, log level {self.log_level}, "
            f"JVM options {list(self.jvm_options)}"
        )


@dataclass
class _State:
    phase: str = "not-started"  # not-started, started, failed, shut-down
    configuration: StartConfiguration | None = None
    process_log_directory: Path | None = None
    version: str | None = None
    failure: Ladybug4jError | None = None


_lock = threading.RLock()
_state = _State()
_open_databases: weakref.WeakSet[object] = weakref.WeakSet()


def start(configuration: StartConfiguration) -> str:
    """Starts the JVM, or checks that the running one has ``configuration``; returns the version."""
    with _lock:
        if _state.phase == "started":
            if configuration == _state.configuration:
                return _state.version
            raise JvmError(
                "LBJ-python-jvm-already-started",
                f"the JVM of this process is already running with "
                f"{_state.configuration.describe()}; a JVM starts once per process, so the "
                f"requested {configuration.describe()} cannot be applied",
            )
        _require_startable()
        return _start_locked(configuration)


def ensure_started() -> None:
    """Starts the JVM with the default configuration unless it is running already."""
    with _lock:
        if _state.phase == "started":
            return
        _require_startable()
        _start_locked(StartConfiguration.of(None, "INFO", ()))


def _require_startable() -> None:
    if _state.phase == "shut-down":
        raise JvmError(
            "LBJ-python-jvm-shut-down",
            "the JVM of this process was shut down and cannot be restarted; "
            "start a new Python process",
        )
    if _state.phase == "failed":
        raise _state.failure.__class__(_state.failure.code, _state.failure.message)
    if _bridge.jvm_started():
        raise JvmError(
            "LBJ-python-jvm-foreign",
            "a JVM was already started in this process by other code through JPype; "
            "ladybug4j must start the JVM itself",
        )


def _start_locked(configuration: StartConfiguration) -> str:
    runtime = _java_home.check()
    options = required_jvm_options(runtime.jar)
    directory = _create_process_log_directory(configuration.log_directory)
    _configure_python_log(directory, configuration.log_level)
    options += [
        # The JVM installs no signal handlers, so Ctrl-C reaches Python.
        "-Xrs",
        # Unified logging writes to standard output by default.
        "-Xlog:disable",
        f'-Xlog:all=warning:file="{directory / "jvm.log"}"',
        f"-XX:ErrorFile={directory / 'hs_err_pid%p.log'}",
        # Arrow uses sun.misc.Unsafe; JDK 25 allows it but warns on the original standard
        # error, which System.setErr does not redirect.
        "--sun-misc-unsafe-memory-access=allow",
        *configuration.jvm_options,
    ]
    try:
        version = _bridge.start(runtime.libjvm, runtime.jar, options, directory, configuration.log_level)
    except Ladybug4jError as failure:
        logger.error("JVM start failed: %s", failure)
        _state.phase = "failed"
        _state.failure = failure
        raise
    _state.phase = "started"
    _state.configuration = configuration
    _state.process_log_directory = directory
    _state.version = version
    logger.info("started the JVM, ladybug4j %s, with options %s", version, options)
    return version


def required_jvm_options(jar: Path) -> list[str]:
    """The jar's published required JVM options, one per line, read without a JVM."""
    with zipfile.ZipFile(jar) as archive:
        text = archive.read(JVM_OPTIONS_RESOURCE).decode("utf-8")
    return [line.strip() for line in text.splitlines() if line.strip()]


def _create_process_log_directory(parent: Path) -> Path:
    stamp = time.strftime("%Y%m%d-%H%M%S", time.gmtime())
    directory = parent / f"{stamp}-{os.getpid()}"
    try:
        parent.mkdir(parents=True, exist_ok=True)
        directory.mkdir(exist_ok=False)
    except OSError as failure:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"the log directory {directory} cannot be created: {failure}",
        ) from None
    return directory


def _configure_python_log(directory: Path, level: str) -> None:
    for existing in list(logger.handlers):
        logger.removeHandler(existing)
        existing.close()
    handler = logging.FileHandler(directory / "python.log", encoding="utf-8")
    handler.setFormatter(
        logging.Formatter("%(asctime)s %(levelname)s %(name)s - %(message)s")
    )
    logger.addHandler(handler)
    logger.setLevel(_PYTHON_LEVELS[level])
    # Java stack traces go to the file only, never to a handler of the root logger.
    logger.propagate = False


def log_directory() -> Path | None:
    """The per-process log directory of the running or failed JVM, or ``None``."""
    with _lock:
        return _state.process_log_directory


def log_hint() -> str:
    """The suffix that points a package-coded internal error at the per-process logs."""
    return f"(logs: {log_directory()})"


def register_database(database: object) -> None:
    with _lock:
        _open_databases.add(database)


def unregister_database(database: object) -> None:
    with _lock:
        _open_databases.discard(database)


def shutdown() -> None:
    """Shuts the JVM down unless a database is open or an exported array is alive."""
    with _lock:
        if _state.phase in ("not-started", "shut-down"):
            return
        if _state.phase == "failed":
            # A failed engine validation leaves a running JVM, but no database or export.
            if _bridge.jvm_started():
                _bridge.shutdown()
            _state.phase = "shut-down"
            logger.info("shut the JVM down after its failed start")
            return
        databases = [str(database) for database in _open_databases]
        live = _bridge.live_export_count()
        if databases or live:
            reasons = []
            if live:
                reasons.append(f"{live} exported Arrow streams or arrays are still alive")
            if databases:
                reasons.append(f"{len(databases)} databases are open: {', '.join(databases)}")
            raise JvmError(
                "LBJ-python-shutdown-refused",
                "the JVM cannot shut down while "
                + " and ".join(reasons)
                + "; close every database and drop every table read from it first",
            )
        _bridge.shutdown()
        _state.phase = "shut-down"
        logger.info("shut the JVM down")
