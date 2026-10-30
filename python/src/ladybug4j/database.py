"""An open read-only Ladybug database."""

from __future__ import annotations

import os
import threading
import weakref

from . import _bridge, _jvm
from .errors import Ladybug4jError


class Database:
    """A Ladybug database file opened read-only with the default engine options.

    Opening starts the process's JVM with the default configuration if :func:`ladybug4j.start`
    was not called first. Closing closes the database's connections and results; tables
    already read from it stay valid. ``close`` is idempotent, and the database is a context
    manager whose exit closes it.
    """

    def __init__(self, path: str | os.PathLike[str]) -> None:
        self._path = os.fspath(path)
        self._lock = threading.Lock()
        self._connections: weakref.WeakSet[object] = weakref.WeakSet()
        _jvm.ensure_started()
        self._session = _bridge.open_session(os.path.abspath(self._path))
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
