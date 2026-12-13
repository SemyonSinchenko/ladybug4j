"""Timestamps of the ``temporal-db`` fixture: zero-copy Arrow export of all five types, native value
text in the console writers and the TUI grid computed from the integer value, and the bridge
release rules for exports holding timestamp buffers: release order, foreign threads, garbage
collection, cancellation, and interpreter exit with live arrays.
"""

from __future__ import annotations

import asyncio
import csv
import gc
import io
import json
import random
import threading

import _child
import pyarrow as pa
import pytest
from textual.app import App, ComposeResult

import ladybug4j
from _fanned_out import FannedOutDatabase
from conftest import REPOSITORY, client_results
from ladybug4j import _bridge, _output, _values
from ladybug4j.tui.grid import ResultGrid

ROOT = REPOSITORY / "fixtures/native-v49/node-scan/temporal-db"
TEMPORAL_DB = ROOT / "temporal-db"
CAPTURES = json.loads((ROOT / "api-captures.json").read_text(encoding="utf-8"))["results"]
EXPECTED = json.loads((ROOT / "expected-values.json").read_text(encoding="utf-8"))["tables"]
X_COLUMNS = ["ts", "sec", "ms", "ns", "tz"]
X_QUERY = "MATCH (n:X) RETURN n.ts, n.sec, n.ms, n.ns, n.tz ORDER BY n.id"
FORMATS = [pa.timestamp("us"), pa.timestamp("s"), pa.timestamp("ms"), pa.timestamp("ns"), pa.timestamp("us", tz="UTC")]
# The walks of one to three R steps from every N: 6000 rows in several result batches, every
# column holding timestamps, extremes included.
STREAMED = "MATCH (a:N)-[:R*1..3]->(b:N) RETURN b.ts_full, b.sec_full, b.ms_mix, b.ns_neg, b.tz_pos"
NODES = "MATCH (a:N)-[:R*1..3]->(b:N) RETURN b"
STREAMED_ROWS = 6000
QUERIES = pytest.mark.parametrize("query", [STREAMED, NODES], ids=["columns", "nodes"])
ITERATIONS = 10


@pytest.fixture(scope="module")
def temporal(jvm):
    with ladybug4j.Database(TEMPORAL_DB) as database:
        yield database


@pytest.fixture(scope="module")
def fanned_temporal(jvm):
    """The temporal fixture with one row per worker, so its small results stream in several batches."""
    fanned = FannedOutDatabase(TEMPORAL_DB)
    try:
        yield fanned.database
    finally:
        fanned.close()


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def export_copies(database) -> dict[str, int]:
    rows = database.memory_status().to_pylist()
    return {row["metric"]: row["value"] for row in rows if row["section"] == "BUDGET" and row["metric"].startswith("export_")}


def read_batches(result: ladybug4j.QueryResult) -> list:
    batches = []
    while (batch := result._state._read_next()) is not None:
        batches.append(batch)
    result._state.ended = True
    return batches


def x_texts() -> list[dict[str, str | None]]:
    """Native's text of every X value by column, in id order, from the liblbug capture."""
    capture = CAPTURES["full-projection-X"]
    return [
        {name: None if cell is None else cell[1] for name, cell in zip(X_COLUMNS, row[1:])} for row in capture["rows"]
    ]


# Arrow export


def test_timestamps_export_without_a_copy(temporal):
    before = export_copies(temporal)
    table = ladybug4j.Connection(temporal).execute(X_QUERY).get_as_arrow()
    assert export_copies(temporal) == before, "the export made no conversion copy"
    assert [field.type for field in table.schema] == FORMATS
    integers = table.cast(pa.schema([(name, pa.int64()) for name in table.column_names]))
    expected = [row[1:] for row in EXPECTED["X"]["rows"]]
    assert [list(row.values()) for row in integers.to_pylist()] == expected
    assert [None] * 5 in expected and [2**63 - 1] * 5 in expected and [-(2**63)] * 5 in expected


# Value text


def test_timestamp_text_equals_the_native_text_of_every_captured_value():
    checked = 0
    for capture in CAPTURES.values():
        for index, type_name in enumerate(capture.get("types", [])):
            if not type_name.startswith("TIMESTAMP"):
                continue
            arrow_type = FORMATS[["TIMESTAMP", "TIMESTAMP_SEC", "TIMESTAMP_MS", "TIMESTAMP_NS", "TIMESTAMP_TZ"].index(type_name)]
            for row in capture.get("rows", []):
                if row[index] is not None:
                    raw, text = row[index]
                    assert _values.timestamp_text(raw, arrow_type) == text, (raw, type_name)
                    checked += 1
    assert checked > 100


def test_python_values_read_every_column_as_native_text(temporal):
    table = ladybug4j.Connection(temporal).execute(X_QUERY).get_as_arrow()
    columns = {name: ladybug4j.python_values(table.column(index)) for index, name in enumerate(X_COLUMNS)}
    assert [{name: columns[name][row] for name in X_COLUMNS} for row in range(table.num_rows)] == x_texts()


