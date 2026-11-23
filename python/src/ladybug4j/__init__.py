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
from ._values import graph_value_text, interval_value_texts, python_values
from .query_result import QueryResult

__version__ = "0.1.0"


def start(
    log_directory: str | os.PathLike[str] | None = None,
    log_level: str = "INFO",
    jvm_options: Sequence[str] = (),
    max_memory: int | str | None = None,
) -> str:
    """Starts the process's JVM and returns the Ladybug4j build version.

    ``log_directory`` is the parent of the new per-process log directory, by default
    ``.lb4j-logs`` in the working directory; ``log_level`` is one of ``DEBUG``, ``INFO``,
    ``WARNING``, ``ERROR``, and ``OFF``; ``jvm_options`` are extra JVM options, which may not
    set the class path, size memory, or set another option the package manages.

    ``max_memory`` is the process memory limit, in bytes or as a size such as ``"4GiB"``; by
    default 80 % of the container-aware physical memory. The package divides it into the JVM
    heap (a quarter, at least 256 MiB and at most 8 GiB), 128 MiB of JVM overhead, and the
    data budget every database of the process gets. A limit above the physical memory, or
    one that leaves a data budget below the minimum, raises ``LBJ-python-invalid-argument``
    before the JVM starts. A JVM starts once per process: a
    repeated start with the same arguments does nothing, and one with other arguments raises
    ``LBJ-python-jvm-already-started``. While the JVM starts, the process's standard output
    and standard error point to the startup log, so other threads' terminal output in that
    window is lost into it.
    """
    return _jvm.start(_jvm.StartConfiguration.of(log_directory, log_level, tuple(jvm_options), max_memory))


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
    "graph_value_text",
    "interval_value_texts",
    "python_values",
    "shutdown",
    "start",
]
