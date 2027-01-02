"""Node, relationship and path values of the ``graph-values-db`` fixture: the TUI cell text and
the console writers print the native shell form recognized from the Arrow field metadata, a plain
struct keeps its form, and exported value, path and graph-list arrays follow the bridge release
rules: stream-first and reverse release, foreign threads, garbage collection, cancellation,
database close, and interpreter exit with live arrays.
"""

from __future__ import annotations

import asyncio
import csv
import datetime
import gc
import io
import json
import random
import re
import struct
import threading

import _child
import jpype
import pyarrow as pa
import pytest
from textual.app import App, ComposeResult

import ladybug4j
from _fanned_out import FannedOutDatabase
from conftest import REPOSITORY, client_results
from ladybug4j import _bridge, _output, _values
from ladybug4j.tui import grid as grid_module
from ladybug4j.tui.grid import SEPARATOR, ResultGrid, cell_text

ROOT = REPOSITORY / "fixtures/native-v49/csr-scan/graph-values-db"
GRAPH_DB = ROOT / "graph-values-db"
INDEX = json.loads((ROOT / "queries.json").read_text(encoding="utf-8"))
NODES = "MATCH (n:P) RETURN n ORDER BY n.id"
VALUES = "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN a, r ORDER BY a.id, b.id"
PATHS = "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE a.id < 30 RETURN p, nodes(p), rels(p) ORDER BY a.id, b.id"
QUERIES = pytest.mark.parametrize("query", [NODES, VALUES, PATHS], ids=["nodes", "node-and-rel", "paths"])
ITERATIONS = 10


def captured(label: str) -> tuple[str, list[list[str | None]]]:
    for entry in INDEX["captures"]:
        if entry["label"] == label:
            rows = json.loads((ROOT.parent / entry["expectedRowsFile"]).read_text(encoding="utf-8"))["rows"]
            return entry["statement"].rstrip(";"), rows
    raise KeyError(label)


@pytest.fixture(scope="module")
def graph(jvm):
    with ladybug4j.Database(GRAPH_DB) as database:
        yield database


@pytest.fixture(scope="module")
def fanned_graph(jvm):
    """The graph-values fixture with one row per worker, so its 2500 P values stream in several batches."""
    fanned = FannedOutDatabase(GRAPH_DB)
    try:
        yield fanned.database
    finally:
        fanned.close()


def baselines(database) -> tuple[int, int]:
    gc.collect()
    return _bridge.live_export_count(), client_results(database)[0]


def read_batches(result: ladybug4j.QueryResult) -> list:
    batches = []
    while (batch := result._state._read_next()) is not None:
        batches.append(batch)
    result._state.ended = True
    return batches


def grid_text(table: pa.Table) -> list[list[str | None]]:
    """Every cell as the grid draws it, ``None`` for a null cell."""
    rows = []
    for row in table.to_pylist():
        rows.append(
            [
                None if value is None else cell_text(value, field.type, field)
                for value, field in zip(row.values(), table.schema)
            ]
        )
    return rows


def shell_text(table: pa.Table) -> list[list[str | None]]:
    """``grid_text``, except that a plain list, such as a ``properties`` result, is in the shell
    form: the grid draws plain lists in its own form."""
    rows = grid_text(table)
    for index, field in enumerate(table.schema):
        if pa.types.is_list(field.type) and _values.graph_kind(field) is None:
            for row, value in zip(rows, table.column(index).to_pylist()):
                row[index] = None if value is None else _values._text(value)
    return rows


# Every capture of queries.json; node-s and rel-rated hold DOUBLE, FLOAT, unsigned and narrow
# integer properties.
CAPTURE_LABELS = [entry["label"] for entry in INDEX["captures"]]


def test_every_capture_is_compared():
    assert {"node-p", "rel-knows", "node-s", "rel-rated"} <= set(CAPTURE_LABELS)
    assert len(CAPTURE_LABELS) == len(set(CAPTURE_LABELS)) == len(INDEX["captures"])


