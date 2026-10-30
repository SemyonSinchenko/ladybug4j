"""An open read-only Ladybug database."""

from __future__ import annotations

import os
import threading
import weakref

import pyarrow as pa

from . import _bridge, _jvm, _stream
from .errors import Ladybug4jError


CODEGEN_MODES = ("interpreted", "eager", "tiered", "verify")


class Database:
    """A Ladybug database file opened read-only.

    ``threads`` is the worker count of its queries, a positive int; by default the engine's,
    the number of available processors. ``codegen`` is when expression stages are compiled:
    ``"interpreted"`` never, ``"eager"`` (the default) when a query is prepared, ``"tiered"``
    after a few scalar executions, and ``"verify"`` eagerly with every compiled batch checked
    against the scalar evaluators. Invalid values raise ``LBJ-python-invalid-argument`` before
    anything starts or opens. The database's memory budget is the data budget of the process
    memory limit (see :func:`ladybug4j.start`); every database of the process gets all of it,
    and ``memory_status`` shows how much of it is in use.

    Opening starts the process's JVM with the default configuration if :func:`ladybug4j.start`
    was not called first. Closing closes the database's connections and results; tables
    already read from it stay valid. ``close`` is idempotent, and the database is a context
    manager whose exit closes it.
    """

    def __init__(
        self, path: str | os.PathLike[str], *, threads: int | None = None, codegen: str | None = None
    ) -> None:
        if threads is not None and (isinstance(threads, bool) or not isinstance(threads, int) or threads < 1):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"threads must be None or a positive int, got {threads!r}"
            )
        if codegen is not None and codegen not in CODEGEN_MODES:
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"codegen {codegen!r} is not one of {', '.join(CODEGEN_MODES)}",
            )
        self._path = os.fspath(path)
        self._lock = threading.Lock()
        self._connections: weakref.WeakSet[object] = weakref.WeakSet()
        _jvm.ensure_started()
        self._session = _bridge.open_session(
            os.path.abspath(self._path),
            _jvm.data_budget(),
            0 if threads is None else threads,
            (codegen or "eager").upper(),
        )
        _jvm.register_database(self)
        # Closes the Java session if the database is dropped without close.
        self._finalizer = weakref.finalize(self, _close_session, self._session)

    @property
    def path(self) -> str:
        return self._path

    def _require_open(self) -> _bridge.Session:
        session = self._session
        if session is None:
            raise Ladybug4jError("LBJ-python-database-closed", f"the database {self._path} is closed")
        return session

    def _add_connection(self, connection: object) -> _bridge.Session:
        with self._lock:
            session = self._require_open()
            self._connections.add(connection)
            return session

    def memory_status(self) -> pa.Table:
        """The database's memory use as a table with the columns ``section``, ``name``,
        ``pool``, ``metric``, and ``value``.

        ``BUDGET`` rows describe the whole budget (``budget_bytes``, ``total_bytes``), ``POOL``
        rows each memory pool, such as ``CLIENT_RESULTS`` for results not yet released, and
        ``HOLDER`` rows what holds memory in a pool. The table stays valid after the database
        is closed. Raises ``LBJ-python-database-closed`` on a closed database.
        """
        session = self._require_open()
        return _stream.import_filled(lambda address: _bridge.memory_status(session, address)).read_all()

    def close(self) -> None:
        """Closes every connection and result of the database, then the database."""
        with self._lock:
            if self._session is None:
                return
            connections = list(self._connections)
            self._session = None
        try:
            for connection in connections:
                connection.close()
        finally:
            _jvm.unregister_database(self)
            self._finalizer()

    def __enter__(self) -> Database:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()

    def __repr__(self) -> str:
        state = "closed" if self._session is None else "open"
        return f"Database({self._path!r}, {state})"


def _close_session(session: _bridge.Session) -> None:
    try:
        _bridge.close(session)
    except Ladybug4jError as failure:
        # Also runs from garbage collection, where an exception would only reach standard error.
        _jvm.logger.warning("closing a database session failed: %s", failure)
