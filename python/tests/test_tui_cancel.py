"""Cancelling a running query from the TUI with Esc and Ctrl+C."""

from __future__ import annotations

import dataclasses
import gc

import pytest

import ladybug4j
from _blocking import BlockedDatabase
from _pilot import editor, grid, run_app, run_statement, side_workers_idle, state, status, wait_until
from conftest import BENCHMARK_DB, BULK_DB, client_results
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.status import CANCELLED, CANCELLING, CUT, DONE, RUNNING

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"


@pytest.fixture
def blocked(jvm):
    # A cancel does not wake a memory wait, so the wait timeout bounds the cancel.
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=3)
    yield blocked
    blocked.close()


def query_holders(database) -> list[str]:
    gc.collect()
    return [holder for holder in client_results(database)[1] if holder != "test-hog"]


@pytest.mark.parametrize("key", ["escape", "ctrl+c"])
def test_cancel_a_running_query(blocked, tmp_path, key):
    blocked.fill()
    app = TuiApp(blocked.database, max_rows=10_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        editor(app).load_text(BULK_QUERY)
        editor(app).move_cursor(editor(app).document.end)
        await pilot.press("ctrl+r")
        await wait_until(pilot, lambda: state(app) == RUNNING)
        # The interface keeps handling keys and redrawing while the query waits in Java.
        await pilot.press("space", "x")
        assert editor(app).text == BULK_QUERY + " x"
        await wait_until(pilot, lambda: (app.query_one("StatusBar").status.elapsed or 0) > 0.3)
        await pilot.press(key)
        assert state(app) == CANCELLING
        await wait_until(pilot, lambda: not app.running)
        assert state(app) == CANCELLED
        assert status(app).startswith("cancelled after ") and " s" in status(app)
        assert app.return_code is None, "the key did not quit the TUI"
        assert grid(app).row_count == 0
        await side_workers_idle(app, pilot)
        assert query_holders(blocked.database) == []
        blocked.release()
        await run_statement(app, pilot, BULK_QUERY)
        assert state(app) == CUT and grid(app).row_count == 10_000

    run_app(app, scenario)


def test_escape_with_nothing_running_changes_nothing(jvm, tmp_path):
    app = TuiApp(ladybug4j.Database(BENCHMARK_DB), max_rows=10_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (p:Person) RETURN p.ID")
        # The memory summary may refresh on its own after a query.
        shown = lambda: dataclasses.replace(app.query_one("StatusBar").status, memory="")  # noqa: E731
        before = (shown(), grid(app).row_count, grid(app).render_line(1).text, app.focused)
        await pilot.press("escape")
        await pilot.press("ctrl+c")
        await pilot.pause()
        assert (shown(), grid(app).row_count, grid(app).render_line(1).text, app.focused) == before
        assert state(app) == DONE and app.return_code is None

    run_app(app, scenario)