@pytest.mark.parametrize("label", CAPTURE_LABELS)
def test_grid_cells_equal_the_native_shell_text(graph, label):
    query, rows = captured(label)
    table = ladybug4j.Connection(graph).execute(query).get_as_arrow()
    if label == "path-likes-acyclic":
        # Native v0.22.1 ACYCLIC never compares a path's end nodes, so it also returns paths that
        # come back to their source; Ladybug4j follows GQL ACYCLIC, which returns only the captured
        # rows whose is_acyclic(p) is true.
        rows = [row for row in rows if row[5] == "True"]
        assert sorted(shell_text(table), key=str) == sorted(rows, key=str)
    elif label == "path-quantifiers":
        # Ladybug4j's quantifiers are three-valued, beyond native v0.22.1: on a path with a null
        # weight and no weight above 5, native's ANY false and NONE true are both null here.
        null_weight = {
            tuple(row[:3])
            for row in shell_text(
                ladybug4j.Connection(graph)
                .execute(
                    "MATCH p = (a:P)-[:LIKES*1..3]->(b:P:Q) WHERE a.id < 20 RETURN a.id, b.id,"
                    " length(p), any(r IN rels(p) WHERE r.w IS NULL)"
                )
                .get_as_arrow()
            )
            if row[3] == "True"
        }
        expected = [
            row[:3] + [None, None] + row[5:]
            if row[3] == "False" and tuple(row[:3]) in null_weight
            else row
            for row in rows
        ]
        assert expected != rows
        assert sorted(shell_text(table), key=str) == sorted(expected, key=str)
    elif label == "with-order-limit-match":
        # Native v0.22.1 masks the scan below the WITH's top-k and returns the first 30 persons
        # that like a Q; the correct rows are its rows for the first 30 persons.
        rows = [row for row in rows if int(row[0]) < 30]
        assert len(rows) == 6
        assert sorted(shell_text(table), key=str) == sorted(rows, key=str)
    elif label in {"node-pq", "return-star"} or label.startswith(
        ("path-", "with-", "optional-", "subquery-")
    ):
        # P and Q rows tie on the captured ORDER BY n.id, walks tie on their endpoints and
        # length, and WITH and null-extended optional rows may tie on their ordering columns, so
        # their order is not fixed.
        assert sorted(shell_text(table), key=str) == sorted(rows, key=str)
    else:
        assert shell_text(table) == rows


OPTIONAL_LABELS = [label for label in CAPTURE_LABELS if label.startswith("optional-")]


@pytest.mark.parametrize("threads", [1, 3])
def test_optional_captures_agree_with_one_and_three_workers(jvm, threads):
    # Captured OPTIONAL MATCH queries: null-extended rows may tie on their ordering
    # columns, so they compare as multisets.
    assert len(OPTIONAL_LABELS) == 11, OPTIONAL_LABELS
    with ladybug4j.Database(GRAPH_DB, threads=threads) as database, ladybug4j.Connection(database) as connection:
        for label in OPTIONAL_LABELS:
            query, rows = captured(label)
            table = connection.execute(query).get_as_arrow()
            assert sorted(shell_text(table), key=str) == sorted(rows, key=str), (label, threads)


SUBQUERY_LABELS = [
    label for label in CAPTURE_LABELS if label.startswith("subquery-")
]


@pytest.mark.parametrize("threads", [1, 3])
def test_subquery_captures_agree_with_one_and_three_workers(jvm, threads):
    # Captured subquery queries, compared as multisets.
    assert len(SUBQUERY_LABELS) == 13, SUBQUERY_LABELS
    with ladybug4j.Database(GRAPH_DB, threads=threads) as database, ladybug4j.Connection(database) as connection:
        for label in SUBQUERY_LABELS:
            query, rows = captured(label)
            table = connection.execute(query).get_as_arrow()
            assert sorted(shell_text(table), key=str) == sorted(rows, key=str), (label, threads)


def test_a_null_correlated_node_gets_false_and_zero(graph):
    # A null correlated node: the rows whose optional match null-extended the
    # subquery's correlated node read False and 0, as native returns.
    query, _ = captured("subquery-null-correlated-node")
    rows = ladybug4j.Connection(graph).execute(query).get_as_arrow().to_pylist()
    extended = [row for row in rows if row["b.id"] is None]
    assert len(extended) == 2
    assert all(row["e"] is False and row["n"] == 0 for row in extended)


