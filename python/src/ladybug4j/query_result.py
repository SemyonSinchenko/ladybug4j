"""The forward-only result stream of one query."""

from __future__ import annotations

import re
import threading
import time
import weakref

import pyarrow as pa

from . import _bridge, _interrupt, _jvm, _stream
from ._values import _holds
from .errors import Ladybug4jError, UnsupportedFeatureError, error_for

_CODE = re.compile(r"LBJ-[a-z0-9]+(?:-[a-z0-9]+)*")
_WHOLE = "WHOLE"
PROFILE_RETRY_SECONDS = 0.01
_BATCHES = "BATCHES"


class QueryResult:
    """The exported Arrow stream of one executed query, read at most once.

    The result holds the query's stream from ``execute`` until it is read to its end or
    closed. Read it either whole, with ``get_as_arrow``, ``get_as_df``, or ``get_as_pl``, or
    batch by batch with ``read_next_batch``; a second whole read, or mixing the two ways,
    raises ``LBJ-python-result-consumed``. Closing an unread or partly read result cancels its
    query; ``close`` may be called from any thread, also while another thread reads. Tables
    and batches read from it stay valid after the result, its connection, and its database are
    closed. ``close`` is idempotent, and the result is a context manager whose exit closes it.
    """

    def __init__(
        self,
        connection: object,
        session: _bridge.Session,
        handle: int,
        reader: pa.RecordBatchReader,
        want_profile: bool = False,
    ) -> None:
        # Keeps the connection, and with it the database's reference to this result, alive, so
        # closing the database closes the result even when the caller dropped the connection.
        self._connection = connection
        self._lock = threading.Lock()
        self._mode: str | None = None
        self._schema = reader.schema
        self._state = _ResultState(session, handle, reader, want_profile)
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
        self._consume(_WHOLE)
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
        """Reads the whole result into a ``polars.DataFrame``.

        polars cannot hold intervals: a result with an interval column, also inside a list or
        struct, raises ``LBJ-python-polars-interval`` and stays unread.
        """
        try:
            import polars
        except ImportError:
            raise _missing("polars") from None
        for field in self.get_schema():
            if _holds(field.type, pa.types.is_interval):
                raise UnsupportedFeatureError(
                    "LBJ-python-polars-interval",
                    f"polars cannot read intervals, and column {field.name} holds them;"
                    " use get_as_arrow or get_as_df",
                )
        return polars.from_arrow(self.get_as_arrow())

    def read_next_batch(self) -> pa.RecordBatch | None:
        """The next batch of the result as a ``pyarrow.RecordBatch``, without copying, or
        ``None`` once the result was read to its end.

        At the end the result closes itself, and every further call returns ``None``. A call
        after the result was closed before its end raises ``LBJ-processor-execution-cancelled``,
        and one after a whole read raises ``LBJ-python-result-consumed``. A failed or
        interrupted read closes the result.
        """
        self._consume(_BATCHES)
        state = self._state
        if state.ended:
            return None
        try:
            batch = _interrupt.call(state.read_next, state._cancel)
        except BaseException:
            self.close()
            raise
        if batch is None:
            state.end()
            self.close()
        return batch

    def get_profile(self) -> pa.Table:
        """The query's execution profile, for a result of ``execute(query, profile=True)`` that
        was read to its end; also after the result closed.

        The table has the columns ``pipeline``, ``operator``, ``operator_name``, ``metric``,
        and ``value``. Each pipeline has its own rows, with operator ``-1``: ``wall_nanos``,
        ``cpu_nanos``, ``workers``, and ``memory_high_water_bytes``; then each of its operators
        has one row per metric, such as ``time_nanos`` and ``output_rows``. Raises
        ``LBJ-python-profile-unavailable`` when the profile was not requested, the result was
        not read to its end, or the engine did not provide it.
        """
        state = self._state
        if not state.want_profile:
            raise Ladybug4jError(
                "LBJ-python-profile-unavailable",
                "the profile was not requested; execute the query with profile=True",
            )
        if state.profile is not None:
            return state.profile
        if state.profile_failure is not None:
            raise Ladybug4jError("LBJ-python-profile-unavailable", state.profile_failure)
        raise Ladybug4jError(
            "LBJ-python-profile-unavailable",
            "the result was not read to its end, so the query has no profile",
        )

    def _consume(self, mode: str) -> None:
        with self._lock:
            if self._mode is not None and not (self._mode == mode == _BATCHES):
                raise Ladybug4jError(
                    "LBJ-python-result-consumed",
                    "the result was already read; a result is a forward-only stream that is "
                    "read at most once, either whole or batch by batch",
                )
            self._mode = mode

    def close(self) -> None:
        """Cancels the query unless it was read to its end, and releases the stream."""
        self._finalizer()

    def __enter__(self) -> QueryResult:
        return self

    def __exit__(self, *exc_info: object) -> None:
        self.close()