def node_text(row: dict) -> str:
    """The expected text of an X node without its _ID, which the capture does not hold."""
    fields = [f"id: {row['id']}"] + [f"{name}: {row[name]}" for name in X_COLUMNS if row[name] is not None]
    return "_LABEL: X, " + ", ".join(fields) + "}"


def expected_node_texts() -> list[str]:
    return [node_text({"id": index, **texts}) for index, texts in enumerate(x_texts())]


def test_csv_writes_native_timestamp_text_in_node_values(temporal):
    table = ladybug4j.Connection(temporal).execute("MATCH (n:X) RETURN n ORDER BY n.id").get_as_arrow()
    out = io.BytesIO()
    _output.write_csv(table, out)
    lines = list(csv.reader(io.StringIO(out.getvalue().decode("utf-8"))))
    assert lines[0] == ["n"]
    assert [line[0].split(", ", 1)[1] for line in lines[1:]] == expected_node_texts()


def test_the_console_command_prints_node_timestamps_as_csv(tmp_path):
    outcome = _child.run_command(
        str(TEMPORAL_DB), "--log-dir", str(tmp_path / "logs"), "-c", "MATCH (n:X) RETURN n ORDER BY n.id", "--output", "csv"
    )
    assert outcome.returncode == 0, outcome
    lines = list(csv.reader(io.StringIO(outcome.stdout.decode("utf-8"))))
    assert [line[0].split(", ", 1)[1] for line in lines[1:]] == expected_node_texts()


def node_table(fields: list[tuple[str, pa.DataType, int]]) -> pa.Table:
    """One node value of label T with the given timestamp fields, from their integer values."""
    node_id = pa.struct([pa.field("offset", pa.int64(), False), pa.field("table", pa.int64(), False)])
    integer_type = pa.struct([("_ID", node_id), ("_LABEL", pa.utf8())] + [(name, pa.int64()) for name, _, _ in fields])
    value = {"_ID": {"offset": 0, "table": 3}, "_LABEL": "T", **{name: count for name, _, count in fields}}
    node_type = pa.struct([("_ID", node_id), ("_LABEL", pa.utf8())] + [(name, kind) for name, kind, _ in fields])
    column = pa.array([value], integer_type).view(node_type)
    field = pa.field("n", node_type, metadata={_values.GRAPH_VALUE_KEY: b"node"})
    return pa.Table.from_arrays([column], schema=pa.schema([field]))


def test_node_with_timestamps_as_csv():
    table = node_table([("t", pa.timestamp("us"), 1577836800500000), ("z", pa.timestamp("us", tz="UTC"), 0)])
    out = io.BytesIO()
    _output.write_csv(table, out)
    assert list(csv.reader(io.StringIO(out.getvalue().decode("utf-8")))) == [
        ["n"],
        ["{_ID: 3:0, _LABEL: T, t: 2020-01-01 00:00:00.5, z: 1970-01-01 00:00:00+00}"],
    ]


def test_values_datetime_cannot_hold():
    year_zero = -62167219200000000
    table = node_table([("ns", pa.timestamp("ns"), 1500), ("ts", pa.timestamp("us"), year_zero)])
    for writer in (_output.write_csv, _output.write_table):
        out = io.BytesIO()
        writer(table, out)
        text = out.getvalue().decode("utf-8")
        assert "ns: 1970-01-01 00:00:00.000001" in text and "ts: 0001-01-01 (BC) 00:00:00" in text
    out = io.BytesIO()
    _output.write_json(table, out)
    record = json.loads(out.getvalue())
    assert record["n"]["ns"] == "1970-01-01 00:00:00.000001" and record["n"]["ts"] == "0001-01-01 (BC) 00:00:00"


def test_a_timestamp_from_to_pylist_prints_the_same_text():
    table = node_table([("t", pa.timestamp("us"), 1577836800500000), ("z", pa.timestamp("us", tz="UTC"), -1)])
    field = table.schema.field(0)
    assert ladybug4j.graph_value_text(table.column(0).to_pylist()[0], field) == (
        "{_ID: 3:0, _LABEL: T, t: 2020-01-01 00:00:00.5, z: 1969-12-31 23:59:59.999999+00}"
    )


class GridApp(App):
    CSS = "ResultGrid { height: 21; width: 400; }"

    def compose(self) -> ComposeResult:
        yield ResultGrid()