def test_a_path_cell_reads_the_native_shell_text(graph):
    # The scenario's query, restricted to the sources the native capture holds.
    query = "MATCH p = (a:P)-[:KNOWS*1..1]->(b:P) WHERE a.id < 30 RETURN p LIMIT 1"
    table = ladybug4j.Connection(graph).execute(query).get_as_arrow()
    [[cell]] = grid_text(table)
    _, rows = captured("path-knows")
    assert cell in {row[2] for row in rows}
    assert cell.startswith("{_NODES: [{_ID: ") and cell.count("_LABEL: KNOWS") == 1, cell
    assert table.schema.field(0).metadata == {_values.GRAPH_VALUE_KEY: b"path"}


def test_a_recursive_relationship_of_a_length_one_path_has_empty_nodes(graph):
    query, rows = captured("path-recursive-rel")
    table = ladybug4j.Connection(graph).execute(query).get_as_arrow()
    cells = grid_text(table)
    assert cells and all(row[2].startswith("{_NODES: [], _RELS: [(") for row in cells)
    assert all(row[3] == "[]" for row in cells)
    assert sorted(cells, key=str) == sorted(rows, key=str)


def test_graph_lists_and_paths_are_recognized_from_nested_metadata(graph):
    table = ladybug4j.Connection(graph).execute(PATHS + " LIMIT 1").get_as_arrow()
    assert [_values.graph_kind(field) for field in table.schema] == ["path", "node list", "rel list"]
    # A list of plain structs is not a graph list.
    plain = pa.field("l", pa.list_(pa.struct([("_ID", pa.int64()), ("_LABEL", pa.string())])))
    assert _values.graph_kind(plain) is None
    assert ladybug4j.graph_value_text([{"_ID": 1, "_LABEL": "P"}], plain) is None


class WideGridApp(App):
    CSS = "ResultGrid { height: 1fr; width: 1fr; }"

    def compose(self) -> ComposeResult:
        yield ResultGrid()


def rendered_rows(table: pa.Table, rows: int, width: int) -> list[list[str]]:
    """Data lines 1..``rows`` of a ResultGrid showing ``table`` in a ``width``-cell terminal, split
    into their cells; Textual's pilot drives the widget."""
    lines: list[str] = []

    async def scenario():
        app = WideGridApp()
        async with app.run_test(size=(width, rows + 5)) as pilot:
            widget = app.query_one(ResultGrid)
            widget.show_schema(table.schema)
            for batch in table.to_batches():
                widget.add_batch(batch)
            await pilot.pause()
            lines.extend(widget.render_line(y).text for y in range(1, rows + 1))

    asyncio.run(asyncio.wait_for(scenario(), timeout=60))
    return [[cell.rstrip() for cell in line.split(SEPARATOR)] for line in lines]


def node_and_rel_rows() -> list[list[str]]:
    """``RETURN a, r`` over the first KNOWS edges, with each row's native text: ``r`` is the
    ``rel-knows`` capture row, ``a`` the ``node-p`` capture row of ``r``'s source node."""
    _, nodes = captured("node-p")
    _, rels = captured("rel-knows")
    by_id = {re.match(r"\{_ID: (\d+:\d+),", row[0]).group(1): row[0] for row in nodes}
    expected = [[by_id[re.match(r"\((\d+:\d+)\)-", row[0]).group(1)], row[0]] for row in rels[:3]]
    return expected


def test_the_result_grid_draws_node_and_relationship_values_as_the_native_shell(graph, monkeypatch):
    expected = node_and_rel_rows()
    table = ladybug4j.Connection(graph).execute(VALUES + " LIMIT 3").get_as_arrow()
    # Full-width columns: every drawn cell is the whole native text.
    monkeypatch.setattr(grid_module, "MAX_COLUMN_WIDTH", 400)
    assert rendered_rows(table, 3, 400) == expected
    monkeypatch.undo()
    # Default column widths: each drawn cell is the native text, cut with an ellipsis.
    for drawn, native in zip(rendered_rows(table, 3, 120), expected):
        assert len(drawn) == 2
        for cell, text in zip(drawn, native):
            assert cell == text or (cell.endswith("…") and text.startswith(cell[:-1])), (cell, text)


def test_value_columns_carry_the_graph_value_metadata(graph):
    table = ladybug4j.Connection(graph).execute(VALUES + " LIMIT 1").get_as_arrow()
    assert table.schema.field(0).metadata == {b"ladybug4j.graph_value": b"node"}
    assert table.schema.field(1).metadata == {b"ladybug4j.graph_value": b"rel"}
    assert [child.name for child in table.schema.field(1).type] == ["_SRC", "_DST", "_LABEL", "_ID", "since", "w"]


