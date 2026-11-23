"""The TUI's row cap, result release on replacement and quit, and the memory summary refresh."""

from __future__ import annotations

import gc
import threading

import pyarrow as pa
import pytest

import ladybug4j
from _blocking import BlockedDatabase
from _pilot import grid, run_app, run_statement, side_workers_idle, state, status, wait_until
from conftest import BENCHMARK_DB, BULK_DB, client_results
from ladybug4j import _bridge, connection as connection_module
from ladybug4j.tui.app import TuiApp
from ladybug4j.tui.status import CUT, DONE, RUNNING

BULK_QUERY = "MATCH (b:bulk) RETURN b.id"


@pytest.fixture
def recorded(monkeypatch):
    """The values of every batch each result stream handed out, in stream order."""
    streams: list[list[int]] = []
    real_export = connection_module._export

    class Recording:
        def __init__(self, reader):
            self.reader, self.schema, self.values = reader, reader.schema, []
            streams.append(self.values)

        def read_next_batch(self):
            batch = self.reader.read_next_batch()
            self.values.extend(batch.column(0).to_pylist())
            return batch

        def close(self):
            self.reader.close()

    monkeypatch.setattr(connection_module, "_export", lambda session, handle: Recording(real_export(session, handle)))
    return streams


def shown_values(app) -> list:
    return pa.Table.from_batches(grid(app)._batches).column(0).to_pylist() if grid(app)._batches else []


def test_the_row_cap_keeps_the_streams_first_rows_and_closes_the_result(jvm, tmp_path, recorded):
    database = ladybug4j.Database(BULK_DB)
    app = TuiApp(database, max_rows=10_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, BULK_QUERY)
        assert state(app) == CUT
        assert "first 10,000 rows (result cut at the row limit)" in status(app)
        [stream] = recorded
        assert len(stream) > 10_000, "the stream was read past the cap only to see that it continues"
        assert shown_values(app) == stream[:10_000]
        assert all(result._state.closed for result in app._connection._results)
        await run_statement(app, pilot, "MATCH (b:bulk) WHERE b.id < 0 RETURN b.id")
        await side_workers_idle(app, pilot)
        assert client_results(database)[1] == []

    run_app(app, scenario)


@pytest.mark.parametrize("max_rows", [10_000, 250])
def test_a_result_up_to_the_cap_has_no_cut_notice(jvm, tmp_path, max_rows):
    app = TuiApp(ladybug4j.Database(BENCHMARK_DB), max_rows=max_rows, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (p:Person) RETURN p.ID")
        assert state(app) == DONE and grid(app).row_count == 250
        assert " · 250 rows · " in status(app) and "cut" not in status(app)

    run_app(app, scenario)


def test_repeated_queries_do_not_accumulate(jvm, tmp_path):
    # One worker gives every run the same batches, so one query's bytes are comparable.
    database = ladybug4j.Database(BULK_DB, threads=1)
    # Change 135.20: the TUI cuts the result at max_rows and closes it; the batches production made
    # before the close stay reserved in the result's region until its shown batches go, and how
    # many there are depends on timing. One query's bytes are therefore bounded by the same query
    # read to its end, which allocates every batch a cut run can allocate.
    table = ladybug4j.Connection(database).execute(BULK_QUERY).get_as_arrow()
    gc.collect()
    one_query_bytes, holders = client_results(database)
    assert one_query_bytes > 0 and len(holders) == 1
    del table
    gc.collect()
    assert client_results(database) == (0, [])
    app = TuiApp(database, max_rows=20_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, BULK_QUERY)
        await side_workers_idle(app, pilot)
        gc.collect()
        current, holders = client_results(database)
        assert len(grid(app)._batches) > 1 and 0 < current <= one_query_bytes and len(holders) == 1
        for _ in range(9):
            await run_statement(app, pilot, BULK_QUERY)
            await side_workers_idle(app, pilot)
            gc.collect()
            current, holders = client_results(database)
            assert len(holders) <= 1
            assert current <= one_query_bytes

    run_app(app, scenario)


def test_quit_releases_the_result_connection_and_database(jvm, tmp_path):
    gc.collect()
    baseline = _bridge.live_export_count()
    database = ladybug4j.Database(BULK_DB)
    app = TuiApp(database, max_rows=20_000, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, BULK_QUERY)
        assert grid(app).row_count == 20_000
        await pilot.press("ctrl+q")
        await wait_until(pilot, lambda: app.return_code is not None)

    run_app(app, scenario)
    assert app._connection._closed
    assert all(result._state.closed for result in app._connection._results)
    with pytest.raises(ladybug4j.Ladybug4jError) as raised:
        database.memory_status()
    assert raised.value.code == "LBJ-python-database-closed"
    gc.collect()
    assert _bridge.live_export_count() == baseline


def test_quit_while_a_query_runs_cancels_it(jvm, tmp_path):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=3)
    try:
        gc.collect()
        baseline = _bridge.live_export_count()
        blocked.fill()
        app = TuiApp(blocked.database, max_rows=10_000, state_dir=tmp_path)

        async def scenario(app, pilot):
            app.query_one("CypherEditor").load_text(BULK_QUERY)
            await pilot.press("ctrl+r")
            await wait_until(pilot, lambda: state(app) == RUNNING)
            await pilot.press("ctrl+q")
            await wait_until(pilot, lambda: app.return_code is not None)

        run_app(app, scenario)
        assert app._connection._closed
        gc.collect()
        assert _bridge.live_export_count() == baseline
    finally:
        blocked.close()


def test_the_memory_summary_refreshes_while_a_query_runs(jvm, tmp_path):
    blocked = BlockedDatabase(BULK_DB, memory_wait_seconds=20)
    try:
        blocked.fill()
        database = blocked.database
        reading_threads = []
        real_memory_status = database.memory_status

        def spy():
            reading_threads.append(threading.current_thread())
            return real_memory_status()

        database.memory_status = spy
        app = TuiApp(database, max_rows=10_000, state_dir=tmp_path)

        async def scenario(app, pilot):
            app.query_one("CypherEditor").load_text(BULK_QUERY)
            await pilot.press("ctrl+r")
            await wait_until(pilot, lambda: state(app) == RUNNING)
            await pilot.pause(0.3)
            memory, elapsed = app.query_one("StatusBar").status.memory, app.query_one("StatusBar").status.elapsed
            # Less than the 256 KiB page-cache block the query waits for, so it keeps waiting.
            blocked.memory.release(blocked.hog, 128 << 10)
            await wait_until(pilot, lambda: app.query_one("StatusBar").status.memory != memory, timeout=3)
            assert state(app) == RUNNING
            assert app.query_one("StatusBar").status.elapsed > elapsed
            blocked.release()
            await wait_until(pilot, lambda: not app.running)

        run_app(app, scenario)
        assert reading_threads and threading.main_thread() not in reading_threads
    finally:
        blocked.close()


def test_a_cap_inside_one_batch_cuts_the_result(jvm, tmp_path):
    # The 250 Person rows arrive in one batch, so the cap falls inside it and the stream ends next.
    app = TuiApp(ladybug4j.Database(BENCHMARK_DB), max_rows=5, state_dir=tmp_path)

    async def scenario(app, pilot):
        await run_statement(app, pilot, "MATCH (p:Person) RETURN p.ID")
        assert state(app) == CUT and grid(app).row_count == 5
        assert "first 5 rows (result cut at the row limit)" in status(app)

    run_app(app, scenario)
