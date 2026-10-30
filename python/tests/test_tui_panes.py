"""The Explain, Profile, and Memory tabs, closing the shown result, and side-table memory."""

from __future__ import annotations

import gc

import pytest
from textual.widgets import TabbedContent

import ladybug4j
from _blocking import BlockedDatabase
from _pilot import editor, grid, run_app, run_statement, side_workers_idle, state, status, wait_until
from conftest import BENCHMARK_DB, BULK_DB, SMOKE_QUERY, client_results
from ladybug4j.tui import profile
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.completion import CompletionMenu
from ladybug4j.tui.panes import ExplainPane, MemoryPane, ProfilePane
from ladybug4j.tui.schema import SchemaTree
from ladybug4j.tui.status import DONE, FAILED, IDLE, RUNNING


def profile_row(pipeline, operator, name, metric, value):
    return {"pipeline": pipeline, "operator": operator, "operator_name": name, "metric": metric, "value": value}


PROFILE = [
    profile_row(0, -1, None, "wall_nanos", 1_100_000),
    profile_row(0, -1, None, "cpu_nanos", 2_000_000),
    profile_row(0, -1, None, "workers", 2),
    profile_row(0, -1, None, "memory_high_water_bytes", 3 << 19),
    profile_row(0, 0, "SCAN_NODE_TABLE", "time_nanos", 800_000),
    profile_row(0, 0, "SCAN_NODE_TABLE", "output_rows", 1024),
    profile_row(0, 0, "SCAN_NODE_TABLE", "bytes_read", 4096),
    profile_row(0, 0, "SCAN_NODE_TABLE", "morsels", 0),
    profile_row(0, 1, "RESULT_COLLECTOR", "time_nanos", 45_000),
    profile_row(0, 1, "RESULT_COLLECTOR", "output_rows", 1024),
    profile_row(0, 1, "RESULT_COLLECTOR", "bytes_read", 0),
    profile_row(0, 1, "RESULT_COLLECTOR", "morsels", 0),
    profile_row(1, -1, None, "wall_nanos", 50_000),
    profile_row(1, -1, None, "workers", 1),
]


def test_profile_lines():
    assert profile.lines(PROFILE, 0.0012, 0.0034) == [
        "first batch 1.2 ms · total 3.4 ms",
        "pipeline 0  wall 1.1 ms  cpu 2.0 ms  2 workers  memory high water 1.5 MiB",
        "pipeline 1  wall 50 µs  1 worker",
        "",
        "pipeline  operator  name                time  output rows  bytes read",
        "       0         0  SCAN_NODE_TABLE   0.8 ms        1,024     4.0 KiB",
        "       0         1  RESULT_COLLECTOR   45 µs        1,024         0 B",
    ]


def test_a_profile_without_operators_or_batches():
    assert profile.lines([profile_row(0, -1, None, "wall_nanos", 0)], None, 2.5) == [
        "first batch no batch · total 2,500.0 ms",
        "pipeline 0  wall 0 µs",
    ]


@pytest.mark.parametrize(("nanos", "text"), [(0, "0 µs"), (99_999, "100 µs"), (100_000, "0.1 ms"), (12_345_678, "12.3 ms")])
def test_times_use_milliseconds_or_microseconds(nanos, text):
    assert profile.format_nanos(nanos) == text


@pytest.fixture
def app(jvm, tmp_path):
    return TuiApp(ladybug4j.Database(BENCHMARK_DB), state_dir=tmp_path)


def active_tab(app) -> str:
    return app.query_one(TabbedContent).active


@pytest.fixture
def explained(monkeypatch) -> list[str]:
    """What every Connection.explain call returned, in call order."""
    texts: list[str] = []
    real_explain = ladybug4j.Connection.explain

    def recording(self, query, codegen=False):
        texts.append(real_explain(self, query, codegen=codegen))
        return texts[-1]

    monkeypatch.setattr(ladybug4j.Connection, "explain", recording)
    return texts