def test_a_plain_struct_with_id_and_label_fields_keeps_its_form(graph):
    table = ladybug4j.Connection(graph).execute("RETURN {_ID: 1, _LABEL: 'P'} AS s").get_as_arrow()
    assert not table.schema.field(0).metadata
    field = table.schema.field(0)
    value = table.column(0)[0].as_py()
    assert ladybug4j.graph_value_text(value, field) is None
    assert cell_text(value, field.type, field) == cell_text(value, field.type)
    assert cell_text(value, field.type, field) == "{'_ID': 1, '_LABEL': 'P'}"


def test_an_unknown_graph_value_entry_does_not_mark_a_graph_value(graph):
    table = ladybug4j.Connection(graph).execute("MATCH (n:P) RETURN n ORDER BY n.id LIMIT 1").get_as_arrow()
    node = table.schema.field(0)
    value = table.column(0)[0].as_py()
    for entry in (b"edge", b"Node", b""):
        field = node.with_metadata({b"ladybug4j.graph_value": entry})
        assert _values.graph_kind(field) is None
        assert ladybug4j.graph_value_text(value, field) is None
        assert cell_text(value, field.type, field) == cell_text(value, field.type)
        assert not cell_text(value, field.type, field).startswith("{_ID: ")
    assert _values.graph_kind(node.with_metadata({b"ladybug4j.graph_value": b"rel"})) == "rel"
    assert _values.graph_kind(node) == "node"


def test_floating_point_fields_print_as_native_printf():
    # Native std::to_string: six decimals of the exact value, signed zero, inf and nan by sign bit.
    negative_nan = struct.unpack("<d", struct.pack("<Q", 0xFFF8000000000000))[0]
    cases = [
        (1.5, "1.500000"),
        (5e-07, "0.000000"),
        (1e23, "99999999999999991611392.000000"),
        (-4e-07, "-0.000000"),
        (-0.0, "-0.000000"),
        (float("inf"), "inf"),
        (float("-inf"), "-inf"),
        (float("nan"), "nan"),
        (negative_nan, "-nan"),
        # A FLOAT arrives widened to double, as native promotes it before formatting.
        (pa.array([16777217.0], pa.float32())[0].as_py(), "16777216.000000"),
        (pa.array([123456.789], pa.float32())[0].as_py(), "123456.789062"),
    ]
    for value, text in cases:
        assert _values.graph_text({"_ID": {"offset": 0, "table": 11}, "_LABEL": "S", "d": value}, "node") == (
            "{_ID: 11:0, _LABEL: S, d: " + text + "}"
        ), value


def test_csv_writes_the_native_text_of_node_values(graph):
    table = ladybug4j.Connection(graph).execute("MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2").get_as_arrow()
    out = io.BytesIO()
    _output.write_csv(table, out)
    lines = list(csv.reader(io.StringIO(out.getvalue().decode("utf-8"))))
    _, rows = captured("node-p")
    assert lines == [["n"], *rows[:2]]


def test_table_writes_the_native_text_of_relationship_values(graph):
    table = ladybug4j.Connection(graph).execute("MATCH (a:P)-[r:TAGGED]->(t:T) RETURN r ORDER BY a.id LIMIT 1").get_as_arrow()
    out = io.BytesIO()
    _output.write_table(table, out)
    _, rows = captured("rel-tagged")
    assert out.getvalue().decode("utf-8").splitlines()[2] == rows[0][0]


def test_json_writes_node_values_as_objects(graph):
    table = ladybug4j.Connection(graph).execute("MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2").get_as_arrow()
    out = io.BytesIO()
    _output.write_json(table, out)
    records = [json.loads(line) for line in out.getvalue().decode("utf-8").splitlines()]
    assert records[0]["n"] == {
        "_ID": {"offset": 0, "table": 0},
        "_LABEL": "P",
        "id": 0,
        "name": "p0",
        "age": 20,
        "born": "2000-01-01",
        "score": 0,
        "tags": ["t0", None],
    }
    # Row 1 has a null age: the key is present with null.
    assert records[1]["n"]["age"] is None
    assert list(records[1]["n"]) == ["_ID", "_LABEL", "id", "name", "age", "born", "score", "tags"]


