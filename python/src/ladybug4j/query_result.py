"""The forward-only result stream of one query."""

from __future__ import annotations

import re
import threading
import weakref

import pyarrow as pa

from . import _bridge, _interrupt, _jvm
from .errors import Ladybug4jError, error_for

_CODE = re.compile(r"LBJ-[a-z0-9]+(?:-[a-z0-9]+)*")


class QueryResult:
    """The exported Arrow stream of one executed query, read at most once.

    The result holds the query's stream from ``execute`` until it is read to its end or
    closed. ``get_as_arrow``, ``get_as_df``, and ``get_as_pl`` each read the whole stream,
    and a second read raises ``LBJ-python-result-consumed``. Closing an unread or partly read
    result cancels its query. Tables read from it stay valid after the result, its
    connection, and its database are closed. ``close`` is idempotent, and the result is a
    context manager whose exit closes it.
    """

    def __init__(
        self, connection: object, session: _bridge.Session, handle: int, reader: pa.RecordBatchReader
    ) -> None:
        # Keeps the connection, and with it the database's reference to this result, alive, so
        # closing the database closes the result even when the caller dropped the connection.
        self._connection = connection
        self._lock = threading.Lock()
        self._consumed = False
        self._schema = reader.schema
        self._state = _ResultState(session, handle, reader)
        # Releases the stream and the handle if the result is dropped without close; it never
        # waits on the JVM, because closing an exported handle only removes it.
        self._finalizer = weakref.finalize(self, self._state.close)

    def get_column_names(self) -> list[str]:
        """The result's column names, in order; reads nothing."""
        return list(self._schema.names)

    def get_schema(self) -> pa.Schema:
        """The result's Arrow schema; reads nothing."""
        return self._schema

    def get_as_arrow(self, chunk_size: int | None = None) -> pa.Table:
        """Reads the whole result into a ``pyarrow.Table`` and closes the result.

        Without ``chunk_size``, each exported batch becomes one chunk, without copying. A
        positive ``chunk_size`` splits larger batches into zero-copy slices of at most that
        many rows and never merges batches. ``0`` or ``-1`` returns one chunk, which pyarrow
        builds by copying.
        """
        if chunk_size is not None and (
            isinstance(chunk_size, bool) or not isinstance(chunk_size, int) or chunk_size < -1
        ):
            raise Ladybug4jError(
                "LBJ-python-invalid-argument",
                f"chunk_size must be None, -1, 0, or a positive int, got {chunk_size!r}",
            )
        self._consume()
        try:
            batches = self._state.read_all()
        finally:
            self.close()
        if chunk_size is not None and chunk_size > 0:
            batches = [
                batch.slice(offset, chunk_size)
                for batch in batches
                for offset in range(0, batch.num_rows, chunk_size)
            ]
        table = pa.Table.from_batches(batches, schema=self._schema)
        if chunk_size in (0, -1):
            table = table.combine_chunks()
        return table

    def get_as_df(self):
        """Reads the whole result into a ``pandas.DataFrame``; the conversion copies."""
        try:
            import pandas  # noqa: F401
        except ImportError:
            raise _missing("pandas") from None
        return self.get_as_arrow().to_pandas()

    def get_as_pl(self):
        """Reads the whole result into a ``polars.DataFrame``."""
        try:
            import polars
        except ImportError:
            raise _missing("polars") from None
        return polars.from_arrow(self.get_as_arrow())

    def _consume(self) -> None:
        with self._lock:
            if self._consumed:
                raise Ladybug4jError(
                    "LBJ-python-result-consumed",
                    "the result was already read; a result is a forward-only stream that is "
                    "read at most once",
                )
            self._consumed = True

    def close(self) -> None:
        """Cancels the query unless it was read to its end, and releases the stream."""
        self._finalizer()

    def __enter__(self) -> QueryResult:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()


class _ResultState:
    """What a result releases; separate from it so its finalizer holds no reference to it."""

    def __init__(self, session: _bridge.Session, handle: int, reader: pa.RecordBatchReader) -> None:
        self.session = session
        self.handle = handle
        self.reader = reader
        self.ended = False
        self.lock = threading.Lock()

    def read_all(self) -> list[pa.RecordBatch]:
        batches = []
        while True:
            batch = _interrupt.call(self._read_next, self._cancel)
            if batch is None:
                self.ended = True
                return batches
            batches.append(batch)

    def _read_next(self) -> pa.RecordBatch | None:
        reader = self.reader
        if reader is None:
            raise error_for(
                "LBJ-processor-execution-cancelled",
                "the result was closed before it was read to its end; closing a result, its "
                "connection, or its database cancels its query",
            )
        failure = None
        try:
            return reader.read_next_batch()
        except StopIteration:
            return None
        except (pa.ArrowException, OSError) as error:
            failure = stream_error(str(error))
        raise failure

    def _cancel(self) -> None:
        _bridge.cancel(self.session, self.handle)

    def close(self) -> None:
        with self.lock:
            reader = self.reader
            if reader is None:
                return
            self.reader = None
        try:
            if not self.ended:
                try:
                    self._cancel()
                except Ladybug4jError:
                    pass  # The session or the handle may be closed already.
            # Releases the stream; arrays already handed out stay valid until released.
            reader.close()
        finally:
            try:
                _bridge.close_result(self.session, self.handle)
            except Ladybug4jError:
                pass  # Database close may have closed the handle already.


def stream_error(text: str) -> Ladybug4jError:
    """The package error of a stream failure whose text carries a stable diagnostic."""
    match = _CODE.search(text)
    if match is None:
        return Ladybug4jError(
            "LBJ-python-arrow-import", f"reading the result stream failed: {text} {_jvm.log_hint()}"
        )
    message = text[match.end() :].lstrip(": ").strip() or text
    return error_for(match.group(0), message)


def _missing(package: str) -> Ladybug4jError:
    return Ladybug4jError(
        "LBJ-python-optional-dependency",
        f"{package} is not installed; install it with the extra: pip install 'ladybug4j[{package}]'",
    )