class _ResultState:
    """What a result releases; separate from it so its finalizer holds no reference to it.

    ``read_lock`` is held around every read of the reader, so ``close`` on another thread
    never closes the reader under a read. ``close`` cancels first, which ends a waiting read,
    then waits for the read lock; if that wait times out, it leaves ``close_pending`` and the
    reading thread closes the reader when its read returns. The reader is closed only while
    the read lock is held, so it is closed exactly once.
    """

    def __init__(
        self, session: _bridge.Session, handle: int, reader: pa.RecordBatchReader, want_profile: bool = False
    ) -> None:
        self.session = session
        self.handle = handle
        self.reader = reader
        self.ended = False
        self.want_profile = want_profile
        self.profile: pa.Table | None = None
        self.profile_failure: str | None = None
        self.closed = False
        # Set by Connection.interrupt(); Java ignores a cancel once production ended.
        self.interrupted = False
        self.close_pending = False
        self.lock = threading.Lock()
        self.read_lock = threading.Lock()

    def read_all(self) -> list[pa.RecordBatch]:
        batches = []
        while True:
            batch = _interrupt.call(self.read_next, self._cancel)
            if batch is None:
                self.end()
                return batches
            batches.append(batch)

    def end(self) -> None:
        """Marks the stream as read to its end and, if wanted, captures the profile before the
        result closes its handle, which drops the profile in Java."""
        self.ended = True
        if self.want_profile:
            self.capture_profile()

    def capture_profile(self) -> None:
        """Imports the profile on the reading thread, never in the finalizer.

        Java keeps the profile when production ends, which may follow the end of the stream
        slightly, so ``LBJ-client-invalid-state`` is retried within a bound.
        """
        deadline = time.monotonic() + _interrupt.CANCEL_WAIT_SECONDS
        while True:
            try:
                self.profile = _stream.import_filled(
                    lambda address: _bridge.profile(self.session, self.handle, address)
                ).read_all()
                return
            except Ladybug4jError as error:
                if error.code != "LBJ-client-invalid-state" or time.monotonic() > deadline:
                    self.profile_failure = f"the engine did not provide the profile: {error}"
                    return
            time.sleep(PROFILE_RETRY_SECONDS)

    def read_next(self) -> pa.RecordBatch | None:
        with self.read_lock:
            try:
                return self._read_next()
            finally:
                with self.lock:
                    pending = self.close_pending
                if pending:
                    self._close_reader()

    def _read_next(self) -> pa.RecordBatch | None:
        if self.interrupted:
            raise error_for(
                "LBJ-processor-execution-cancelled",
                "the query was interrupted through its connection before its result was read to its end",
            )
        reader = self.reader
        if reader is None or self.closed:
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

    def cancel_unless_done(self) -> None:
        """Cancels the query unless its stream ended or the result was closed; never waits."""
        if self.ended or self.closed:
            return
        self.interrupted = True
        try:
            self._cancel()
        except Ladybug4jError:
            pass  # The handle may close concurrently.

    def _close_reader(self) -> None:
        """Closes the reader once; the caller holds ``read_lock``."""
        with self.lock:
            reader = self.reader
            self.reader = None
        if reader is not None:
            # Releases the stream; arrays already handed out stay valid until released.
            reader.close()

    def close(self) -> None:
        with self.lock:
            if self.closed:
                return
            self.closed = True
        try:
            if not self.ended:
                try:
                    self._cancel()
                except Ladybug4jError:
                    pass  # The session or the handle may be closed already.
            if self.read_lock.acquire(timeout=_interrupt.CANCEL_WAIT_SECONDS):
                try:
                    self._close_reader()
                finally:
                    self.read_lock.release()
            else:
                with self.lock:
                    self.close_pending = True
                # The read may have returned between the timeout and the flag.
                if self.read_lock.acquire(blocking=False):
                    try:
                        self._close_reader()
                    finally:
                        self.read_lock.release()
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
    # Arrow Java's stream error text appends the Java stack trace to the message.
    message = text[match.end() :].split("\n\tat ", 1)[0].lstrip(": ").strip() or text
    return error_for(match.group(0), message)


def _missing(package: str) -> Ladybug4jError:
    return Ladybug4jError(
        "LBJ-python-optional-dependency",
        f"{package} is not installed; install it with the extra: pip install 'ladybug4j[{package}]'",
    )