@pytest.mark.parametrize(("key", "title"), [("f3", "Physical plan"), ("f4", "Code generation report")])
def test_explain_shows_the_text_of_connection_explain(app, explained, key, title):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1 AS one")
        before = (grid(app).row_count, state(app))
        editor(app).load_programmatically(f"RETURN 2;\n{SMOKE_QUERY};")
        editor(app).move_cursor((1, 3))
        await pilot.press(key)
        pane = app.query_one(ExplainPane)
        await wait_until(pilot, lambda: pane.text.startswith(title))
        assert active_tab(app) == "tab-explain"
        [text] = explained
        assert pane.text == f"{title}\n\n{text}"
        assert (grid(app).row_count, state(app)) == before

    run_app(app, scenario)


def test_the_codegen_report_differs_from_the_plan(app):
    async def scenario(app, pilot):
        editor(app).load_programmatically(SMOKE_QUERY)
        pane = app.query_one(ExplainPane)
        await pilot.press("f3")
        await wait_until(pilot, lambda: pane.text.startswith("Physical plan"))
        await pilot.press("f4")
        await wait_until(pilot, lambda: pane.text.startswith("Code generation report"))
        assert "CODEGEN " in pane.text

    run_app(app, scenario)


def test_an_explain_error_is_shown_in_the_pane(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, "RETURN 1 AS one")
        shown = lambda: (grid(app).row_count, [id(batch) for batch in grid(app)._batches], state(app))  # noqa: E731
        before = shown()
        editor(app).load_programmatically("MATCH (p:Person RETURN p")
        await pilot.press("f3")
        pane = app.query_one(ExplainPane)
        await wait_until(pilot, lambda: pane.text.startswith("LBJ-client-parser: "))
        assert shown() == before and before[0] == 1 and before[2] == DONE

    run_app(app, scenario)


def test_nothing_to_explain(app, explained):
    async def scenario(app, pilot):
        editor(app).load_programmatically("// only a comment\n   ")
        await pilot.press("f3")
        await pilot.pause()
        assert "nothing to explain" in status(app)
        assert active_tab(app) == "tab-results" and explained == []

    run_app(app, scenario)


def test_the_profile_after_a_query(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, SMOKE_QUERY)
        assert state(app) == DONE
        await pilot.press("f7", "f7")
        assert active_tab(app) == "tab-profile"
        text = app.query_one(ProfilePane).text
        lines = text.splitlines()
        assert lines[0].startswith("first batch ") and " · total " in lines[0]
        assert any(line.startswith("pipeline 0  wall ") for line in lines)
        header = next(line for line in lines if line.startswith("pipeline  operator"))
        assert "time" in header and "output rows" in header
        operators = lines[lines.index(header) + 1 :]
        names = {line.split()[2] for line in operators}
        assert {"SCAN_NODE_TABLE", "RESULT_COLLECTOR"} <= names
        [collector] = [line for line in operators if "RESULT_COLLECTOR" in line]
        assert collector.split()[5] == "11"

    run_app(app, scenario)


