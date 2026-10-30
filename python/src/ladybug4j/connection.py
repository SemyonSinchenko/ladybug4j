"""A connection that executes queries on a database."""

from __future__ import annotations

import threading
import weakref
from collections.abc import Mapping

import pyarrow as pa

from . import _bridge, _interrupt, _stream
from .database import Database
from .errors import Ladybug4jError, QueryCancelledError, UnsupportedFeatureError, error_for
from .query_result import QueryResult


class Connection:
    """Executes queries on one :class:`Database`; usable from several threads.

    ``interrupt`` cancels the connection's running queries from any thread. Closing closes the
    connection's unread results. ``close`` is idempotent, and the
    connection is a context manager whose exit closes it.
    """

    def __init__(self, database: Database) -> None:
        if not isinstance(database, Database):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"expected a ladybug4j.Database, got {type(database).__name__}"
            )
        self._lock = threading.Lock()
        self._results: weakref.WeakSet[QueryResult] = weakref.WeakSet()
        # Handles between prepare and the end of execute, which interrupt() cancels, and those of
        # them interrupt() reached.
        self._executing: set[int] = set()
        self._interrupted: set[int] = set()
        self._closed = False
        self._session = database._add_connection(self)

    def execute(
        self, query: str, parameters: Mapping[str, object] | None = None, *, profile: bool = False
    ) -> QueryResult:
        """Prepares and runs ``query`` and returns its forward-only result stream.

        Query parameters are not supported yet: a non-empty ``parameters`` mapping raises
        ``LBJ-main-client-parameters``; ``None`` and an empty mapping run the query. With
        ``profile=True`` the result keeps the query's execution profile once it is read to its
        end; see :meth:`QueryResult.get_profile`.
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
        with self._lock:
            self._executing.add(handle)
        try:
            failure = None
            try:
                _interrupt.call(lambda: _bridge.run(session, handle), lambda: _bridge.cancel(session, handle))
                reader = _export(session, handle)
            except BaseException as error:
                _close_handle(session, handle)
                # An interrupt between run and export fails the export with an invalid-state error.
                if isinstance(error, QueryCancelledError) or not isinstance(error, Ladybug4jError):
                    raise
                with self._lock:
                    if handle not in self._interrupted:
                        raise
                failure = error_for(
                    "LBJ-processor-execution-cancelled", "the query was interrupted through its connection"
                )
            if failure is not None:
                raise failure
            result = QueryResult(self, session, handle, reader, want_profile=bool(profile))
            with self._lock:
                closed = self._closed
                if not closed:
                    self._results.add(result)
                if handle in self._interrupted:
                    # Java ignores a cancel once production ended; the result still honors it.
                    result._state.interrupted = True
        finally:
            with self._lock:
                self._executing.discard(handle)
                self._interrupted.discard(handle)
        if closed:
            result.close()
            self._require_open()
        return result

    def explain(self, query: str, codegen: bool = False) -> str:
        """The plan of ``query`` as text, without running it.

        By default this is the physical plan; with ``codegen=True`` it is the code generation
        report, which says which parts of the plan are compiled. A query that cannot be
        prepared raises the same error :meth:`execute` raises for it, and a closed connection
        raises ``LBJ-python-connection-closed``.
        """
        if not isinstance(query, str):
            raise Ladybug4jError("LBJ-python-invalid-argument", f"query must be a str, got {type(query).__name__}")
        session = self._require_open()
        # Preparing is not cancellable through a handle, so this calls Java directly, as execute's prepare does.
        table = _stream.import_filled(
            lambda address: _bridge.explain(session, query, 1 if codegen else 0, address)
        ).read_all()
        return "\n".join(table.column("line").to_pylist())

    def interrupt(self) -> None:
        """Cancels every query of the connection that is still running or whose result was
        not read to its end; returns at once, from any thread.

        The interrupted ``execute`` or result read raises ``QueryCancelledError``. Nothing is
        closed: batches already read stay valid, and the connection runs later queries as
        usual. With nothing running, and on a closed connection, it does nothing.
        """
        with self._lock:
            if self._closed:
                return
            executing = list(self._executing)
            self._interrupted.update(executing)
            results = list(self._results)
        # ClientSession.cancel never blocks, so this calls Java directly, also from an event loop.
        for handle in executing:
            try:
                _bridge.cancel(self._session, handle)
            except Ladybug4jError:
                pass  # The handle may close concurrently.
        for result in results:
            result._state.cancel_unless_done()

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
    return _stream.import_filled(lambda address: _bridge.export_stream(session, handle, address))


def _close_handle(session: _bridge.Session, handle: int) -> None:
    try:
        _bridge.close_result(session, handle)
    except Ladybug4jError:
        pass  # The session may have closed the handle already.

