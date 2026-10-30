"""The Textual application: editor, results grid, status bar, and the query and memory workers.

The event loop never calls a blocking Java operation: queries run and are read on a thread
worker, memory status is read on another, and ``Connection.interrupt`` is the only Java call
made on the event loop, because it never waits. Workers hand results to the event loop by
posting messages, which never wait either, so a worker never blocks on the interface.
"""

from __future__ import annotations

import asyncio
import dataclasses
import logging
import time
from pathlib import Path

import pyarrow as pa
from textual import work
from textual.actions import SkipAction
from textual.app import App, ComposeResult
from textual.binding import Binding
from textual.message import Message
from textual.widgets import Footer
from textual.worker import Worker

from ladybug4j import Connection, Database, Ladybug4jError, QueryCancelledError, QueryResult

from .editor import CypherEditor
from .grid import ResultGrid
from .history import History, default_state_directory
from .status import CANCELLED, CANCELLING, CUT, DONE, FAILED, IDLE, RUNNING, Status, StatusBar, memory_summary

logger = logging.getLogger("ladybug4j")

TICK_SECONDS = 0.1
MEMORY_REFRESH_SECONDS = 1.0
# How long quitting waits for a running query to stop after its interrupt.
QUIT_WAIT_SECONDS = 30.0


class SchemaRead(Message):
    def __init__(self, schema: pa.Schema) -> None:
        super().__init__()
        self.schema = schema


class BatchRead(Message):
    def __init__(self, batch: pa.RecordBatch, rows: int) -> None:
        super().__init__()
        self.batch = batch
        self.rows = rows


class QueryEnded(Message):
    def __init__(self, outcome: str, elapsed: float, rows: int, message: str | None) -> None:
        super().__init__()
        self.outcome = outcome
        self.elapsed = elapsed
        self.rows = rows
        self.message = message


class MemoryRead(Message):
    def __init__(self, text: str) -> None:
        super().__init__()
        self.text = text