def test_the_console_command_prints_node_values_as_json(tmp_path):
    outcome = _child.run_command(
        str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", "MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2", "--output", "json"
    )
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    records = [json.loads(line) for line in outcome.stdout.decode("utf-8").splitlines()]
    keys = ["_ID", "_LABEL", "id", "name", "age", "born", "score", "tags"]
    assert [list(record) for record in records] == [["n"], ["n"]]
    assert all(isinstance(record["n"], dict) and list(record["n"]) == keys for record in records)
    assert records[0]["n"] == {
        "_ID": {"offset": 0, "table": 0},
        "_LABEL": "P",
        "id": 0,
        "name": "p0",
        "age": 20,
        "born": "2000-01-01",
        "score": 0,
        "tags": ["t0", None],
    }
    # P row 1 has a null age (generator rule ``i % 5 == 1``): the key is present with null.
    assert records[1]["n"] == {
        "_ID": {"offset": 1, "table": 0},
        "_LABEL": "P",
        "id": 1,
        "name": "p1",
        "age": None,
        "born": "2000-02-02",
        "score": 1,
        "tags": ["t1", "u"],
    }


PATH_FIXED = "MATCH p = (a:P)-[r:KNOWS]->(b:P) WHERE a.id < 20 RETURN p ORDER BY a.id, b.id"


