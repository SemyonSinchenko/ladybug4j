"""Read-only Ladybug databases from Python through the in-process Ladybug4j JVM.

Results arrive as zero-copy Arrow. The JVM starts once per process, on :func:`start` or on
the first :class:`Database` open, and logs into a new per-process directory under the log
directory (``.lb4j-logs`` in the working directory by default); no Java text reaches the
terminal. Every failure is a :class:`Ladybug4jError` with a stable ``code``.
"""

from __future__ import annotations

import os
from collections.abc import Sequence

from . import _jvm
from .connection import Connection
from .database import Database
from .errors import (
    DatabaseError,
    JvmError,
    Ladybug4jError,
    QueryCancelledError,
    QueryError,
    UnsupportedFeatureError,
)
from .query_result import QueryResult

__version__ = "0.1.0"


def start(
    log_directory: str | os.PathLike[str] | None = None,
    log_level: str = "INFO",
    jvm_options: Sequence[str] = (),
) -> str:
    """Starts the process's JVM and returns the Ladybug4j build version.

    ``log_directory`` is the parent of the new per-process log directory, by default
    ``.lb4j-logs`` in the working directory; ``log_level`` is one of ``DEBUG``, ``INFO``,
    ``WARNING``, ``ERROR``, and ``OFF``; ``jvm_options`` are extra JVM options, which may not
    set the class path or an option the package manages. A JVM starts once per process: a
    repeated start with the same arguments does nothing, and one with other arguments raises
    ``LBJ-python-jvm-already-started``. While the JVM starts, the process's standard output
    and standard error point to the startup log, so other threads' terminal output in that
    window is lost into it.
    """
    return _jvm.start(_jvm.StartConfiguration.of(log_directory, log_level, tuple(jvm_options)))


def shutdown() -> None:
    """Shuts the JVM down; it cannot be started again in this process.

    Raises ``LBJ-python-shutdown-refused`` while a database is open or a table read from a
    result is still alive. Interpreter exit never needs this call.
    """
    _jvm.shutdown()


__all__ = [
    "Connection",
    "Database",
    "DatabaseError",
    "JvmError",
    "Ladybug4jError",
    "QueryCancelledError",
    "QueryError",
    "QueryResult",
    "UnsupportedFeatureError",
    "shutdown",
    "start",
]