class TuiApp(App):
    """The interactive terminal application on one open database.

    The application opens one connection of ``database`` and, on quit, closes the shown result,
    that connection, and ``database``.
    """

    TITLE = "ladybug4j"
    ENABLE_COMMAND_PALETTE = False
    CSS = """
    CypherEditor {
        height: 2fr;
    }
    ResultGrid {
        height: 3fr;
        border-top: solid $primary;
    }
    """
    BINDINGS = [
        Binding("ctrl+r", "run", "Run"),
        Binding("f5", "run", "Run", show=False),
        Binding("escape", "cancel", "Cancel", priority=True),
        # Cancels while a query runs; otherwise the editor's copy (SkipAction passes the key on).
        Binding("ctrl+c", "cancel_or_copy", "Cancel", show=False, priority=True),
        Binding("ctrl+p", "history_previous", "Previous"),
        Binding("ctrl+n", "history_next", "Next"),
        Binding("ctrl+q", "quit", "Quit", priority=True),
    ]

    def __init__(self, database: Database, max_rows: int = 10_000, state_dir: Path | None = None) -> None:
        super().__init__()
        self._database = database
        self._max_rows = max_rows
        self._history = History(default_state_directory() if state_dir is None else state_dir)
        self._connection: Connection | None = None
        # The result the query worker reads; closed by the worker, or by quit.
        self._result: QueryResult | None = None
        self._query_worker: Worker | None = None
        self._query_running = False
        self._started = 0.0
        self._status = Status()
        # Set when quitting starts; batches posted after that are dropped, not shown.
        self._quitting = False
        self._resources_closed = False

    def compose(self) -> ComposeResult:
        yield CypherEditor(id="editor")
        yield ResultGrid(id="results")
        yield StatusBar()
        yield Footer()

    def on_mount(self) -> None:
        self._connection = Connection(self._database)
        self.query_one(CypherEditor).focus()
        self._show(state=IDLE)
        self.set_interval(TICK_SECONDS, self._tick)
        self.set_interval(MEMORY_REFRESH_SECONDS, self._refresh_memory_while_running)
        self._read_memory()

    @property
    def running(self) -> bool:
        return self._query_running

    def _show(self, **changes) -> None:
        self._status = dataclasses.replace(self._status, **changes)
        self.query_one(StatusBar).show(self._status)

    def _tick(self) -> None:
        if self._query_running:
            self._show(elapsed=time.perf_counter() - self._started)

    def _refresh_memory_while_running(self) -> None:
        if self._query_running:
            self._read_memory()

    @work(thread=True, exclusive=True, group="memory", exit_on_error=False)
    def _read_memory(self) -> None:
        try:
            text = memory_summary(self._database.memory_status())
        except Ladybug4jError as error:
            # The database closes while quitting.
            logger.debug("reading memory status for the TUI failed: %s", error)
            return
        self.post_message(MemoryRead(text))

    def on_memory_read(self, message: MemoryRead) -> None:
        self._show(memory=message.text)

    def action_run(self) -> None:
        if self._query_running:
            self._show(note="a query is already running")
            return
        editor = self.query_one(CypherEditor)
        statement = editor.statement_to_run()
        if statement is None:
            self._show(note="nothing to run")
            return
        self._history.append(statement)
        self.query_one(ResultGrid).clear()
        self._query_running = True
        self._started = time.perf_counter()
        self._show(state=RUNNING, elapsed=0.0, rows=0, note="")
        self._query_worker = self._run_query(statement)

    @work(thread=True, exclusive=True, group="query", exit_on_error=False)
    def _run_query(self, statement: str) -> None:
        connection = self._connection
        rows, outcome, message = 0, DONE, None
        result = None
        try:
            result = connection.execute(statement)
            self._result = result
            self.post_message(SchemaRead(result.get_schema()))
            while True:
                batch = result.read_next_batch()
                if batch is None:
                    break
                if rows == self._max_rows:
                    # A batch beyond the cap: the result had more rows than the cap.
                    outcome = CUT
                    break
                if rows + batch.num_rows > self._max_rows:
                    # Rows of this batch beyond the cap are dropped, so the result is cut.
                    kept = self._max_rows - rows
                    rows = self._max_rows
                    self.post_message(BatchRead(batch.slice(0, kept), rows))
                    outcome = CUT
                    break
                rows += batch.num_rows
                self.post_message(BatchRead(batch, rows))
        except QueryCancelledError:
            outcome = CANCELLED
        except Ladybug4jError as error:
            outcome, message = FAILED, f"{error.code}: {error.message}"
        except Exception as error:  # The interface must leave the running state in any case.
            logger.exception("the TUI query worker failed")
            outcome, message = FAILED, f"unexpected failure: {type(error).__name__}: {error}"
        finally:
            if result is not None:
                # Cancels the rest of a cut query; a no-op for a result read to its end.
                result.close()
            self._result = None
        self.post_message(QueryEnded(outcome, time.perf_counter() - self._started, rows, message))

    def on_schema_read(self, message: SchemaRead) -> None:
        if not self._quitting:
            self.query_one(ResultGrid).show_schema(message.schema)

    def on_batch_read(self, message: BatchRead) -> None:
        if self._quitting:
            return
        self.query_one(ResultGrid).add_batch(message.batch)
        self._show(rows=message.rows)

    def on_query_ended(self, message: QueryEnded) -> None:
        self._query_running = False
        grid = self.query_one(ResultGrid)
        if message.outcome == CANCELLED:
            grid.clear()
        elif message.outcome == FAILED:
            grid.show_message(message.message)
        self._show(state=message.outcome, elapsed=message.elapsed, rows=message.rows, max_rows=self._max_rows, note="")
        self._read_memory()

    def action_cancel(self) -> None:
        if self._query_running and self._status.state == RUNNING:
            self._connection.interrupt()
            self._show(state=CANCELLING)

    def action_cancel_or_copy(self) -> None:
        if not self._query_running:
            raise SkipAction()
        self.action_cancel()

    def action_history_previous(self) -> None:
        self._recall(self._history.previous())

    def action_history_next(self) -> None:
        self._recall(self._history.next())

    def _recall(self, entry: str | None) -> None:
        if entry is None:
            return
        editor = self.query_one(CypherEditor)
        editor.load_text(entry)
        editor.move_cursor(editor.document.end)

    async def action_quit(self) -> None:
        if self._quitting:
            return
        self._quitting = True
        if self._query_running:
            self._connection.interrupt()
            self._show(state=CANCELLING)
            # Polls, so the event loop keeps handling keys and redrawing meanwhile.
            deadline = time.monotonic() + QUIT_WAIT_SECONDS
            worker = self._query_worker
            while worker is not None and not worker.is_finished and time.monotonic() < deadline:
                await asyncio.sleep(TICK_SECONDS)
        # Drops the shown batches, which hold result memory until they are released.
        self.query_one(ResultGrid).clear()
        # Closing may wait for a read that has not stopped yet, so it runs off the event loop.
        await asyncio.to_thread(self.close_all)
        self.exit()

    def close_all(self) -> None:
        """Closes the shown result, the connection, and the database; idempotent."""
        if self._resources_closed:
            return
        self._resources_closed = True
        result = self._result
        if result is not None:
            result.close()
        if self._connection is not None:
            self._connection.close()
        self._database.close()

    def on_unmount(self) -> None:
        self.close_all()
