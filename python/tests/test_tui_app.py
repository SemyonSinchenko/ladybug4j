"""TuiApp: layout, running statements, errors, history keys, and the second run key."""

from __future__ import annotations

import logging

import pytest
from textual.widgets import Footer, TabbedContent

import ladybug4j
from _blocking import BlockedDatabase
from _pilot import editor, grid, grid_lines, run_app, run_statement, state, status, wait_until
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, SMOKE_ROWS
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.help import HelpLine
from ladybug4j.tui.schema import SchemaTree
from ladybug4j.tui.status import CUT, DONE, FAILED, IDLE, RUNNING


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), max_rows=10_000, state_dir=tmp_path)


def test_the_start_screen(app):
    async def scenario(app, pilot):
        assert app.focused is editor(app)
        assert editor(app).text == ""
        assert grid(app).row_count == 0 and grid_lines(app, 2) == ["", ""]
        assert state(app) == IDLE
        assert status(app).startswith("idle · memory ") and " / " in status(app) and "results " in status(app)
        assert app.query_one(TabbedContent).active == "tab-results"
        assert not app.query_one(SchemaTree).display
        assert len(app.query(Footer)) == 0
        line = app.query_one(HelpLine).text
        assert line.startswith("Run: ctrl+r | Cancel: esc | Complete: ctrl+space | ") and line.endswith(" | Keybindings: f1")

    run_app(app, scenario)


def test_the_statement_at_the_cursor_runs(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, f"RETURN 1 AS one;\n{SMOKE_QUERY};", cursor=(1, 3))
        assert state(app) == DONE
        assert grid(app).row_count == len(SMOKE_ROWS)
        assert grid_lines(app, 2)[0].split() == ["p.ID", "│", "p.lastName"]
        assert grid_lines(app, 2)[1].split() == [str(SMOKE_ROWS[0][0]), "│", SMOKE_ROWS[0][1]]
        assert f" · {len(SMOKE_ROWS)} rows · memory " in status(app)
        await run_statement(app, pilot, f"RETURN 1 AS one;\n{SMOKE_QUERY};", cursor=(0, 3))
        assert grid(app).row_count == 1 and grid_lines(app, 2)[0].split() == ["one"]
        assert " · 1 row · " in status(app)

    run_app(app, scenario)


def test_the_selection_runs(app):
    async def scenario(app, pilot):
        editor(app).load_text("RETURN 7 AS seven, 8 AS eight;")
        editor(app).selection = type(editor(app).selection)((0, 0), (0, 17))
        await pilot.press("ctrl+r")
        await wait_until(pilot, lambda: not app.running)
        await pilot.pause()
        assert grid_lines(app, 2) == ["seven", "7"]

    run_app(app, scenario)


def test_nothing_to_run(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1;\n// only a comment\n", cursor=(1, 4))
        assert state(app) == IDLE
        assert "nothing to run" in status(app)
        assert grid(app).row_count == 0
        assert app._history.entries == []

    run_app(app, scenario)


def test_a_result_with_no_rows_shows_its_header_and_zero_rows(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (p:Person) WHERE p.ID < 0 RETURN p.ID")
        assert state(app) == DONE and " · 0 rows · " in status(app)
        assert grid_lines(app, 2) == ["p.ID", ""]

    run_app(app, scenario)


@pytest.mark.parametrize(
    ("statement", "prefix"),
    [
        ("MATCH (p:Person RETURN p", "LBJ-client-parser: "),
        (
            "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), (a)-[:knows]->(c) RETURN a.ID, b.ID, c.ID",
            "LBJ-processor-intersect: ",
        ),
    ],
    ids=["syntax-error", "unsupported-feature"],
)
def test_an_error_is_shown_and_the_next_statement_runs(app, statement, prefix):
    async def scenario(app, pilot):
        await run_statement(app, pilot, statement)
        assert state(app) == FAILED and status(app).startswith("failed after ")
        assert grid_lines(app, 1)[0].startswith(prefix)
        assert editor(app).text == statement
        await run_statement(app, pilot, SMOKE_QUERY)
        assert state(app) == DONE and grid(app).row_count == len(SMOKE_ROWS)

    run_app(app, scenario)


def test_a_multi_line_error_message_keeps_its_lines(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (p:Person RETURN p")
        lines = [line for line in grid_lines(app, 10) if line]
        assert len(lines) > 1 and lines[0].startswith("LBJ-client-parser: ")

    run_app(app, scenario)


def test_the_run_key_is_refused_while_a_query_runs(jvm, tmp_path):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=20)
    try:
        blocked.fill()
        app = TuiApp(blocked.database, max_rows=10_000, state_dir=tmp_path)

        async def scenario(app, pilot):
            editor(app).load_text("MATCH (b:bulk) RETURN b.id")
            await pilot.press("ctrl+r")
            await wait_until(pilot, lambda: state(app) == RUNNING)
            started = app._query_worker
            await pilot.press("ctrl+r")
            await pilot.pause()
            assert "a query is already running" in status(app)
            assert app._query_worker is started
            blocked.release()
            await wait_until(pilot, lambda: not app.running)
            assert state(app) == CUT and grid(app).row_count == 10_000

        run_app(app, scenario)
    finally:
        blocked.close()


def test_the_previous_history_key_recalls_earlier_statements(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1")
        await run_statement(app, pilot, "RETURN 2")
        await pilot.press("ctrl+p", "ctrl+p")
        assert editor(app).text == "RETURN 1"
        await pilot.press("ctrl+n")
        assert editor(app).text == "RETURN 2"

    run_app(app, scenario)


def test_the_history_survives_a_restart(jvm, tmp_path):
    async def run_one(app, pilot):
        await run_statement(app, pilot, SMOKE_QUERY)
        await pilot.press("ctrl+q")
        await wait_until(pilot, lambda: app.return_code is not None)

    async def recall(app, pilot):
        await pilot.press("ctrl+p")
        assert editor(app).text == SMOKE_QUERY

    run_app(TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path), run_one)
    run_app(TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path), recall)


def test_an_unwritable_history_is_logged_and_the_query_runs(jvm, tmp_path, caplog):
    # A file where the state directory should be makes every write fail, also for root.
    blocker = tmp_path / "state"
    blocker.write_text("")
    app = TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=blocker / "ladybug4j")

    async def scenario(app, pilot):
        await run_statement(app, pilot, SMOKE_QUERY)
        assert state(app) == DONE and grid(app).row_count == len(SMOKE_ROWS)

    with caplog.at_level(logging.WARNING, logger="ladybug4j"):
        run_app(app, scenario)
    assert "TUI history" in caplog.text and "cannot be written" in caplog.text
