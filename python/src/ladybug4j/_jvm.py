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

from . import _bridge, _java_home, _memory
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

# Options that size the heap or direct memory, or the physical memory the JVM sizes from; the
# package derives them from the process memory limit.
MEMORY_OPTION_PREFIXES = (
    "-Xmx",
    "-Xms",
    "-XX:MaxHeapSize",
    "-XX:InitialHeapSize",
    "-XX:MaxDirectMemorySize",
    "-XX:MaxRAM",
    "-XX:InitialRAMPercentage",
    "-XX:MinRAMPercentage",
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
    """What a start asks for: the parent log directory, the log level, the process memory
    limit in bytes, and extra JVM options."""

    log_directory: Path
    log_level: str = "INFO"
    jvm_options: tuple[str, ...] = field(default=())
    max_memory: int = 0

    @staticmethod
    def of(
        log_directory: str | os.PathLike[str] | None,
        log_level: str,
        jvm_options: tuple[str, ...] | list[str],
        max_memory: int | str | None = None,
    ) -> StartConfiguration:
        """A validated configuration; raises ``LBJ-python-invalid-argument`` before any start.

        ``max_memory`` is the process memory limit in bytes, or a size text such as ``"4GiB"``;
        ``None`` resolves to the default percentage of the container-aware physical memory.
        """
        if log_level not in LEVELS:
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"log level {log_level!r} is not one of {', '.join(LEVELS)}",
            )
        options = tuple(jvm_options)
        for option in options:
            check_jvm_option(option)
        limit = _resolve_max_memory(max_memory)
        directory = Path(log_directory if log_directory is not None else DEFAULT_LOG_DIRECTORY)
        return StartConfiguration(directory.absolute(), log_level, options, limit)

    def split(self) -> _memory.Split:
        return _memory.split(self.max_memory)

    def describe(self) -> str:
        parts = self.split()
        return (
            f"log directory {self.log_directory}, log level {self.log_level}, "
            f"process memory limit {self.max_memory} bytes (heap {parts.heap}, "
            f"data budget {parts.data_budget}), JVM options {list(self.jvm_options)}"
        )


def check_jvm_option(option: object) -> None:
    """Raises ``LBJ-python-invalid-argument`` for an extra JVM option the package manages."""
    if not isinstance(option, str):
        raise Ladybug4jError("LBJ-python-invalid-argument", f"JVM option {option!r} is not a string")
    for prefix in MEMORY_OPTION_PREFIXES:
        if option.startswith(prefix):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"JVM option {option!r} sizes memory, which the package derives from the process "
                f"memory limit; set max_memory (--max-memory) instead",
            )
    for prefix in MANAGED_OPTION_PREFIXES:
        if option.startswith(prefix):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"JVM option {option!r} is managed by the package or sets the class "
                f"path; options starting with {', '.join(MANAGED_OPTION_PREFIXES)} "
                f"are not accepted",
            )


def _resolve_max_memory(max_memory: int | str | None) -> int:
    """The checked process memory limit in bytes; reads the jar's minimum budget, not a JVM."""
    if isinstance(max_memory, str):
        limit = _memory.parse_size(max_memory, "max_memory (--max-memory)")
    elif max_memory is None or (isinstance(max_memory, int) and not isinstance(max_memory, bool)):
        limit = max_memory
    else:
        raise Ladybug4jError(
            "LBJ-python-invalid-argument",
            f"max_memory must be None, an int number of bytes, or a size text, got {max_memory!r}",
        )
    physical = _memory.physical_memory()
    if limit is None:
        limit = _memory.default_limit(physical)
    if limit < 0:
        raise Ladybug4jError("LBJ-python-invalid-argument", f"max_memory {limit} is negative")
    minimum = _memory.published_limits(_java_home.vendored_jar()).min_memory_budget_bytes
    _memory.check_limit(limit, physical, minimum)
    return limit


@dataclass
class _State:
    phase: str = "not-started"  # not-started, started, failed, shut-down
    configuration: StartConfiguration | None = None
    process_log_directory: Path | None = None
    version: str | None = None
    data_budget: int | None = None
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
    options = launch_jvm_options(runtime)
    parts = configuration.split()
    options += [f"-Xmx{parts.heap}", f"-XX:MaxDirectMemorySize={parts.data_budget}"]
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
    _state.data_budget = parts.data_budget
    logger.info("started the JVM, ladybug4j %s, with options %s", version, options)
    return version


def launch_jvm_options(runtime: _java_home.JavaRuntime) -> list[str]:
    """The jar's published options, without the vector module when the runtime lacks it."""
    options = required_jvm_options(runtime.jar)
    if runtime.vector_module:
        return options
    return [option for option in options if option != f"--add-modules={_java_home.VECTOR_MODULE}"]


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


def data_budget() -> int | None:
    """The data budget of the running JVM's process memory limit in bytes, or ``None``."""
    with _lock:
        return _state.data_budget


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