def test_the_grid_draws_timestamps_and_node_cells_as_native_text(temporal):
    columns = ladybug4j.Connection(temporal).execute(X_QUERY).get_as_arrow().to_batches()
    nodes = ladybug4j.Connection(temporal).execute("MATCH (n:X) RETURN n ORDER BY n.id").get_as_arrow().to_batches()

    async def scenario():
        app = GridApp()
        async with app.run_test(size=(420, 24)) as pilot:
            grid = app.query_one(ResultGrid)
            grid.show_schema(columns[0].schema)
            for batch in columns:
                grid.add_batch(batch)
            await pilot.pause()
            cells = [[grid._cell(row, column)[0] for column in range(5)] for row in range(grid.row_count)]
            expected = [[texts[name] or "null" for name in X_COLUMNS] for texts in x_texts()]
            assert cells == expected
            grid.show_schema(nodes[0].schema)
            for batch in nodes:
                grid.add_batch(batch)
            await pilot.pause()
            drawn = [grid._cell(row, 0)[0].split(", ", 1)[1] for row in range(grid.row_count)]
            assert drawn == expected_node_texts()

    asyncio.run(scenario())


# Bridge stress over exports holding timestamp buffers


@QUERIES
@pytest.mark.parametrize("stream_first", [True, False])
def test_arrays_and_stream_released_in_either_order(fanned_temporal, stream_first, query):
    temporal = fanned_temporal
    baseline = baselines(temporal)
    connection = ladybug4j.Connection(temporal)
    # Three copies of every row: 18,000 rows exceed one 16,384-row result batch however the
    # workers split the source, so the result always streams several batches.
    query = "UNWIND [1, 2, 3] AS copy " + query
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        batches = read_batches(result)
        assert len(batches) > 1, "the result streams several batches"
        assert client_results(temporal)[0] > baseline[1]
        if stream_first:
            result.close()
        while batches:
            assert client_results(temporal)[0] > baseline[1], "held until the final release"
            batches.pop(0 if stream_first else -1)
        if not stream_first:
            result.close()
        del result
        assert baselines(temporal) == baseline


@QUERIES
def test_arrays_released_from_foreign_threads(temporal, query):
    rng = random.Random(12401)
    baseline = baselines(temporal)
    connection = ladybug4j.Connection(temporal)
    for _ in range(ITERATIONS):
        with connection.execute(query) as result:
            batches = read_batches(result)
        rng.shuffle(batches)
        handoff = [batches[index::4] for index in range(4)]
        del batches
        go = threading.Barrier(4)

        def drop(index: int) -> None:
            go.wait(10)
            handoff[index].clear()

        threads = [threading.Thread(target=drop, args=(index,)) for index in range(4)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(10)
        assert not any(thread.is_alive() for thread in threads)
        assert baselines(temporal) == baseline


@QUERIES
def test_arrays_released_only_by_garbage_collection(temporal, query):
    baseline = baselines(temporal)
    connection = ladybug4j.Connection(temporal)
    for _ in range(ITERATIONS):
        table = connection.execute(query).get_as_arrow()
        assert table.num_rows == STREAMED_ROWS
        chunks = table.column(0).chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(temporal) == baseline


@QUERIES
def test_cancellation_during_a_batch_read(temporal, query):
    rng = random.Random(12402)
    baseline = baselines(temporal)
    connection = ladybug4j.Connection(temporal)
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(query)

        def cancel_quietly(result=result) -> None:
            try:
                result._state._cancel()
            except ladybug4j.Ladybug4jError as error:
                assert error.code == "LBJ-client-stale-handle", error

        canceller = threading.Timer(rng.uniform(0, 0.01), cancel_quietly)
        canceller.start()
        try:
            table = result.get_as_arrow()
            assert table.num_rows == STREAMED_ROWS
            outcomes.add("completed")
            del table
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        canceller.join(10)
        assert not canceller.is_alive()
        del result
        assert baselines(temporal) == baseline
    assert outcomes, "every iteration ended in a defined way"


EXIT_WITH_LIVE_ARRAYS = """
    import sys
    import ladybug4j
    ladybug4j.start(log_directory=sys.argv[1])
    closed = ladybug4j.Database(sys.argv[2])
    kept = [ladybug4j.Connection(closed).execute(sys.argv[3]).get_as_arrow()]
    closed.close()
    still_open = ladybug4j.Database(sys.argv[2])
    connection = ladybug4j.Connection(still_open)
    kept.append(connection.execute(sys.argv[3]).get_as_arrow())
    unread = connection.execute(sys.argv[3])
    print(sum(table.num_rows for table in kept), flush=True)
    """


@QUERIES
def test_interpreter_exit_with_live_timestamp_arrays_is_clean(tmp_path, query):
    logs = tmp_path / "timestamp-exit"
    outcome = _child.run(EXIT_WITH_LIVE_ARRAYS, str(logs), str(TEMPORAL_DB), query)
    assert outcome.returncode == 0, outcome
    assert outcome.stderr == "", outcome
    assert outcome.stdout.strip() == str(2 * STREAMED_ROWS)
    assert not list(logs.rglob("hs_err_pid*.log"))
