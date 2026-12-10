"""A connection that executes queries on a database."""

from __future__ import annotations

import datetime
import decimal
import uuid
import threading
import weakref
from collections.abc import Mapping

import pyarrow as pa

from . import _bridge, _interrupt, _stream
from .database import Database
from .errors import Ladybug4jError, QueryCancelledError, QueryError, UnsupportedFeatureError, error_for
from .query_result import QueryResult


_INT64_MIN = -(2**63)
_INT64_MAX = 2**63 - 1
_INT128_MIN = -(2**127)
_INT128_MAX = 2**127 - 1
_MAX_DECIMAL_PRECISION = 38


def _decimal_parameter(name: str, value: decimal.Decimal) -> tuple[int, int, int]:
    """The scaled integer, precision and scale of ``value``, by the Java ``BigDecimal`` rule.

    The scale is ``max(-exponent, 0)``; the precision is ``max(digits, scale, 1)``, where ``digits``
    counts the digits of the scaled integer at that scale.
    """
    if not value.is_finite():
        raise QueryError("LBJ-python-parameter-range", f"parameter {name} is {value}, which is not a finite decimal")
    sign, digits, exponent = value.as_tuple()
    unscaled = int("".join(map(str, digits)) or "0")
    if exponent > 0:
        unscaled *= 10**exponent
    scale = max(-exponent, 0)
    precision = max(len(str(unscaled)), scale, 1)
    if precision > _MAX_DECIMAL_PRECISION:
        raise QueryError(
            "LBJ-python-parameter-range",
            f"parameter {name} is {value}, which needs more than {_MAX_DECIMAL_PRECISION} digits",
        )
    return (-unscaled if sign else unscaled), precision, scale
_EPOCH = datetime.date(1970, 1, 1)
_NAIVE_EPOCH = datetime.datetime(1970, 1, 1)
_UTC_EPOCH = datetime.datetime(1970, 1, 1, tzinfo=datetime.timezone.utc)
_MICROSECOND = datetime.timedelta(microseconds=1)


def _timestamp_parameter(value: datetime.datetime) -> tuple[str, int]:
    """The type name and microseconds since the epoch of ``value``: a naive datetime is a
    ``TIMESTAMP``, an aware one a ``TIMESTAMP_TZ`` at the same instant in UTC. Every datetime fits,
    and the difference of datetimes is exact."""
    if value.utcoffset() is None:
        return "TIMESTAMP", (value - _NAIVE_EPOCH) // _MICROSECOND
    return "TIMESTAMP_TZ", (value - _UTC_EPOCH) // _MICROSECOND


def _parameter_values(parameters: Mapping[str, object] | None) -> list[tuple[str, str, object]]:
    """Maps parameter values to ``(kind, name, value)`` triples before anything is prepared."""
    if not parameters:
        return []
    values = []
    for name, value in parameters.items():
        if not isinstance(name, str):
            raise TypeError(f"parameter names must be str, got {type(name).__name__}")
        # bool is a subclass of int, and datetime.datetime of datetime.date: test them first.
        if value is None:
            values.append(("null", name, None))
        elif isinstance(value, bool):
            values.append(("bool", name, value))
        elif isinstance(value, int):
            if _INT64_MIN <= value <= _INT64_MAX:
                values.append(("int64", name, value))
            elif _INT128_MIN <= value <= _INT128_MAX:
                values.append(("int128", name, value))
            else:
                raise QueryError(
                    "LBJ-python-parameter-range",
                    f"parameter {name} is {value}, which is outside the 128-bit integer range",
                )
        elif isinstance(value, float):
            values.append(("double", name, value))
        elif isinstance(value, decimal.Decimal):
            values.append(("decimal", name, _decimal_parameter(name, value)))
        elif isinstance(value, str):
            try:
                value.encode("utf-8")
            except UnicodeEncodeError:
                raise Ladybug4jError(
                    "LBJ-python-invalid-argument", f"parameter {name} is not valid Unicode text"
                ) from None
            values.append(("string", name, value))
        elif isinstance(value, datetime.datetime):
            values.append(("timestamp", name, _timestamp_parameter(value)))
        elif isinstance(value, datetime.date):
            values.append(("date", name, (value - _EPOCH).days))
        elif isinstance(value, datetime.timedelta):
            values.append(("interval", name, (0, value.days, value.seconds * 1_000_000 + value.microseconds)))
        elif isinstance(value, uuid.UUID):
            values.append(("uuid", name, value.int))
        elif isinstance(value, (bytes, bytearray, memoryview)):
            values.append(("blob", name, bytes(value)))
        elif isinstance(value, (list, tuple)):
            values.append(("list", name, _list_nodes(name, value)))
        else:
            raise UnsupportedFeatureError(
                "LBJ-main-client-parameter-types",
                f"parameter {name} has the type {type(value).__name__}; supported are None, bool,"
                " int, float, decimal.Decimal, str, bytes, uuid.UUID, datetime.date, datetime.datetime,"
                " datetime.timedelta, and lists of None, bool, int, float, str and lists",
            )
    return values


