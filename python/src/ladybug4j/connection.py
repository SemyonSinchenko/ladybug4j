"""A connection that executes queries on a database."""

from __future__ import annotations

import ctypes
import threading
import weakref
from collections.abc import Mapping

import pyarrow as pa

from . import _bridge, _interrupt, _jvm
from .database import Database
from .errors import Ladybug4jError, UnsupportedFeatureError
from .query_result import QueryResult


class ArrowArrayStream(ctypes.Structure):
    """The Arrow C stream base struct, which the consumer allocates and Java fills."""

    _fields_ = [
        ("get_schema", ctypes.c_void_p),
        ("get_next", ctypes.c_void_p),
        ("get_last_error", ctypes.c_void_p),
        ("release", ctypes.c_void_p),
        ("private_data", ctypes.c_void_p),
    ]


_RELEASE = ctypes.CFUNCTYPE(None, ctypes.c_void_p)


def _import_stream(address: int) -> pa.RecordBatchReader:
    """Moves the filled stream struct at ``address`` into pyarrow, which nulls its ``release``."""
    return pa.RecordBatchReader._import_from_c(address)


class Connection:
    """Executes queries on one :class:`Database`; usable from several threads.

    Closing closes the connection's unread results. ``close`` is idempotent, and the
    connection is a context manager whose exit closes it.
    """

    def __init__(self, database: Database) -> None:
        if not isinstance(database, Database):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"expected a ladybug4j.Database, got {type(database).__name__}"
            )
        self._lock = threading.Lock()
        self._results: weakref.WeakSet[QueryResult] = weakref.WeakSet()
        self._closed = False
        self._session = database._add_connection(self)

    def execute(self, query: str, parameters: Mapping[str, object] | None = None) -> QueryResult:
        """Prepares and runs ``query`` and returns its forward-only result stream.

        Query parameters are not supported yet: a non-empty ``parameters`` mapping raises
        ``LBJ-main-client-parameters``; ``None`` and an empty mapping run the query.
        """
        if parameters:
            raise UnsupportedFeatureError(
                "LBJ-main-client-parameters",
                "unsupported feature: main.ClientParameters (LBJ-main-client-parameters): "
                "query parameters need parameter binding and Arrow import",
            )
        if not isinstance(query, str):
            raise Ladybug4jError("LBJ-python-invalid-argument", f"query must be a str, got {type(query).__name__}")
        session = self._require_open()
        handle = _bridge.prepare(session, query)
        try:
            _interrupt.call(lambda: _bridge.run(session, handle), lambda: _bridge.cancel(session, handle))
            reader = _export(session, handle)
        except BaseException:
            _close_handle(session, handle)
            raise
        result = QueryResult(self, session, handle, reader)
        with self._lock:
            closed = self._closed
            if not closed:
                self._results.add(result)
        if closed:
            result.close()
            self._require_open()
        return result

    def _require_open(self) -> _bridge.Session:
        if self._closed:
            raise Ladybug4jError("LBJ-python-connection-closed", "the connection is closed")
        return self._session

    def close(self) -> None:
        """Closes every unread result of the connection."""
        with self._lock:
            if self._closed:
                return
            self._closed = True
            results = list(self._results)
        for result in results:
            result.close()

    def __enter__(self) -> Connection:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()


def _export(session: _bridge.Session, handle: int) -> pa.RecordBatchReader:
    """Java fills a stream struct allocated here, and pyarrow imports it in the same call."""
    stream = ArrowArrayStream()
    address = ctypes.addressof(stream)
    _bridge.export_stream(session, handle, address)
    try:
        return _import_stream(address)
    except Exception as failure:
        if stream.release:
            _RELEASE(stream.release)(address)
        message = (
            f"pyarrow could not import the result stream: {type(failure).__name__}: {failure} "
            f"{_jvm.log_hint()}"
        )
    raise Ladybug4jError("LBJ-python-arrow-import", message)


def _close_handle(session: _bridge.Session, handle: int) -> None:
    try:
        _bridge.close_result(session, handle)
    except Ladybug4jError:
        pass  # The session may have closed the handle already.