def test_a_cut_query_has_no_profile(jvm, tmp_path):
    app = TuiApp(ladybug4j.Database(BULK_DB), max_rows=100, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (b:bulk) RETURN b.id")
        assert "cut at the row limit" in status(app)
        assert app.query_one(ProfilePane).text == "No profile: the result was cut at the row limit, so it was not read to its end."

    run_app(app, scenario)


def test_a_failed_query_replaces_the_profile(app):
    async def scenario(app, pilot):
        await run_statement(app, pilot, SMOKE_QUERY)
        assert app.query_one(ProfilePane).text.startswith("first batch ")
        await run_statement(app, pilot, "MATCH (p:Person RETURN p")
        assert state(app) == FAILED
        assert app.query_one(ProfilePane).text == "No profile: the last query failed."

    run_app(app, scenario)


def memory_text(app) -> str:
    return app.query_one(MemoryPane).text


def test_the_memory_tab_lists_pools_and_the_shown_result(jvm, tmp_path):
    database = ladybug4j.Database(BULK_DB)
    app = TuiApp(database, max_rows=20_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (b:bulk) RETURN b.id")
        assert len(grid(app)._batches) > 1
        await side_workers_idle(app, pilot)
        holders = client_results(database)[1]
        assert len(holders) == 1
        await pilot.press("f7", "f7", "f7")
        assert active_tab(app) == "tab-memory"
        await wait_until(pilot, lambda: holders[0] in memory_text(app))
        pools = {row["name"] for row in database.memory_status().to_pylist() if row["section"] == "POOL"}
        lines = memory_text(app).splitlines()
        assert lines[0].startswith("budget ") and " · query limit " in lines[0]
        for pool in pools:
            assert any(line.startswith(pool + " ") and line.count("B") >= 3 for line in lines), (pool, lines)
        assert "shown result: 20,000 rows in " in memory_text(app)

    run_app(app, scenario)


def test_the_close_result_key_releases_the_shown_result(jvm, tmp_path):
    database = ladybug4j.Database(BULK_DB)
    app = TuiApp(database, max_rows=20_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await side_workers_idle(app, pilot)
        gc.collect()
        before = client_results(database)[0]
        await run_statement(app, pilot, "MATCH (b:bulk) RETURN b.id")
        await side_workers_idle(app, pilot)
        [holder] = client_results(database)[1]
        await pilot.press("f7", "f7", "f7")
        await wait_until(pilot, lambda: holder in memory_text(app))
        await pilot.press("f8")
        assert grid(app).row_count == 0
        await wait_until(pilot, lambda: "CLIENT_RESULTS holders: none" in memory_text(app))
        gc.collect()
        await side_workers_idle(app, pilot)
        assert client_results(database) == (before, [])

    run_app(app, scenario)


def test_the_close_result_key_while_a_query_runs(jvm, tmp_path):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=20)
    try:
        blocked.fill()
        app = TuiApp(blocked.database, max_rows=10_000, state_dir=tmp_path)

        async def scenario(app, pilot):
            editor(app).load_programmatically("MATCH (b:bulk) RETURN b.id")
            await pilot.press("ctrl+r")
            await wait_until(pilot, lambda: state(app) == RUNNING)
            await pilot.press("f8")
            assert "a query is running" in status(app)
            await pilot.pause(0.2)
            assert state(app) == RUNNING
            blocked.release()
            await wait_until(pilot, lambda: not app.running)
            assert grid(app).row_count == 10_000

        run_app(app, scenario)
    finally:
        blocked.close()


def test_side_tables_hold_no_result_memory(app):
    async def scenario(app, pilot):
        await pilot.press("f2")
        await wait_until(pilot, lambda: len(app.query_one(SchemaTree).root.children) == 2)
        editor(app).focus()
        await pilot.press(*"MATCH", "space", "left_parenthesis", "n", "colon", "P", "e", "r")
        await wait_until(pilot, lambda: app.query_one(CompletionMenu).is_open)
        await pilot.press("escape")
        editor(app).load_programmatically(SMOKE_QUERY)
        await pilot.press("f3")
        await wait_until(pilot, lambda: app.query_one(ExplainPane).text.startswith("Physical plan"))
        await run_statement(app, pilot, SMOKE_QUERY)
        await pilot.press("f7", "f7")
        assert app.query_one(ProfilePane).text.startswith("first batch ")
        await pilot.press("f7")
        await wait_until(pilot, lambda: "CLIENT_RESULTS holders:" in memory_text(app))
        await pilot.press("f8")
        await wait_until(pilot, lambda: "CLIENT_RESULTS holders: none" in memory_text(app))
        await side_workers_idle(app, pilot)
        gc.collect()
        assert client_results(app._database)[1] == []
        assert state(app) in (DONE, IDLE)

    run_app(app, scenario)