def test_the_console_command_prints_paths_as_csv(tmp_path):
    outcome = _child.run_command(str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", PATH_FIXED, "--output", "csv")
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    lines = list(csv.reader(io.StringIO(outcome.stdout.decode("utf-8"))))
    _, rows = captured("path-fixed")
    assert lines[0] == ["p"]
    assert sorted(lines[1:]) == sorted(rows)


def test_the_console_command_prints_paths_as_json(tmp_path):
    outcome = _child.run_command(str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", PATH_FIXED, "--output", "json")
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    records = [json.loads(line) for line in outcome.stdout.decode("utf-8").splitlines()]
    assert len(records) == len(captured("path-fixed")[1])
    node_keys = ["_ID", "_LABEL", "id", "name", "age", "born", "score", "tags"]
    for record in records:
        path = record["p"]
        assert list(path) == ["_NODES", "_RELS"]
        assert len(path["_NODES"]) == 2 and len(path["_RELS"]) == 1
        assert all(list(node) == node_keys for node in path["_NODES"])
        rel = path["_RELS"][0]
        assert list(rel)[:4] == ["_SRC", "_DST", "_LABEL", "_ID"] and rel["_LABEL"] == "KNOWS"
        assert rel["_SRC"] == path["_NODES"][0]["_ID"] and rel["_DST"] == path["_NODES"][1]["_ID"]
    # Null fields are kept as null: some P row has no name or no age.
    assert any(node["name"] is None or node["age"] is None for record in records for node in record["p"]["_NODES"])


JAVA_DATABASE = "io.github.semyonsinchenko.ladybug4j.main.Database"


def java_value(view, row: int, logical_type) -> object:
    """The value at ``row`` of a Java result-batch vector view, read through its typed accessors,
    in pyarrow's ``to_pylist`` form."""
    if not view.isValid(row):
        return None
    kind = str(logical_type.id().name())
    if kind == "INTERNAL_ID":
        return {"offset": int(view.offsetAt(row)), "table": int(view.tableIdAt(row))}
    if kind == "STRING":
        start = int(view.utf8Start(row))
        length = int(view.utf8End(row)) - start
        layout = jpype.JClass("java.lang.foreign.ValueLayout").JAVA_BYTE
        return bytes(view.data().asSlice(start, length).toArray(layout)).decode("utf-8")
    if kind in ("INT64", "SERIAL"):
        return int(view.getLong(row))
    if kind == "INT32":
        return int(view.getInt(row))
    if kind == "BOOL":
        return bool(view.getBoolean(row))
    if kind == "DATE":
        return datetime.date(1970, 1, 1) + datetime.timedelta(days=int(view.getInt(row)))
    if kind == "LIST":
        child = logical_type.extraTypeInfo().child()
        return [java_value(view.child(0), entry, child) for entry in range(view.listStart(row), view.listEnd(row))]
    if kind in ("NODE", "REL", "STRUCT"):
        fields = logical_type.extraTypeInfo().fields()
        return {str(field.name()): java_value(view.child(k), row, field.type()) for k, field in enumerate(fields)}
    raise AssertionError(f"no reader for {kind}")


def java_rows(query: str) -> list[dict]:
    """Every row of ``query`` run by the Java engine directly, read from its result batches."""
    database = jpype.JClass(JAVA_DATABASE).open(jpype.JClass("java.nio.file.Path").of(str(GRAPH_DB)))
    try:
        connection = database.connect()
        try:
            result = connection.query(query)
            try:
                rows = []
                while (batch := result.next()) is not None:
                    try:
                        names = [str(batch.columnName(c)) for c in range(batch.columnCount())]
                        views = [batch.nestedView(c) for c in range(batch.columnCount())]
                        types = [batch.columnLogicalType(c) for c in range(batch.columnCount())]
                        for row in range(batch.rowCount()):
                            rows.append({name: java_value(view, row, kind) for name, view, kind in zip(names, views, types)})
                    finally:
                        batch.close()
                return rows
            finally:
                result.close()
        finally:
            connection.close()
    finally:
        database.close()


def export_copies(database) -> dict[str, int]:
    rows = database.memory_status().to_pylist()
    return {row["metric"]: row["value"] for row in rows if row["section"] == "BUDGET" and row["metric"].startswith("export_")}


@pytest.mark.parametrize("label", ["node-pq", "rel-likes-knows", "rel-likes-knows-reversed"])
def test_pyarrow_values_equal_the_java_batch_values(graph, label):
    query, rows = captured(label)
    before = export_copies(graph)
    table = ladybug4j.Connection(graph).execute(query).get_as_arrow()
    assert export_copies(graph) == before, "the export made no conversion copy"
    imported = table.to_pylist()
    expected = java_rows(query)
    assert len(imported) == len(expected) == len(rows)
    column = table.column_names[0]

    # P and Q rows of node-pq tie on n.id; every value is unique by its _ID.
    def key(row):
        return (row[column]["_ID"]["table"], row[column]["_ID"]["offset"])

    assert sorted(imported, key=key) == sorted(expected, key=key)
    if label == "node-pq":
        # Q rows read the P-only properties as null and P rows the Q-only flag.
        assert any(row["n"]["_LABEL"] == "Q" and row["n"]["age"] is None for row in imported)
        assert any(row["n"]["_LABEL"] == "P" and row["n"]["flag"] is None for row in imported)
    else:
        assert {row["r"]["_LABEL"] for row in imported} == {"KNOWS", "LIKES"}


def test_the_console_command_prints_node_values_as_csv(tmp_path):
    outcome = _child.run_command(
        str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", "MATCH (n:P) RETURN n ORDER BY n.id LIMIT 2", "--output", "csv"
    )
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    _, rows = captured("node-p")
    assert list(csv.reader(io.StringIO(outcome.stdout.decode("utf-8")))) == [["n"], *rows[:2]]


RELS = "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r ORDER BY a.id, b.id LIMIT 4"


def test_the_console_command_prints_relationship_values_as_json(tmp_path):
    outcome = _child.run_command(str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", RELS, "--output", "json")
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    records = [json.loads(line) for line in outcome.stdout.decode("utf-8").splitlines()]
    assert len(records) == 4
    assert all(list(record) == ["r"] for record in records)
    assert all(list(record["r"]) == ["_SRC", "_DST", "_LABEL", "_ID", "since", "w"] for record in records)
    # rel-knows rows 0 and 3: (0:0)-{_LABEL: KNOWS, _ID: 4:0, since: 2010-02-01, w: 1}->(0:1) and
    # (0:7)-{_LABEL: KNOWS, _ID: 4:3, w: 73}->(0:10), whose since is null.
    assert records[0]["r"] == {
        "_SRC": {"offset": 0, "table": 0},
        "_DST": {"offset": 1, "table": 0},
        "_LABEL": "KNOWS",
        "_ID": {"offset": 0, "table": 4},
        "since": "2010-02-01",
        "w": 1,
    }
    assert records[3]["r"] == {
        "_SRC": {"offset": 7, "table": 0},
        "_DST": {"offset": 10, "table": 0},
        "_LABEL": "KNOWS",
        "_ID": {"offset": 3, "table": 4},
        "since": None,
        "w": 73,
    }
    _, rows = captured("rel-knows")
    assert rows[3][0] == "(0:7)-{_LABEL: KNOWS, _ID: 4:3, w: 73}->(0:10)"


def test_the_console_command_writes_non_finite_value_fields_as_json_text(tmp_path):
    query = "MATCH (n:S) RETURN n ORDER BY n.id"
    outcome = _child.run_command(str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", query, "--output", "json")
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    values = {record["n"]["id"]: record["n"] for record in map(json.loads, outcome.stdout.decode("utf-8").splitlines())}
    assert (values[7000]["d"], values[7000]["f"], values[7001]["u64"]) == (1.5, 1.5, 18446744073709551615)
    assert (values[7007]["d"], values[7008]["d"], values[7009]["d"], values[7010]["d"]) == (
        "Infinity",
        "-Infinity",
        "NaN",
        "NaN",
    )
    assert values[7012]["d"] is None


def test_the_console_command_keeps_relationship_structs_in_arrow_output(graph, tmp_path):
    outcome = _child.run_command(str(GRAPH_DB), "--log-dir", str(tmp_path / "logs"), "-c", RELS, "--output", "arrow")
    assert outcome.returncode == 0 and outcome.stderr == "", outcome
    table = pa.ipc.open_stream(outcome.stdout).read_all()
    direct = ladybug4j.Connection(graph).execute(RELS).get_as_arrow()
    assert table.schema.field(0).metadata == {b"ladybug4j.graph_value": b"rel"}
    assert pa.types.is_struct(table.schema.field(0).type)
    assert table.schema.equals(direct.schema, check_metadata=True)
    assert table.equals(direct)
    _, rows = captured("rel-knows")
    field = table.schema.field(0)
    assert [ladybug4j.graph_value_text(value, field) for value in table.column(0).to_pylist()] == [row[0] for row in rows[:4]]


@QUERIES
@pytest.mark.parametrize("stream_first", [True, False])
def test_stream_first_and_reverse_array_release(graph, stream_first, query):
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
    for _ in range(ITERATIONS):
        result = connection.execute(query)
        batches = read_batches(result)
        assert batches
        assert client_results(graph)[0] > baseline[1]
        if stream_first:
            result.close()
        while batches:
            assert client_results(graph)[0] > baseline[1], "held until the final release"
            batches.pop()
        if not stream_first:
            result.close()
        del result
        assert baselines(graph) == baseline


@QUERIES
def test_value_arrays_released_from_foreign_threads(graph, query):
    rng = random.Random(11306)
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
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
        assert baselines(graph) == baseline


@QUERIES
def test_value_arrays_released_only_by_garbage_collection(graph, query):
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
    for _ in range(ITERATIONS):
        table = connection.execute(query).get_as_arrow()
        chunks = table.column(0).chunks
        cycle = [table, chunks]
        cycle.append(cycle)
        del table, chunks, cycle
        assert baselines(graph) == baseline


# Without ORDER BY, and with several workers, the 2500 P values stream in several result batches.
STREAMED_NODES = "MATCH (n:P) RETURN n"


# Seven copies of every P value: 17,500 rows exceed one 16,384-row result batch however the
# workers split the source, so the stream always has rows left after its first batch.
REPEATED_NODES = "UNWIND range(1, 7) AS copy MATCH (n:P) RETURN n"
REPEATS = 7


def test_cancelling_a_value_stream_mid_stream_keeps_its_read_arrays(fanned_graph):
    graph = fanned_graph
    _, rows = captured("node-p")
    native = {row[0] for row in rows}
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
    with connection.execute(REPEATED_NODES) as result:
        assert len(read_batches(result)) > 1, "the value result streams several batches"
    assert baselines(graph) == baseline
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(REPEATED_NODES)
        first = result._state._read_next()
        assert 0 < first.num_rows < REPEATS * len(rows)
        # Cancel with the stream's first exported array live and the rest not yet read.
        try:
            result._state._cancel()
        except ladybug4j.Ladybug4jError as error:
            assert error.code == "LBJ-client-stale-handle", error
        later = []
        try:
            while (next_batch := result._state._read_next()) is not None:
                later.append(next_batch)
            outcomes.add("ended")
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled", error
            outcomes.add("cancelled")
        result.close()
        del result
        assert client_results(graph)[0] > baseline[1], "the read arrays hold their results"
        field = first.schema.field(0)
        texts = [
            ladybug4j.graph_value_text(value, field) for held in [first, *later] for value in held.column(0).to_pylist()
        ]
        assert set(texts) <= native and len(texts) <= REPEATS * len(rows)
        del first, later
        assert baselines(graph) == baseline
    assert outcomes, "every iteration ended in a defined way"


def test_cancellation_during_a_value_batch_read(graph):
    rng = random.Random(11307)
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(STREAMED_NODES)

        def cancel_quietly(result=result) -> None:
            try:
                result._state._cancel()
            except ladybug4j.Ladybug4jError as error:
                assert error.code == "LBJ-client-stale-handle", error

        canceller = threading.Timer(rng.uniform(0, 0.01), cancel_quietly)
        canceller.start()
        try:
            table = result.get_as_arrow()
            assert table.num_rows == 2500
            outcomes.add("completed")
            del table
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        canceller.join(10)
        assert not canceller.is_alive()
        del result
        assert baselines(graph) == baseline
    assert outcomes, "every iteration ended in a defined way"


# Paths of up to three relationships from every P, without ORDER BY, so they stream.
STREAMED_PATHS = "MATCH p = (a:P)-[:KNOWS*1..3]->(b:P) RETURN p, rels(p)"


def test_cancellation_during_a_path_batch_read(graph):
    rng = random.Random(11401)
    baseline = baselines(graph)
    connection = ladybug4j.Connection(graph)
    outcomes = set()
    for _ in range(ITERATIONS):
        result = connection.execute(STREAMED_PATHS)

        def cancel_quietly(result=result) -> None:
            try:
                result._state._cancel()
            except ladybug4j.Ladybug4jError as error:
                assert error.code == "LBJ-client-stale-handle", error

        canceller = threading.Timer(rng.uniform(0, 0.01), cancel_quietly)
        canceller.start()
        try:
            table = result.get_as_arrow()
            assert table.num_rows > 0
            outcomes.add("completed")
            del table
        except ladybug4j.QueryCancelledError as error:
            assert error.code == "LBJ-processor-execution-cancelled"
            outcomes.add("cancelled")
        canceller.join(10)
        assert not canceller.is_alive()
        del result
        assert baselines(graph) == baseline
    assert outcomes, "every iteration ended in a defined way"


def test_path_arrays_outlive_their_database(jvm):
    _, rows = captured("path-knows")
    live = _bridge.live_export_count()
    database = ladybug4j.Database(GRAPH_DB)
    connection = ladybug4j.Connection(database)
    with connection.execute(PATHS) as result:
        batches = read_batches(result)
    database.close()
    field = batches[0].schema.field(0)
    texts = [ladybug4j.graph_value_text(value, field) for batch in batches for value in batch.column(0).to_pylist()]
    assert sorted(texts) == sorted(row[2] for row in rows)
    del batches, texts
    gc.collect()
    assert _bridge.live_export_count() == live


def test_value_arrays_outlive_their_database(jvm):
    _, rows = captured("rel-knows")
    live = _bridge.live_export_count()
    database = ladybug4j.Database(GRAPH_DB)
    connection = ladybug4j.Connection(database)
    with connection.execute(VALUES) as result:
        batches = read_batches(result)
    database.close()
    field = batches[0].schema.field(1)
    texts = [ladybug4j.graph_value_text(value, field) for batch in batches for value in batch.column(1).to_pylist()]
    assert texts == [row[0] for row in rows]
    del batches, texts
    gc.collect()
    assert _bridge.live_export_count() == live


EXIT_WITH_LIVE_VALUE_ARRAYS = """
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
def test_interpreter_exit_with_live_value_arrays_is_clean(tmp_path, query):
    logs = tmp_path / "graph-exit"
    outcome = _child.run(EXIT_WITH_LIVE_VALUE_ARRAYS, str(logs), str(GRAPH_DB), query)
    assert outcome.returncode == 0, outcome
    assert outcome.stderr == "", outcome
    expected = {NODES: 2500, VALUES: len(captured("rel-knows")[1]), PATHS: len(captured("path-knows")[1])}[query]
    assert outcome.stdout.strip() == str(2 * expected)
    assert not list(logs.rglob("hs_err_pid*.log"))
