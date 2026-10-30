"""The Textual application: editor, schema browser, tabs, status bar, help line, and the workers.

The event loop never calls a blocking Java operation: queries run and are read on a thread
worker, and the memory status, catalog, completions, and explanations are read on their own
thread workers, which convert each table into the values shown and drop it there.
``Connection.interrupt`` is the only Java call made on the event loop, because it never waits.
Workers hand results to the event loop by posting messages, which never wait either, so a
worker never blocks on the interface.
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
from textual.containers import Horizontal, Vertical
from textual.message import Message
from textual.timer import Timer
from textual.widget import Widget
from textual.widgets import TabbedContent, TabPane, Tabs, TextArea, Tree
from textual.worker import Worker

from ladybug4j import Connection, Database, Ladybug4jError, QueryCancelledError, QueryResult

from . import keys, profile
from .completion import Candidate, CompletionMenu, CompletionRequest, location_of, triggers_completion
from .editor import CypherEditor
from .grid import ResultGrid
from .help import HelpLine, KeyMapScreen
from .history import History, default_state_directory
from .panes import ExplainPane, MemoryPane, Pane, ProfilePane
from .schema import SchemaTree
from .statements import statement_span
from .status import (
    CANCELLED,
    CANCELLING,
    CUT,
    DONE,
    FAILED,
    IDLE,
    RUNNING,
    Status,
    StatusBar,
    memory_lines,
    memory_summary,
)

logger = logging.getLogger("ladybug4j")

TICK_SECONDS = 0.1
MEMORY_REFRESH_SECONDS = 1.0
# How long quitting waits for a running query to stop after its interrupt.
QUIT_WAIT_SECONDS = 30.0
# Typing must pause this long before completions are requested.
COMPLETION_PAUSE_SECONDS = 0.15

# Tab pane IDs and the IDs of the widgets inside them, in tab order.
TABS = (("tab-results", "results"), ("tab-explain", "explain"), ("tab-profile", "profile"), ("tab-memory", "memory"))

NO_PROFILE = {
    CUT: "No profile: the result was cut at the row limit, so it was not read to its end.",
    CANCELLED: "No profile: the query was cancelled.",
    FAILED: "No profile: the last query failed.",
}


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


class ProfileRead(Message):
    """The profile rows of a query read to its end, or why there are none."""

    def __init__(self, rows: list[dict] | None, first_batch: float | None, total: float, reason: str | None) -> None:
        super().__init__()
        self.rows = rows
        self.first_batch = first_batch
        self.total = total
        self.reason = reason


class MemoryRead(Message):
    def __init__(self, rows: list[dict]) -> None:
        super().__init__()
        self.rows = rows


class CatalogRead(Message):
    def __init__(self, rows: list[dict] | None, error: str | None) -> None:
        super().__init__()
        self.rows = rows
        self.error = error


class CompletionsRead(Message):
    def __init__(self, request: CompletionRequest, candidates: list[Candidate]) -> None:
        super().__init__()
        self.request = request
        self.candidates = candidates


class ExplainRead(Message):
    def __init__(self, title: str, text: str | None, error: str | None) -> None:
        super().__init__()
        self.title = title
        self.text = text
        self.error = error


class TuiApp(App):
    """The interactive terminal application on one open database.

    The application opens one connection of ``database`` and, on quit, closes the shown result,
    that connection, and ``database``.
    """

    TITLE = "ladybug4j"
    ENABLE_COMMAND_PALETTE = False
    CSS = """
    Screen {
        layers: base overlay;
    }
    #main {
        height: 1fr;
    }
    SchemaTree {
        width: 36;
        display: none;
        border-right: solid $primary;
    }
    CypherEditor {
        height: 2fr;
    }
    TabbedContent {
        height: 3fr;
    }
    TabbedContent > ContentSwitcher {
        height: 1fr;
    }
    TabPane {
        height: 1fr;
        padding: 0;
    }
    """
    BINDINGS = keys.bindings(keys.GLOBAL) + keys.bindings(keys.COMPLETION)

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
        self._completion_timer: Timer | None = None
        # The latest completion request; candidates of older ones are dropped.
        self._completion_generation = 0
        # The test seam for "at most one request per pause".
        self.completion_requests = 0

    def compose(self) -> ComposeResult:
        with Horizontal(id="main"):
            yield SchemaTree(id="schema")
            with Vertical():
                yield CypherEditor(id="editor")
                with TabbedContent(id="tabs", initial="tab-results"):
                    with TabPane("Results", id="tab-results"):
                        yield ResultGrid(id="results")
                    with TabPane("Explain", id="tab-explain"):
                        yield ExplainPane(id="explain")
                    with TabPane("Profile", id="tab-profile"):
                        yield ProfilePane(id="profile")
                    with TabPane("Memory", id="tab-memory"):
                        yield MemoryPane(id="memory")
        yield StatusBar()
        yield HelpLine()
        yield CompletionMenu(id="completion")

    def on_mount(self) -> None:
        self._connection = Connection(self._database)
        # F6 reaches the tabs' content, so the tab bar itself is skipped.
        self.query_one(TabbedContent).query_one(Tabs).can_focus = False
        self.query_one(CypherEditor).focus()
        self.watch(self.screen, "focused", self._focus_changed, init=False)
        self._show(state=IDLE)
        self.set_interval(TICK_SECONDS, self._tick)
        self.set_interval(MEMORY_REFRESH_SECONDS, self._refresh_memory_while_running)
        self._read_memory()
        self._read_catalog()

    # Handlers of worker messages and timers return once the app stops running: Textual removes
    # the screens before it drops the messages still queued.

    @property
    def running(self) -> bool:
        return self._query_running

    @property
    def _menu(self) -> CompletionMenu:
        return self.query_one(CompletionMenu)

    def _key_map_open(self) -> bool:
        return isinstance(self.screen, KeyMapScreen)

    def _show(self, **changes) -> None:
        self._status = dataclasses.replace(self._status, **changes)
        self.query_one(StatusBar).show(self._status)

    def _tick(self) -> None:
        if not self.is_running:
            return
        if self._query_running:
            self._show(elapsed=time.perf_counter() - self._started)

    # Regions, focus, and help.

    def focus_region(self) -> str:
        """The key table region of the moment: the open completion menu, else the focused widget's."""
        if self._menu.is_open:
            return keys.COMPLETION
        focused = self.screen.focused if not self._key_map_open() else None
        if isinstance(focused, CypherEditor):
            return keys.EDITOR
        if isinstance(focused, ResultGrid):
            return keys.RESULTS
        if isinstance(focused, SchemaTree):
            return keys.SCHEMA
        if isinstance(focused, Pane):
            return keys.PANE
        return keys.GLOBAL

    def _refresh_help(self) -> None:
        self.query_one(HelpLine).show(self.focus_region())

    def _focus_changed(self, focused: Widget | None) -> None:
        if not isinstance(focused, CypherEditor):
            self._close_menu()
        self._refresh_help()

    def _active_content(self) -> Widget:
        active = self.query_one(TabbedContent).active
        return self.query_one(f"#{dict(TABS)[active]}")

    def _regions(self) -> list[Widget]:
        regions: list[Widget] = [self.query_one(CypherEditor)]
        tree = self.query_one(SchemaTree)
        if tree.display:
            regions.append(tree)
        regions.append(self._active_content())
        return regions

    def _move_focus(self, step: int) -> None:
        if self._key_map_open():
            return
        regions = self._regions()
        focused = self.focused
        index = next(
            (i for i, region in enumerate(regions) if focused is not None and (focused is region or region in focused.ancestors)),
            -1 if step > 0 else 0,
        )
        regions[(index + step) % len(regions)].focus()

    def action_focus_next_region(self) -> None:
        self._move_focus(1)

    def action_focus_previous_region(self) -> None:
        self._move_focus(-1)

    def _activate_tab(self, tab: str) -> None:
        tabs = self.query_one(TabbedContent)
        if tabs.active == tab:
            return
        content_had_focus = self.focused is self._active_content()
        tabs.active = tab
        if content_had_focus:
            self._active_content().focus()

    def action_next_tab(self) -> None:
        if self._key_map_open():
            return
        order = [tab for tab, _ in TABS]
        active = self.query_one(TabbedContent).active
        self._activate_tab(order[(order.index(active) + 1) % len(order)])

    def on_tabbed_content_tab_activated(self, event: TabbedContent.TabActivated) -> None:
        if event.pane.id == "tab-memory":
            self._read_memory()

    def action_key_map(self) -> None:
        if self._key_map_open():
            return
        region = self.focus_region()
        # The menu's keys act in the editor whenever the menu is open.
        regions = {
            keys.EDITOR: [keys.EDITOR, keys.COMPLETION],
            keys.COMPLETION: [keys.COMPLETION, keys.EDITOR],
            keys.GLOBAL: [],
        }.get(region, [region])
        self._close_menu()
        self.push_screen(KeyMapScreen(regions))

    # Memory.

    def _refresh_memory_while_running(self) -> None:
        if not self.is_running:
            return
        if self._query_running:
            self._read_memory()

    @work(thread=True, exclusive=True, group="memory", exit_on_error=False)
    def _read_memory(self) -> None:
        try:
            rows = self._database.memory_status().to_pylist()
        except Ladybug4jError as error:
            # The database closes while quitting.
            logger.debug("reading memory status for the TUI failed: %s", error)
            return
        self.post_message(MemoryRead(rows))

    def on_memory_read(self, message: MemoryRead) -> None:
        if not self.is_running:
            return
        self._show(memory=memory_summary(message.rows))
        self.query_one(MemoryPane).show("\n".join(memory_lines(message.rows, self.query_one(ResultGrid).shown())))

    def action_close_result(self) -> None:
        if self._query_running:
            self._show(note="a query is running")
            return
        # The worker closed the result already; dropping the batches releases their memory.
        self.query_one(ResultGrid).clear()
        self._show(note="")
        self._read_memory()

    # Queries.

    def action_run(self) -> None:
        if self._query_running:
            self._show(note="a query is already running")
            return
        editor = self.query_one(CypherEditor)
        statement = editor.statement_to_run()
        if statement is None:
            self._show(note="nothing to run")
            return
        self._close_menu()
        self._history.append(statement)
        self.query_one(ResultGrid).clear()
        self._activate_tab("tab-results")
        self._query_running = True
        self._started = time.perf_counter()
        self._show(state=RUNNING, elapsed=0.0, rows=0, note="")
        self._query_worker = self._run_query(statement)

    @work(thread=True, exclusive=True, group="query", exit_on_error=False)
    def _run_query(self, statement: str) -> None:
        connection = self._connection
        rows, outcome, message = 0, DONE, None
        result = None
        first_batch = None
        profile_rows, profile_reason = None, None
        try:
            result = connection.execute(statement, profile=True)
            self._result = result
            self.post_message(SchemaRead(result.get_schema()))
            while True:
                batch = result.read_next_batch()
                if first_batch is None:
                    first_batch = time.perf_counter() - self._started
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
            if outcome == DONE:
                try:
                    profile_rows = result.get_profile().to_pylist()
                except Ladybug4jError as error:
                    profile_reason = f"{error.code}: {error.message}"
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
        total = time.perf_counter() - self._started
        self.post_message(ProfileRead(profile_rows, first_batch, total, NO_PROFILE.get(outcome, profile_reason)))
        self.post_message(QueryEnded(outcome, total, rows, message))

    def on_schema_read(self, message: SchemaRead) -> None:
        if not self.is_running:
            return
        if not self._quitting:
            self.query_one(ResultGrid).show_schema(message.schema)

    def on_batch_read(self, message: BatchRead) -> None:
        if not self.is_running:
            return
        if self._quitting:
            return
        self.query_one(ResultGrid).add_batch(message.batch)
        self._show(rows=message.rows)

    def on_profile_read(self, message: ProfileRead) -> None:
        if not self.is_running:
            return
        pane = self.query_one(ProfilePane)
        if message.rows is None:
            pane.show(message.reason or "No profile.")
        else:
            pane.show("\n".join(profile.lines(message.rows, message.first_batch, message.total)))

    def on_query_ended(self, message: QueryEnded) -> None:
        if not self.is_running:
            return
        self._query_running = False
        grid = self.query_one(ResultGrid)
        if message.outcome == CANCELLED:
            grid.clear()
        elif message.outcome == FAILED:
            grid.show_message(message.message)
        self._show(state=message.outcome, elapsed=message.elapsed, rows=message.rows, max_rows=self._max_rows, note="")
        self._read_memory()

    def action_cancel(self) -> None:
        """Closes the key map, or closes the completion menu and cancels the running query."""
        if self._key_map_open():
            self.screen.dismiss()
            return
        self._close_menu()
        if self._query_running and self._status.state == RUNNING:
            self._connection.interrupt()
            self._show(state=CANCELLING)

    def action_cancel_or_copy(self) -> None:
        if self._key_map_open():
            return
        if not self._query_running:
            raise SkipAction()
        self.action_cancel()

    # History.

    def action_history_previous(self) -> None:
        editor = self.query_one(CypherEditor)
        self._recall(self._history.previous(editor.text))

    def action_history_next(self) -> None:
        self._recall(self._history.next())

    def _recall(self, entry: str | None) -> None:
        if entry is None:
            return
        self._close_menu()
        editor = self.query_one(CypherEditor)
        editor.load_programmatically(entry)
        editor.move_cursor(editor.document.end)

    # Completion.

    def on_text_area_changed(self, event: TextArea.Changed) -> None:
        editor = event.text_area
        if not isinstance(editor, CypherEditor):
            return
        if self._completion_timer is not None:
            self._completion_timer.stop()
            self._completion_timer = None
        if editor.programmatic_edits:
            editor.programmatic_edits -= 1
            return
        if triggers_completion(editor.buffer_text(), editor.cursor_offset()):
            self._completion_timer = self.set_timer(COMPLETION_PAUSE_SECONDS, self._request_completion)
        else:
            self._close_menu()

    def on_text_area_selection_changed(self, event: TextArea.SelectionChanged) -> None:
        menu = self._menu
        if menu.is_open and (menu.request is None or event.text_area.cursor_offset() != menu.request.cursor):
            self._close_menu()

    def action_complete(self) -> None:
        if self._completion_timer is not None:
            self._completion_timer.stop()
            self._completion_timer = None
        self._request_completion()

    def _request_completion(self) -> None:
        if not self.is_running:
            return
        self._completion_timer = None
        editor = self.query_one(CypherEditor)
        # A programmatic edit whose Changed message is still queued replaced the typed text.
        if self._quitting or editor.programmatic_edits or not editor.selection.is_empty:
            return
        text = editor.buffer_text()
        cursor = editor.cursor_offset()
        span = statement_span(text, cursor)
        if span is None:
            return
        start, end = span
        self._completion_generation += 1
        self.completion_requests += 1
        self._complete(CompletionRequest(self._completion_generation, text, cursor, start, text[start:end]))

    @work(thread=True, exclusive=True, group="completion", exit_on_error=False)
    def _complete(self, request: CompletionRequest) -> None:
        try:
            table = self._database.completions(request.statement, request.relative_cursor)
            candidates = [
                Candidate(text, kind, replace_start + request.span_start)
                for text, kind, replace_start in zip(
                    table.column("candidate").to_pylist(),
                    table.column("kind").to_pylist(),
                    table.column("replace_start").to_pylist(),
                )
            ]
            del table
        except Ladybug4jError as error:
            logger.debug("reading completions for the TUI failed: %s", error)
            candidates = []
        self.post_message(CompletionsRead(request, candidates))

    def on_completions_read(self, message: CompletionsRead) -> None:
        if not self.is_running:
            return
        request = message.request
        editor = self.query_one(CypherEditor)
        if (
            request.generation != self._completion_generation
            or self.focused is not editor
            or editor.buffer_text() != request.text
            or editor.cursor_offset() != request.cursor
        ):
            return
        if not message.candidates:
            self._close_menu()
            return
        x, y = editor.cursor_screen_offset
        rows = min(len(message.candidates), 10) + 2
        if y + 1 + rows > self.screen.size.height:
            y = max(0, y - rows - 1)
        self._menu.open(request, message.candidates, x, y + 1)
        editor.completion_open = True
        self._refresh_help()

    def _close_menu(self) -> None:
        if self._menu.is_open:
            self._menu.close()
            self.query_one(CypherEditor).completion_open = False
            self._refresh_help()

    def _require_menu(self) -> CompletionMenu:
        menu = self._menu
        if self._key_map_open() or not menu.is_open:
            raise SkipAction()
        return menu

    def action_completion_previous(self) -> None:
        self._require_menu().action_cursor_up()

    def action_completion_next(self) -> None:
        self._require_menu().action_cursor_down()

    def action_completion_first(self) -> None:
        self._require_menu().action_first()

    def action_completion_last(self) -> None:
        self._require_menu().action_last()

    def action_completion_insert(self) -> None:
        candidate = self._require_menu().selected()
        self._close_menu()
        if candidate is None:
            return
        editor = self.query_one(CypherEditor)
        start = location_of(editor.document.lines, candidate.replace_start)
        editor.replace_programmatically(candidate.text, start, editor.cursor_location)

    # Schema browser.

    @work(thread=True, exclusive=True, group="catalog", exit_on_error=False)
    def _read_catalog(self) -> None:
        try:
            rows = self._database.catalog().to_pylist()
        except Ladybug4jError as error:
            self.post_message(CatalogRead(None, f"{error.code}: {error.message}"))
            return
        self.post_message(CatalogRead(rows, None))

    def on_catalog_read(self, message: CatalogRead) -> None:
        if not self.is_running:
            return
        tree = self.query_one(SchemaTree)
        if message.rows is None:
            tree.show_message(message.error)
        else:
            tree.show_catalog(message.rows)

    def action_toggle_schema(self) -> None:
        tree = self.query_one(SchemaTree)
        tree.display = not tree.display
        (tree if tree.display else self.query_one(CypherEditor)).focus()

    def on_tree_node_selected(self, event: Tree.NodeSelected) -> None:
        name = event.node.data
        if not isinstance(event.control, SchemaTree) or name is None:
            return
        editor = self.query_one(CypherEditor)
        start, end = editor.selection
        editor.replace_programmatically(name, start, end)
        editor.focus()

    # Explain.

    def action_explain(self) -> None:
        self._start_explain(codegen=False)

    def action_explain_codegen(self) -> None:
        self._start_explain(codegen=True)

    def _start_explain(self, codegen: bool) -> None:
        statement = self.query_one(CypherEditor).statement_to_run()
        if statement is None:
            self._show(note="nothing to explain")
            return
        self._close_menu()
        self._activate_tab("tab-explain")
        self._explain(statement, codegen)

    @work(thread=True, exclusive=True, group="explain", exit_on_error=False)
    def _explain(self, statement: str, codegen: bool) -> None:
        title = "Code generation report" if codegen else "Physical plan"
        text, error = None, None
        try:
            text = self._connection.explain(statement, codegen=codegen)
        except Ladybug4jError as failure:
            error = f"{failure.code}: {failure.message}"
        except Exception as failure:
            logger.exception("the TUI explain worker failed")
            error = f"unexpected failure: {type(failure).__name__}: {failure}"
        self.post_message(ExplainRead(title, text, error))

    def on_explain_read(self, message: ExplainRead) -> None:
        if not self.is_running:
            return
        pane = self.query_one(ExplainPane)
        if message.error is not None:
            pane.show(message.error)
        else:
            pane.show_explanation(message.title, message.text)

    # Quitting.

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