_LIST_NULL, _LIST_BOOL, _LIST_INT64, _LIST_DOUBLE, _LIST_STRING, _LIST = range(6)


def _list_nodes(name: str, value: list | tuple) -> tuple[list, list, list, list, bytes, list]:
    """A list parameter as nodes in pre-order: kinds, element counts, integer and floating values,
    UTF-8 bytes and each node's running end in them. The engine types the list as Ladybug does."""
    kinds: list[int] = []
    sizes: list[int] = []
    longs: list[int] = []
    doubles: list[float] = []
    ends: list[int] = []
    text = bytearray()

    def add(element: object) -> None:
        kind, size, integer, floating = _LIST_NULL, 0, 0, 0.0
        if element is None:
            pass
        elif isinstance(element, bool):
            kind, integer = _LIST_BOOL, int(element)
        elif isinstance(element, int):
            if not _INT64_MIN <= element <= _INT64_MAX:
                raise QueryError(
                    "LBJ-python-parameter-range",
                    f"parameter {name} holds {element}, which is outside the 64-bit integer range",
                )
            kind, integer = _LIST_INT64, element
        elif isinstance(element, float):
            kind, floating = _LIST_DOUBLE, element
        elif isinstance(element, str):
            try:
                text.extend(element.encode("utf-8"))
            except UnicodeEncodeError:
                raise Ladybug4jError(
                    "LBJ-python-invalid-argument", f"parameter {name} holds text that is not valid Unicode"
                ) from None
            kind = _LIST_STRING
        elif isinstance(element, (list, tuple)):
            kind, size = _LIST, len(element)
        else:
            raise UnsupportedFeatureError(
                "LBJ-main-client-parameter-types",
                f"parameter {name} holds a {type(element).__name__}; list elements can be None, bool,"
                " int, float, str and lists",
            )
        kinds.append(kind)
        sizes.append(size)
        longs.append(integer)
        doubles.append(floating)
        ends.append(len(text))
        if kind == _LIST:
            for child in element:
                add(child)

    add(value)
    return kinds, sizes, longs, doubles, bytes(text), ends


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
        self._time_zone = "UTC"
        self._session = database._add_connection(self)

    def execute(
        self, query: str, parameters: Mapping[str, object] | None = None, *, profile: bool = False
    ) -> QueryResult:
        """Prepares and runs ``query`` and returns its forward-only result stream.

        ``parameters`` maps names to values for ``$name`` in the query: ``None``, ``bool``,
        ``int`` (up to 128-bit), ``float``, ``decimal.Decimal`` (up to 38 digits), ``str``,
        ``datetime.date``, ``datetime.datetime`` (one with a time zone is passed as the same
        moment in UTC), ``datetime.timedelta``, ``bytes``, ``uuid.UUID``, and lists (or tuples)
        of ``None``, ``bool``, ``int``, ``float``, ``str`` and lists, typed as Ladybug types
        them: ``[1, 2.5]`` is a list of doubles. ``None`` or an empty mapping runs the
        query without values. With ``profile=True`` the result keeps the query's execution
        profile once it is read to its end; see :meth:`QueryResult.get_profile`.

        Example: ``connection.execute("MATCH (p:Person) WHERE p.ID = $id RETURN p.ID", {"id": 42})``
        """
        values = _parameter_values(parameters)
        if not isinstance(query, str):
            raise Ladybug4jError("LBJ-python-invalid-argument", f"query must be a str, got {type(query).__name__}")
        session = self._require_open()
        handle = _bridge.prepare(session, query, values, self._time_zone)
        with self._lock:
            self._executing.add(handle)
        try:
            failure = None
            try:
                _interrupt.call(
                    lambda: _bridge.run(session, handle, bool(profile)), lambda: _bridge.cancel(session, handle)
                )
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
            lambda address: _bridge.explain(
                session, query, 1 if codegen else 0, address, self._time_zone
            )
        ).read_all()
        return "\n".join(table.column("line").to_pylist())

    @property
    def time_zone(self) -> str:
        """The time zone of this connection's queries, ``"UTC"`` by default.

        Set it to a region such as ``"Europe/Amsterdam"`` or an offset such as ``"+05:30"``.
        An invalid zone raises an error and leaves the current one in place.
        """
        self._require_open()
        return self._time_zone

    @time_zone.setter
    def time_zone(self, zone: str) -> None:
        if not isinstance(zone, str):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument", f"expected a time zone name, got {type(zone).__name__}"
            )
        _bridge.validate_time_zone(self._require_open(), zone)
        self._time_zone = zone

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

